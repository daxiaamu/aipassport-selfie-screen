package io.aipassport.selfie

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter

@SuppressLint("MissingPermission")
internal class UsbBadgeBond(
    private val context: Context,
    private val progress: (String) -> Unit,
    private val completed: (String?, String) -> Unit,
) : PassportLink.Listener, AutoCloseable {
    private val link = PassportLink(context, this)
    private var offer: UsbPairingOffer? = null
    private var registered = false
    private var submitted = false
    private var pinRejected = false
    private val events = object : BroadcastReceiver() {
        override fun onReceive(unused: Context, intent: Intent) {
            val ticket = offer ?: return
            val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
            if (device.address != ticket.address()) return
            if (!submitted && intent.action == BluetoothDevice.ACTION_PAIRING_REQUEST &&
                intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1) == BluetoothDevice.PAIRING_VARIANT_PIN) {
                submitted = try {
                    device.setPin(ticket.passkey().toByteArray(Charsets.US_ASCII))
                } catch (_: SecurityException) {
                    false
                }
                pinRejected = !submitted
                if (submitted) {
                    if (isOrderedBroadcast) abortBroadcast()
                    progress("已提交 USB 验证码，等待系统完成蓝牙配对。")
                }
            } else if (intent.action == BluetoothDevice.ACTION_BOND_STATE_CHANGED) {
                link.onBondChanged(device, intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE),
                    intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.BOND_NONE))
            }
        }
    }

    fun start(ticket: UsbPairingOffer) {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter?.isEnabled != true) {
            finish(null, "请开启手机蓝牙，再继续安装。")
            return
        }
        val device = adapter.getRemoteDevice(ticket.address())
        if (device.bondState == BluetoothDevice.BOND_BONDED) {
            finish(null, "请先在手机蓝牙设置中取消这枚胸牌的旧配对，再回到这里继续安装。")
            return
        }
        if (device.bondState == BluetoothDevice.BOND_BONDING) {
            finish(null, "系统正在与这枚胸牌配对。请等待当前配对结束，再回到这里继续安装。")
            return
        }
        offer = ticket
        val filter = IntentFilter(BluetoothDevice.ACTION_PAIRING_REQUEST).apply {
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            priority = IntentFilter.SYSTEM_HIGH_PRIORITY - 1
        }
        context.registerReceiver(events, filter, "android.permission.BLUETOOTH_PRIVILEGED",
            null, Context.RECEIVER_EXPORTED)
        registered = true
        link.connect(device)
    }

    private fun finish(address: String?, detail: String) {
        close()
        completed(address, detail)
    }

    override fun onBondVerified(address: String, phoneHotspotSupported: Boolean): Boolean {
        if (phoneHotspotSupported && address == offer?.address()) {
            finish(address, "蓝牙配对已完成，可以拔下数据线。")
        } else {
            finish(null, "系统蓝牙已连接，请检查胸牌固件是否支持投屏。")
        }
        return false
    }

    override fun onStatus(title: String, detail: String) {
        progress("正在为 USB 连接的胸牌配对…")
    }

    override fun onDisconnected(reason: String) {
        val detail = if (pinRejected) "系统未接受自动提交的验证码。可以在 App 首页通过碰一碰配对。"
            else "USB 配对未完成。请确认胸牌已启动，保持数据线连接，再继续安装。"
        finish(null, detail)
    }
    override fun onCandidate(device: BluetoothDevice, name: String) = Unit
    override fun onScanFinished() = Unit
    override fun onConnected(address: String) = Unit
    override fun onShutter(token: Int) = Unit

    override fun close() {
        if (registered) context.unregisterReceiver(events)
        registered = false
        offer = null
        link.close()
    }
}
