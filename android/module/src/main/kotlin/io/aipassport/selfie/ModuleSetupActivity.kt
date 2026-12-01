package io.aipassport.selfie

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@SuppressLint("MissingPermission")
class ModuleSetupActivity : ComponentActivity(), PassportLink.Listener {
    private data class Device(val bluetooth: BluetoothDevice, val label: String)

    private lateinit var prefs: SharedPreferences
    private lateinit var bluetooth: PassportLink
    private lateinit var updater: PassportUpdater
    private val main = Handler(Looper.getMainLooper())
    private val automaticUpdate = Runnable { updater.check(manual = false) }
    private val updatePermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        updater.permissionResult(this, updatePermissionLauncher)
    }
    private val updatePermissionLauncher: (Intent) -> Unit = { updatePermission.launch(it) }
    private var nfc: NfcAdapter? = null
    private var connection by mutableStateOf<ModuleConnection?>(null)
    private var firmwareSetting by mutableStateOf<String?>(null)
    private var pairingNote by mutableStateOf<String?>(null)
    private var candidates by mutableStateOf<List<Device>>(emptyList())
    private var choices by mutableStateOf<List<Device>?>(null)
    private var networkGranted by mutableStateOf(true)
    private var notificationsAllowed by mutableStateOf(false)
    private var pendingTag: String? = null
    private var reading = false
    private var foreground = false

    private val bindingPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshPermissions()
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED && networkAllowed()) {
            startBinding()
        } else {
            pairingNote = "首次绑定需要附近设备权限，Android 17 还需要局域网权限。"
        }
    }
    private val networkPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        refreshPermissions()
    }
    private val castingPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        refreshPermissions()
        if (allowed) ModuleConnection.read(prefs).connect(this)
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        refreshPermissions()
        if (notificationsAllowed) ConnectionNotificationService.start(this)
    }
    private val connectionChanged = Runnable(::refreshConnection)
    private val statusChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (ModuleConnection.changed(key)) refreshConnection()
    }
    private val bonds = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
            bluetooth.onBondChanged(device, intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE),
                intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.BOND_NONE))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(ModuleContract.PREFS, MODE_PRIVATE)
        bluetooth = PassportLink(this, this)
        updater = PassportUpdater.get(this)
        nfc = NfcAdapter.getDefaultAdapter(this)
        refreshConnection()
        refreshPermissions()
        prefs.registerOnSharedPreferenceChangeListener(statusChanged)
        ModuleConnection.observe(connectionChanged)
        registerReceiver(bonds, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), RECEIVER_EXPORTED)
        setContent {
            val current = connection
            if (current != null) {
                val address = current.address()
                val badgeLive = current.active() && current.status() == "正在向已绑定的胸牌投屏。"
                val observedFirmware = firmwareSetting.takeIf { badgeLive }
                val installed = BadgeFirmware.fromSetting(observedFirmware)
                val update = installed?.updateAdvice(BuildConfig.BADGE_FIRMWARE_VERSION, Wire.VERSION)
                val updateBadge = observedFirmware == BadgeFirmware.UPDATE_REQUIRED || update == BadgeFirmware.Update.BADGE
                val badgeNotice = when {
                    update == BadgeFirmware.Update.PHONE -> "胸牌使用更新的投屏协议。请更新手机模块。"
                    updateBadge && installed == null -> "胸牌固件未报告版本。可通过 USB 更新固件。"
                    updateBadge -> "有可用的胸牌固件更新。"
                    else -> null
                }
                PassportPage {
                    Text("AI Passport 自拍屏", style = MaterialTheme.typography.headlineMedium)
                    ConnectionPanel(
                        device = address?.let(::deviceName) ?: "尚未绑定胸牌",
                        detail = pairingNote ?: current.status(),
                        live = badgeLive,
                        busy = current.active(),
                    )
                    MainAction(if (current.active()) "停止投屏" else "发起投屏",
                        enabled = current.active() || current.canConnect(), action = ::castingAction)

                    SectionPanel("胸牌固件") {
                        if (badgeLive) {
                            VersionRow("已读取的版本", installed?.version() ?: "暂不可读")
                            VersionRow("App 内置版本", BuildConfig.BADGE_FIRMWARE_VERSION)
                        }
                        if (badgeNotice != null) {
                            Text(badgeNotice, style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary)
                        }
                        SecondaryAction(if (updateBadge) "更新胸牌固件" else "通过 USB 刷入胸牌固件", action = ::openFlash)
                    }
                    SectionPanel("连接设置") {
                        val bindingLabel = when {
                            address == null -> "绑定胸牌"
                            !ModuleContract.validTag(current.tag()) -> "登记碰一碰标签"
                            else -> "重新绑定胸牌"
                        }
                        SecondaryAction(bindingLabel, action = ::startBinding)
                        if (candidates.isNotEmpty() && pendingTag != null) {
                            SecondaryAction("选择胸牌") { choices = candidates }
                        }
                        if (!networkGranted) {
                            SecondaryAction("授予局域网权限") {
                                networkPermission.launch(ModuleContract.LOCAL_NETWORK_PERMISSION)
                            }
                        }
                        if (!notificationsAllowed) SecondaryAction("开启常驻通知", action = ::allowNotifications)
                        Text("首次使用时，在 LSPosed 启用系统框架、系统界面和 NFC 服务，然后重启手机。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    UpdatePanel(updater)
                }
            }
            if (choices == null && !reading) {
                UpdateDialog(updater) { updater.install(this, updatePermissionLauncher) }
            }
            choices?.let { devices ->
                PassportTheme {
                    AlertDialog(
                        onDismissRequest = { choices = null },
                        title = { Text("核对胸牌编号") },
                        text = {
                            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                devices.forEach { device ->
                                    TextButton(onClick = {
                                        choices = null
                                        candidates = emptyList()
                                        bluetooth.connect(device.bluetooth)
                                    }, modifier = Modifier.fillMaxWidth()) { Text(device.label) }
                                }
                            }
                        },
                        confirmButton = { TextButton(onClick = { choices = null }) { Text("取消") } },
                    )
                }
            }
        }
    }

    private fun refreshConnection() {
        val latest = ModuleConnection.read(prefs)
        if (latest.active()) pairingNote = null
        connection = latest
        val prefix = BadgeFirmware.bindingPrefix(latest.tag(), latest.address())
        firmwareSetting = prefs.getString(ModuleContract.BADGE_FIRMWARE, null)
            ?.takeIf { it.startsWith(prefix) }?.substring(prefix.length)
    }

    private fun refreshPermissions() {
        networkGranted = networkAllowed()
        notificationsAllowed = ConnectionNotificationService.allowed(this)
    }

    private fun networkAllowed() = Build.VERSION.SDK_INT < 37 ||
        checkSelfPermission(ModuleContract.LOCAL_NETWORK_PERMISSION) == PackageManager.PERMISSION_GRANTED

    private fun castingAction() {
        pairingNote = null
        val current = ModuleConnection.read(prefs)
        if (current.active()) current.stop(this)
        else if (current.canConnect()) {
            if (networkAllowed()) current.connect(this)
            else castingPermission.launch(ModuleContract.LOCAL_NETWORK_PERMISSION)
        }
    }

    private fun allowNotifications() {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        }
    }

    private fun openFlash() {
        ModuleConnection.read(prefs).stop(this)
        startActivity(Intent(this, UsbFlashActivity::class.java))
    }

    private fun deviceName(address: String) = "Passport-" + address.takeLast(5).replace(":", "")

    private fun startBinding() {
        val permissions = listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.toMutableList()
        if (!networkAllowed()) permissions.add(ModuleContract.LOCAL_NETWORK_PERMISSION)
        if (permissions.isNotEmpty()) {
            bindingPermissions.launch(permissions.toTypedArray())
            return
        }
        if (nfc?.isEnabled != true) {
            pairingNote = "请先开启手机 NFC。"
            return
        }
        bluetooth.close()
        pendingTag = null
        candidates = emptyList()
        reading = true
        enableReader()
        pairingNote = "把手机靠近胸牌 NFC 区域，然后核对胸牌屏幕上的编号。"
    }

    private fun enableReader() {
        if (!foreground || !reading) return
        nfc?.enableReaderMode(this, { tag ->
            val id = ModuleContract.tagId(tag.id)
            runOnUiThread {
                if (!foreground || !reading) return@runOnUiThread
                if (id == null) {
                    pairingNote = "请重新触碰胸牌，读取可绑定的识别码。"
                    return@runOnUiThread
                }
                nfc?.disableReaderMode(this)
                reading = false
                pendingTag = id
                pairingNote = "已读取标签，正在搜索附近胸牌。"
                val existing = ModuleConnection.read(prefs)
                bluetooth.scan(if (ModuleContract.validTag(existing.tag())) null else existing.address())
            }
        }, NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK, null)
    }

    override fun onBondVerified(address: String, phoneHotspotSupported: Boolean): Boolean {
        val tag = pendingTag
        if (tag != null && phoneHotspotSupported) {
            val change = prefs.edit().putString(ModuleContract.TAG, tag).putString(ModuleContract.ADDRESS, address)
            if (tag != prefs.getString(ModuleContract.TAG, null) || address != prefs.getString(ModuleContract.ADDRESS, null)) {
                change.remove(ModuleContract.BADGE_FIRMWARE)
            }
            change.apply()
            pairingNote = null
            if (!ModuleConnection.read(prefs).active()) ModuleConnection.publish(false, "绑定完成，可以发起投屏。")
            refreshConnection()
        } else {
            pairingNote = "这枚胸牌的固件暂不支持投屏。"
        }
        pendingTag = null
        candidates = emptyList()
        return false
    }

    override fun onCandidate(device: BluetoothDevice, name: String) {
        if (candidates.none { it.bluetooth.address == device.address }) candidates = candidates + Device(device, name)
        pairingNote = "已找到胸牌，核对编号后点击「选择胸牌」。"
    }

    override fun onScanFinished() {
        if (candidates.isEmpty() && pendingTag != null) pairingNote = "请靠近开机的胸牌后重新绑定。"
    }

    override fun onStatus(title: String, detail: String) { pairingNote = "$title\n$detail" }
    override fun onConnected(address: String) = Unit
    override fun onDisconnected(reason: String) { pairingNote = reason }
    override fun onShutter(token: Int) = Unit

    override fun onResume() {
        super.onResume()
        refreshConnection()
        refreshPermissions()
        ConnectionNotificationService.start(this)
        foreground = true
        enableReader()
        main.postDelayed(automaticUpdate, 2000)
    }

    override fun onPause() {
        main.removeCallbacks(automaticUpdate)
        if (reading) nfc?.disableReaderMode(this)
        foreground = false
        super.onPause()
    }

    override fun onDestroy() {
        unregisterReceiver(bonds)
        ModuleConnection.removeObserver(connectionChanged)
        prefs.unregisterOnSharedPreferenceChangeListener(statusChanged)
        bluetooth.close()
        super.onDestroy()
    }
}
