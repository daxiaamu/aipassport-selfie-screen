package io.aipassport.selfie

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.DialogProperties
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

class UsbFlashActivity : ComponentActivity() {
    private companion object {
        const val PERMISSION = ModuleContract.PACKAGE + ".USB_FLASH_PERMISSION"
        val flashing = AtomicBoolean()
    }

    private data class Request(val device: UsbDevice, val full: Boolean)

    private var usb: UsbManager? = null
    private var pending: Request? = null
    private var status by mutableStateOf("用支持数据传输的 USB 线连接手机与胸牌。")
    private var progress by mutableStateOf<String?>(null)
    private var confirmFull by mutableStateOf(false)
    private val permission = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val request = pending ?: return
            val device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            if (request.device != device) return
            pending = null
            if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && usb?.hasPermission(device) == true) {
                flash(request)
            } else {
                status = "请允许 App 访问胸牌的 USB 接口。"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usb = getSystemService(UsbManager::class.java)
        registerReceiver(permission, IntentFilter(PERMISSION), RECEIVER_NOT_EXPORTED)
        setContent {
            PassportPage {
                Text("USB 刷入胸牌固件", style = MaterialTheme.typography.headlineMedium)
                SectionPanel("胸牌更新") {
                    VersionRow("App 内置版本", BuildConfig.BADGE_FIRMWARE_VERSION)
                    Text(status, style = MaterialTheme.typography.bodyMedium)
                    MainAction("更新固件（保留绑定）", enabled = progress == null) { select(false) }
                }
                SectionPanel("首次安装") {
                    Text("完整安装会清除胸牌原有的配对和设置。", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SecondaryAction("完整安装", enabled = progress == null) { confirmFull = true }
                }
                if (confirmFull) {
                    AlertDialog(
                        onDismissRequest = { confirmFull = false },
                        title = { Text("完整安装自拍屏") },
                        text = { Text("将覆盖胸牌固件并清除原有配对和设置。请确认连接的是 8 MB 版 AI Passport。") },
                        dismissButton = { TextButton(onClick = { confirmFull = false }) { Text("取消") } },
                        confirmButton = {
                            TextButton(onClick = {
                                confirmFull = false
                                select(true)
                            }) { Text("确认刷入") }
                        },
                    )
                }
                progress?.let { step ->
                    AlertDialog(
                        onDismissRequest = {},
                        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
                        title = { Text("正在刷入胸牌") },
                        text = { Text("$step\n请保持数据线连接。") },
                        confirmButton = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
                    )
                }
            }
        }
    }

    private fun select(full: Boolean) {
        if (pending != null || flashing.get()) return
        val manager = usb
        val devices = manager?.deviceList?.values?.filter(PassportUsbSerial::matches).orEmpty()
        if (manager == null || devices.isEmpty()) {
            status = "未找到胸牌。请确认使用数据线，并开启手机 OTG。"
            return
        }
        if (devices.size > 1) {
            status = "请只连接一枚胸牌后重试。"
            return
        }
        val device = devices.single()
        val request = Request(device, full)
        if (manager.hasPermission(device)) {
            flash(request)
        } else {
            pending = request
            val callback = PendingIntent.getBroadcast(this, 0, Intent(PERMISSION).setPackage(packageName),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_ONE_SHOT)
            manager.requestPermission(device, callback)
        }
    }

    private fun flash(request: Request) {
        val manager = usb ?: return
        if (!flashing.compareAndSet(false, true)) return
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        progress = "正在读取内置固件…"
        Thread({
            val result = try {
                val image = asset(if (request.full) "passport-module-full.bin" else "passport-module-app.bin")
                val partitions = asset("passport-partitions.bin")
                PassportUsbSerial(manager, request.device).use { serial ->
                    val restarted = Esp32C3Flasher(serial).flash(image, partitions, request.full) { step ->
                        runOnUiThread { if (!isDestroyed) progress = step }
                    }
                    if (restarted) "已写入并校验固件 ${BuildConfig.BADGE_FIRMWARE_VERSION}，胸牌正在重启。"
                    else "已写入并校验固件 ${BuildConfig.BADGE_FIRMWARE_VERSION}。胸牌若未重启，请手动重开。"
                }
            } catch (failure: IOException) {
                failure.message ?: "请重新连接胸牌后再试。"
            } catch (failure: RuntimeException) {
                failure.message ?: "无法刷入固件，请重新连接胸牌后再试。"
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                "刷机中断，请重新连接胸牌后重试。"
            } finally {
                flashing.set(false)
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                progress = null
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                status = result
            }
        }, "PassportUsbFlash").start()
    }

    private fun asset(filename: String) = assets.open("firmware/$filename").use { it.readAllBytes() }

    override fun onDestroy() {
        unregisterReceiver(permission)
        super.onDestroy()
    }
}
