package io.aipassport.selfie;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.nfc.NfcAdapter;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.LinkedHashMap;

@SuppressLint("MissingPermission")
public final class ModuleSetupActivity extends Activity implements PassportLink.Listener {
    private record Device(BluetoothDevice bluetooth, String label) {}

    private final LinkedHashMap<String, Device> candidates = new LinkedHashMap<>();
    private PassportLink bluetooth;
    private NfcAdapter nfc;
    private SharedPreferences prefs;
    private TextView binding;
    private TextView status;
    private Button casting;
    private Button choose;
    private Button resumeCasting;
    private Button allowNetwork;
    private Button allowNotifications;
    private String pendingTag;
    private boolean reading;
    private boolean foreground;

    private final Runnable connectionChanged = this::refreshConnection;
    private final SharedPreferences.OnSharedPreferenceChangeListener statusChanged = (p, key) -> {
        if (ModuleConnection.changed(key)) refreshConnection();
    };
    private final BroadcastReceiver bonds = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
            if (device != null) bluetooth.onBondChanged(device,
                    intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE),
                    intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.BOND_NONE));
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences(ModuleContract.PREFS, MODE_PRIVATE);
        bluetooth = new PassportLink(this, this);
        nfc = NfcAdapter.getDefaultAdapter(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff191720);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(bars.left + dp(24), bars.top + dp(26), bars.right + dp(24), bars.bottom + dp(24));
            return insets;
        });
        root.addView(text("AI Passport 镜像", 28, Color.WHITE));
        binding = text("", 16, 0xffffb593);
        binding.setPadding(0, dp(20), 0, dp(10));
        root.addView(binding);
        status = text("", 14, 0xffcec3d2);
        root.addView(status);
        casting = button("发起投屏");
        casting.setOnClickListener(view -> castingAction());
        root.addView(casting);
        resumeCasting = button("恢复投屏");
        resumeCasting.setOnClickListener(view -> prefs.edit().remove(ModuleContract.PHASE)
                .remove(ModuleContract.BLOCKED).putString(ModuleContract.STATUS, "投屏已恢复，可以再次发起。").apply());
        root.addView(resumeCasting);
        root.addView(text("在 LSPosed 启用「系统框架」「系统界面」「NFC 服务」后重启手机。绑定后也可碰胸牌投屏。",
                15, 0xffcec3d2));
        allowNetwork = button("授予局域网权限");
        allowNetwork.setOnClickListener(view ->
                requestPermissions(new String[] {ModuleContract.LOCAL_NETWORK_PERMISSION}, 10));
        root.addView(allowNetwork);
        allowNotifications = button("开启常驻通知");
        allowNotifications.setOnClickListener(view -> {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 11);
            } else {
                startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
            }
        });
        root.addView(allowNotifications);
        Button bind = button("绑定胸牌");
        bind.setOnClickListener(view -> startBinding());
        root.addView(bind);
        choose = button("选择胸牌");
        choose.setVisibility(View.GONE);
        choose.setOnClickListener(view -> chooseDevice());
        root.addView(choose);
        Button flash = button("通过 USB 刷入胸牌固件");
        flash.setOnClickListener(view -> {
            var connection = ModuleConnection.read(prefs);
            if (connection.active()) connection.stop(this);
            startActivity(new Intent(this, UsbFlashActivity.class));
        });
        root.addView(flash);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(root);
        setContentView(scroll);
        refreshConnection();
        updateNetworkButton();
        prefs.registerOnSharedPreferenceChangeListener(statusChanged);
        ModuleConnection.observe(connectionChanged);
        registerReceiver(bonds, new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), RECEIVER_EXPORTED);
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    private TextView text(String value, int sp, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sp);
        view.setTextColor(color);
        return view;
    }

    private Button button(String label) {
        Button view = new Button(this);
        view.setText(label);
        view.setAllCaps(false);
        return view;
    }

    private void refreshConnection() {
        var connection = ModuleConnection.read(prefs);
        String address = connection.address();
        binding.setText(address == null ? "尚未绑定胸牌" : "已绑定 " + deviceName(address));
        status.setText(connection.status());
        casting.setText(connection.active() ? "停止投屏" : "发起投屏");
        casting.setEnabled(connection.active() || connection.canConnect());
        resumeCasting.setVisibility(connection.blocked() ? View.VISIBLE : View.GONE);
    }

    private void castingAction() {
        var connection = ModuleConnection.read(prefs);
        if (connection.active()) {
            connection.stop(this);
        } else if (connection.canConnect()) {
            if (networkAllowed()) connection.connect(this);
            else requestPermissions(new String[] {ModuleContract.LOCAL_NETWORK_PERMISSION}, 12);
        }
    }

    private boolean networkAllowed() {
        return Build.VERSION.SDK_INT < 37 || checkSelfPermission(ModuleContract.LOCAL_NETWORK_PERMISSION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void updateNetworkButton() {
        allowNetwork.setVisibility(networkAllowed() ? View.GONE : View.VISIBLE);
    }

    private void updateConnectionNotification() {
        boolean allowed = ConnectionNotificationService.allowed(this);
        allowNotifications.setVisibility(allowed ? View.GONE : View.VISIBLE);
        if (allowed) ConnectionNotificationService.start(this);
    }

    private static String deviceName(String address) {
        return "Passport-" + address.substring(address.length() - 5).replace(":", "");
    }

    private void startBinding() {
        var requested = new ArrayList<String>();
        for (String permission : new String[] {Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT}) {
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) requested.add(permission);
        }
        if (!networkAllowed()) requested.add(ModuleContract.LOCAL_NETWORK_PERMISSION);
        if (!requested.isEmpty()) {
            requestPermissions(requested.toArray(new String[0]), 9);
            return;
        }
        if (nfc == null || !nfc.isEnabled()) {
            status.setText("请先开启手机 NFC。");
            return;
        }
        bluetooth.close();
        pendingTag = null;
        candidates.clear();
        choose.setVisibility(View.GONE);
        reading = true;
        enableReader();
        status.setText("把手机靠近胸牌 NFC 区域，然后核对胸牌屏幕上的编号。");
    }

    private void enableReader() {
        if (!foreground || !reading || nfc == null) return;
        nfc.enableReaderMode(this, tag -> {
            String id = ModuleContract.tagId(tag.getId());
            runOnUiThread(() -> {
                if (!foreground || !reading) return;
                if (id == null) {
                    status.setText("标签没有可绑定的识别码，请重新触碰胸牌。");
                    return;
                }
                stopReader();
                pendingTag = id;
                status.setText("已读取标签，正在搜索附近胸牌。");
                bluetooth.scan(null);
            });
        }, NfcAdapter.FLAG_READER_NFC_A | NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK, null);
    }

    private void stopReader() {
        if (reading && foreground && nfc != null) nfc.disableReaderMode(this);
        reading = false;
    }

    @Override public void onRequestPermissionsResult(int request, String[] names, int[] grants) {
        super.onRequestPermissionsResult(request, names, grants);
        updateNetworkButton();
        if (request == 11) updateConnectionNotification();
        if (request == 12 && networkAllowed()) ModuleConnection.read(prefs).connect(this);
        if (request != 9) return;
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                && networkAllowed()) {
            startBinding();
        } else {
            status.setText("首次绑定需要附近设备权限，Android 17 还需要局域网权限。");
        }
    }

    private void chooseDevice() {
        var choices = new ArrayList<>(candidates.values());
        if (choices.isEmpty() || pendingTag == null) return;
        new AlertDialog.Builder(this).setTitle("请选择与胸牌编号一致的设备")
                .setItems(choices.stream().map(Device::label).toArray(String[]::new), (dialog, index) -> {
                    choose.setVisibility(View.GONE);
                    bluetooth.connect(choices.get(index).bluetooth());
                }).setNegativeButton("取消", null).show();
    }

    @Override public boolean onBondVerified(String address, boolean phoneHotspotSupported) {
        if (pendingTag != null && phoneHotspotSupported) {
            prefs.edit().putString(ModuleContract.TAG, pendingTag).putString(ModuleContract.ADDRESS, address)
                    .putString(ModuleContract.STATUS, "绑定完成，可以发起投屏。").apply();
            ModuleProvider.sendWithIdentity(this, new Intent(ModuleContract.NFC_BINDING_CHANGED)
                    .setPackage(ModuleContract.NFC_PACKAGE));
            refreshConnection();
        } else {
            status.setText("请先刷入支持 LSPosed 投屏的胸牌固件。");
        }
        pendingTag = null;
        return false;
    }

    @Override public void onCandidate(BluetoothDevice device, String name) {
        candidates.putIfAbsent(device.getAddress(), new Device(device, name));
        choose.setVisibility(View.VISIBLE);
        status.setText("已找到胸牌，核对编号后点击「选择胸牌」。");
    }

    @Override public void onScanFinished() {
        if (candidates.isEmpty()) status.setText("没找到已开机的胸牌，请靠近后重新绑定。");
    }

    @Override public void onStatus(String title, String detail) { status.setText(title + "\n" + detail); }
    @Override public void onConnected(String address) {}
    @Override public void onDisconnected(String detail) { status.setText(detail); }
    @Override public void onShutter(int token) {}

    @Override protected void onResume() {
        super.onResume();
        refreshConnection();
        updateNetworkButton();
        updateConnectionNotification();
        foreground = true;
        enableReader();
    }

    @Override protected void onPause() {
        if (reading && nfc != null) nfc.disableReaderMode(this);
        foreground = false;
        super.onPause();
    }

    @Override protected void onDestroy() {
        unregisterReceiver(bonds);
        ModuleConnection.removeObserver(connectionChanged);
        prefs.unregisterOnSharedPreferenceChangeListener(statusChanged);
        bluetooth.close();
        super.onDestroy();
    }
}
