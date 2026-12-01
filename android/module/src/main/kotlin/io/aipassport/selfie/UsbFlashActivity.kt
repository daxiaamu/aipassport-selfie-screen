package io.aipassport.selfie

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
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

    private enum class Operation { UPDATE, INSTALL, FINISH_INSTALL }
    private data class Request(val device: UsbDevice, val operation: Operation)
    private data class FlashResult(val detail: String, val verified: Boolean = false)
    private data class InstalledBadge(val path: String, val serial: String?)
    private sealed interface FlashDialog {
        data object ConfirmInstall : FlashDialog
        data class Progress(val title: String, val detail: String) : FlashDialog
        data class PairingPaused(val detail: String) : FlashDialog
        data class Result(val title: String, val detail: String) : FlashDialog
    }

    private var usb: UsbManager? = null
    private var pending: Request? = null
    private var status by mutableStateOf("用支持数据传输的 USB 线连接手机与胸牌。")
    private var dialog by mutableStateOf<FlashDialog?>(null)
    private var pairing: UsbBadgeBond? = null
    private var installedBadge: InstalledBadge? = null
    private val bluetoothPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) select(Operation.FINISH_INSTALL)
        else installNeedsAttention("要完成安装，请允许 App 访问附近设备。")
    }
    private val permission = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val request = pending ?: return
            val device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            if (request.device != device) return
            pending = null
            if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && usb?.hasPermission(device) == true) {
                dispatch(request)
            } else {
                selectionFailed(request.operation, "请允许 App 访问胸牌的 USB 接口。")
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
                    MainAction("更新固件（保留绑定）", enabled = dialog == null) { select(Operation.UPDATE) }
                }
                SectionPanel("首次安装") {
                    Text("完整安装会清除胸牌原有的配对和设置。校验后保持数据线连接，App 会继续蓝牙配对。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SecondaryAction("完整安装", enabled = dialog == null) { dialog = FlashDialog.ConfirmInstall }
                }
                when (val current = dialog) {
                    FlashDialog.ConfirmInstall -> AlertDialog(
                        onDismissRequest = { dialog = null },
                        title = { Text("完整安装自拍屏") },
                        text = { Text("将覆盖胸牌固件并清除原有配对和设置。请确认连接的是 8 MB 版 AI Passport。") },
                        dismissButton = { TextButton(onClick = { dialog = null }) { Text("取消") } },
                        confirmButton = {
                            TextButton(onClick = {
                                dialog = null
                                select(Operation.INSTALL)
                            }) { Text("确认刷入") }
                        },
                    )
                    is FlashDialog.Progress -> AlertDialog(
                        onDismissRequest = {},
                        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
                        title = { Text(current.title) },
                        text = { Text("${current.detail}\n请保持数据线连接。") },
                        confirmButton = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
                    )
                    is FlashDialog.PairingPaused -> AlertDialog(
                        onDismissRequest = ::endInstall,
                        title = { Text("固件安装完成，等待配对") },
                        text = { Text(current.detail) },
                        dismissButton = { TextButton(onClick = ::endInstall) { Text("结束") } },
                        confirmButton = { TextButton(onClick = ::finishInstall) { Text("继续安装") } },
                    )
                    is FlashDialog.Result -> AlertDialog(
                        onDismissRequest = { dialog = null },
                        title = { Text(current.title) },
                        text = { Text(current.detail) },
                        confirmButton = { TextButton(onClick = { dialog = null }) { Text("完成") } },
                    )
                    null -> Unit
                }
            }
        }
    }

    private fun finishInstall() {
        if (installedBadge == null) return
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            pairingProgress("请允许访问附近设备，App 将继续配对。")
            bluetoothPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            select(Operation.FINISH_INSTALL)
        }
    }

    private fun pairingProgress(detail: String) {
        dialog = FlashDialog.Progress("固件安装完成", detail)
    }

    private fun endInstall() {
        dialog = null
        installedBadge = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun installNeedsAttention(detail: String) {
        status = "固件已写入并校验，等待蓝牙配对。"
        dialog = FlashDialog.PairingPaused(detail)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun selectionFailed(operation: Operation, detail: String) {
        if (operation == Operation.FINISH_INSTALL) installNeedsAttention(detail)
        else status = detail
    }

    private fun select(operation: Operation) {
        if (pending != null || flashing.get() ||
            (operation != Operation.FINISH_INSTALL && dialog != null)) return
        val manager = usb
        val devices = manager?.deviceList?.values?.filter(PassportUsbSerial::matches).orEmpty()
        if (manager == null || devices.isEmpty()) {
            selectionFailed(operation, "未找到胸牌。请确认胸牌已开机、手机 OTG 已开启，并保持数据线连接。")
            return
        }
        if (devices.size > 1) {
            selectionFailed(operation, "请只连接正在安装的这枚胸牌。")
            return
        }
        val device = devices.single()
        val request = Request(device, operation)
        if (manager.hasPermission(device)) {
            dispatch(request)
        } else {
            if (operation == Operation.FINISH_INSTALL) pairingProgress("请授权访问刚安装的胸牌，App 将继续配对。")
            pending = request
            val callback = PendingIntent.getBroadcast(this, 0, Intent(PERMISSION).setPackage(packageName),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_ONE_SHOT)
            manager.requestPermission(device, callback)
        }
    }

    private fun dispatch(request: Request) {
        if (request.operation != Operation.FINISH_INSTALL) {
            flash(request)
            return
        }
        val installed = installedBadge ?: return
        val connected = request.device
        val same = if (installed.serial == null) connected.deviceName == installed.path else
            runCatching { connected.serialNumber == installed.serial }.getOrDefault(false)
        if (same) readPairing(connected)
        else installNeedsAttention("请接回刚安装的胸牌后继续。也可以结束本次安装，然后在首页用碰一碰绑定。")
    }

    private fun readPairing(device: UsbDevice) {
        val manager = usb ?: return
        pairingProgress("正在通过数据线读取胸牌配对信息…")
        Thread({
            val offer = try {
                PassportUsbSerial(manager, device).use { UsbPairingOffer.read(it) }
            } catch (error: IOException) {
                runOnUiThread { pairingDone(null, error.message ?: "请重新连接胸牌后再试。") }
                return@Thread
            } catch (_: RuntimeException) {
                runOnUiThread { pairingDone(null, "无法读取胸牌的 USB 接口。请检查连接和授权后重试。") }
                return@Thread
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                val bond = UsbBadgeBond(this, ::pairingProgress, ::pairingDone)
                pairing = bond
                try { bond.start(offer) }
                catch (_: SecurityException) {
                    bond.close()
                    pairingDone(null, "Android 没有允许 App 启动蓝牙配对，请检查附近设备权限。")
                }
            }
        }, "PassportUsbPair").start()
    }

    private fun pairingDone(address: String?, detail: String) {
        if (isDestroyed) return
        pairing = null
        if (address == null) {
            installNeedsAttention(detail)
            return
        }
        endInstall()
        val prefs = getSharedPreferences(ModuleContract.PREFS, MODE_PRIVATE)
        val change = prefs.edit().putString(ModuleContract.ADDRESS, address).remove(ModuleContract.BADGE_FIRMWARE)
        if (address != prefs.getString(ModuleContract.ADDRESS, null)) {
            change.remove(ModuleContract.TAG)
        }
        change.apply()
        if (!ModuleConnection.read(prefs).active()) ModuleConnection.publish(false, detail)
        val nextStep = if (ModuleContract.validTag(prefs.getString(ModuleContract.TAG, null))) "返回首页即可投屏。"
            else "返回首页可直接投屏。要使用碰一碰，请先登记胸牌的 NFC 标签。"
        status = "$detail $nextStep"
        dialog = FlashDialog.Result("蓝牙配对完成",
            "胸牌固件已写入并校验。现在可以拔下数据线。\n\n$nextStep")
    }

    private fun flash(request: Request) {
        val manager = usb ?: return
        if (!flashing.compareAndSet(false, true)) return
        endInstall()
        val device = request.device
        val installed = InstalledBadge(device.deviceName, runCatching { device.serialNumber }.getOrNull())
        val full = request.operation == Operation.INSTALL
        val title = if (full) "正在安装固件" else "正在更新固件"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        dialog = FlashDialog.Progress(title, "正在读取内置固件…")
        Thread({
            val result = try {
                val image = asset(if (full) "passport-module-full.bin" else "passport-module-app.bin")
                val partitions = asset("passport-partitions.bin")
                PassportUsbSerial(manager, request.device).use { serial ->
                    val restarted = Esp32C3Flasher(serial).flash(image, partitions, full) { step ->
                        runOnUiThread { if (!isDestroyed) dialog = FlashDialog.Progress(title, step) }
                    }
                    FlashResult(
                        if (restarted) "已写入并校验固件 ${BuildConfig.BADGE_FIRMWARE_VERSION}，胸牌正在重启。"
                        else "已写入并校验固件 ${BuildConfig.BADGE_FIRMWARE_VERSION}。胸牌若未重启，请手动重开。",
                        true,
                    )
                }
            } catch (failure: IOException) {
                FlashResult(failure.message ?: "请重新连接胸牌后再试。")
            } catch (failure: RuntimeException) {
                FlashResult(failure.message ?: "无法刷入固件，请重新连接胸牌后再试。")
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                FlashResult("刷机中断，请重新连接胸牌后重试。")
            } finally {
                flashing.set(false)
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                status = result.detail
                if (result.verified && full) {
                    installedBadge = installed
                    pairingProgress("${result.detail}\n启动后将自动进行蓝牙配对。")
                    window.decorView.postDelayed({
                        if (!isDestroyed) finishInstall()
                    }, 900)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    dialog = FlashDialog.Result(
                        if (result.verified) "固件更新完成" else "固件写入未完成", result.detail)
                }
            }
        }, "PassportUsbFlash").start()
    }

    private fun asset(filename: String) = assets.open("firmware/$filename").use { it.readAllBytes() }

    override fun onDestroy() {
        pairing?.close()
        unregisterReceiver(permission)
        super.onDestroy()
    }
}
