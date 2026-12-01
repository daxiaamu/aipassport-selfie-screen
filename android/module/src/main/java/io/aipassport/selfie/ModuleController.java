package io.aipassport.selfie;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.SoftApConfiguration;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiSsid;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.ParcelUuid;
import android.os.RemoteException;
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.Executor;

import de.robv.android.xposed.XposedHelpers;

@SuppressLint("MissingPermission")
final class ModuleController {
    private static final String TAG = "PassportModule";
    private static final int FRAME_MS = 150;
    private static final int FRAME_FRESH_MS = 6000;
    private static final String USER_SWITCHED = "android.intent.action.USER_SWITCHED";

    private final Context context;
    private final Messenger app;
    private final Messenger appCommands;
    private final HandlerThread stateThread;
    private final HandlerThread screenThread;
    private final Handler control;
    private final Handler capture;
    private final IBinder.DeathRecipient appDeath;
    private final SecureRandom random = new SecureRandom();
    private volatile Session active;
    private boolean closing;
    private boolean endedByBadge;
    private volatile boolean closed;

    private ModuleController(Context context, Messenger app) {
        this.context = context;
        this.app = app;
        stateThread = new HandlerThread("PassportModuleControl");
        stateThread.start();
        control = new Handler(stateThread.getLooper()) {
            @Override public void dispatchMessage(Message message) {
                try {
                    super.dispatchMessage(message);
                } catch (RuntimeException | Error error) {
                    Log.w(TAG, "Module operation failed", error);
                    String messageText = "系统投屏操作失败，请查看 PassportModule 日志。";
                    stop(active, messageText);
                }
            }
        };
        appCommands = new Messenger(new Handler(control.getLooper(), this::receiveAppCommand));
        appDeath = () -> control.post(() -> stop(active, "App 后台服务已结束。"));
        screenThread = new HandlerThread("PassportModuleCapture");
        screenThread.start();
        capture = new Handler(screenThread.getLooper());
    }

    static void register(Context context) {
        IntentFilter filter = new IntentFilter(ModuleContract.CAST_REQUEST);
        filter.addAction(ModuleContract.CAST_CANCEL);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(USER_SWITCHED);
        context.registerReceiver(new BroadcastReceiver() {
            private ModuleController current;

            @Override public void onReceive(Context unused, Intent intent) {
                String action = intent.getAction();
                if (Intent.ACTION_SCREEN_OFF.equals(action) || USER_SWITCHED.equals(action)) {
                    if (current != null) current.cancel("手机已锁屏或切换用户，投屏已停止。");
                    return;
                }
                if (!ModuleContract.senderIs(context, ModuleContract.PACKAGE, getSentFromUid(), false)) return;
                Messenger client = intent.getParcelableExtra(CastBridge.CLIENT, Messenger.class);
                if (client == null || !client.getBinder().isBinderAlive()) return;
                if (ModuleContract.CAST_CANCEL.equals(action)) {
                    if (current != null && current.app.equals(client)) current.cancel("已停止投屏。");
                    return;
                }
                if (current != null && !current.closed) {
                    if (!current.app.equals(client)) {
                        try { client.send(appMessage(CastBridge.FINISHED, 0, "上一轮投屏正在结束，请稍后再试。")); }
                        catch (RemoteException ignored) { }
                    }
                    return;
                }
                String address = intent.getStringExtra(ModuleContract.ADDRESS);
                if (address == null || !BluetoothAdapter.checkBluetoothAddress(address)
                        || !ModuleContract.validTag(intent.getStringExtra(ModuleContract.TAG))) return;
                current = new ModuleController(context, client);
                current.connect(address);
            }
        }, filter, Context.RECEIVER_EXPORTED);
    }

    private void connect(String address) {
        control.post(() -> {
            try {
                app.getBinder().linkToDeath(appDeath, 0);
                Message ready = Message.obtain(null, CastBridge.READY);
                ready.replyTo = appCommands;
                app.send(ready);
                start(address);
            } catch (RemoteException error) {
                stop(active, "App 后台服务已结束。");
            }
        });
    }

    private void cancel(String detail) {
        if (!closed) control.post(() -> stop(active, detail));
    }

    private boolean receiveAppCommand(Message message) {
        if (closing || !app.equals(message.replyTo)
                || !ModuleContract.senderIs(context, ModuleContract.PACKAGE, message.sendingUid, false)) return true;
        if (message.what == CastBridge.STOP) stop(active, "已停止投屏。");
        else if (message.what == CastBridge.RETRY_HOTSPOT && active != null) startHotspot(active);
        return true;
    }

    private boolean ownerUnlocked() {
        Object user = XposedHelpers.callStaticMethod(ActivityManager.class, "getCurrentUser");
        return Integer.valueOf(0).equals(user) && ModuleContract.unlocked(context);
    }

    private void start(String address) {
        if (!ownerUnlocked()) {
            stop(null, "请解锁手机后发起投屏。");
            return;
        }
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            stop(null, "蓝牙未开启。");
            return;
        }
        BluetoothDevice device = adapter.getRemoteDevice(address);
        if (device.getBondState() != BluetoothDevice.BOND_BONDED) {
            stop(null, "胸牌蓝牙绑定已失效，请在模块设置中重新绑定。");
            return;
        }
        byte[] key = new byte[16];
        random.nextBytes(key);
        SystemScreen screen;
        try {
            screen = new SystemScreen(context);
        } catch (RuntimeException | Error error) {
            Log.w(TAG, "Screen capture API unavailable", error);
            stop(null, "此 ROM 的截屏接口不可用，已取消投屏。");
            return;
        }
        Session session = new Session(adapter, device, screen, key);
        active = session;
        try {
            Intent transport = new Intent(ModuleContract.TRANSPORT).setPackage(ModuleContract.FRAMEWORK_PACKAGE)
                    .putExtra(FrameworkTransport.CLIENT, session.events);
            ModuleContract.broadcast(context, transport);
            control.postDelayed(session.transportTimeout, 5000);
        } catch (RuntimeException | Error e) {
            Log.w(TAG, "Cannot start phone session", e);
            stop(session, "无法启动手机投屏。");
        }
    }

    private void startHotspot(Session session) {
        if (active != session || session.hotspotRequest != null) return;
        if (!ownerUnlocked()) {
            stop(session, "手机已锁屏，投屏已停止。");
            return;
        }
        WifiManager wifi = context.getSystemService(WifiManager.class);
        if (wifi == null) {
            stop(session, "手机 Wi-Fi 服务不可用。");
            return;
        }
        var callback = new WifiManager.LocalOnlyHotspotCallback() {
            @Override public void onStarted(WifiManager.LocalOnlyHotspotReservation reservation) {
                if (active != session || session.hotspotRequest != this) {
                    reservation.close();
                    return;
                }
                session.hotspot = reservation;
                session.hotspotConflict = false;
                if (!ownerUnlocked()) {
                    stop(session, "手机已锁屏。");
                    return;
                }
                SoftApConfiguration config = reservation.getSoftApConfiguration();
                @SuppressWarnings("deprecation") String name = config.getSsid();
                String password = config.getPassphrase();
                if (name == null || password == null) {
                    stop(session, "本地热点没有可用的 WPA2 配置。");
                    return;
                }
                byte[] credentials = HotspotCredentials.encode(name, password, session.port, session.key);
                if (session.credentials != null && !Arrays.equals(session.credentials, credentials)) {
                    stop(session, "系统更换了本地热点凭据，待胸牌退出重连后请重新触碰。");
                    return;
                }
                session.hotspotConfig = config;
                if (session.credentials != null) {
                    status("本地热点已恢复，正在等待胸牌自动重连。");
                    pairGatt(session);
                    return;
                }
                session.credentials = credentials;
                status("热点已启动，正在连接胸牌蓝牙。");
                session.watchCancellation();
                pairGatt(session);
            }

            @Override public void onFailed(int reason) {
                if (active != session || session.hotspotRequest != this) return;
                session.hotspotRequest = null;
                if (reason == ERROR_INCOMPATIBLE_MODE || (session.reconnecting
                        && (reason == ERROR_NO_CHANNEL || reason == ERROR_GENERIC))) {
                    if (session.hotspot != null) hotspotInterrupted(session);
                    if (reason == ERROR_INCOMPATIBLE_MODE && !session.hotspotConflict) {
                        session.hotspotConflict = true;
                        status("个人热点等 Wi-Fi 模式暂时占用本地热点，正在等待恢复。");
                    }
                    sendApp(CastBridge.HOTSPOT_UNAVAILABLE, 0, null);
                } else {
                    stop(session, "Android 无法启动本地热点（" + reason + "）。");
                }
            }

            @Override public void onStopped() {
                if (active != session || session.hotspotRequest != this) return;
                session.hotspotRequest = null;
                session.hotspotConflict = false;
                hotspotInterrupted(session);
                status("本地热点已关闭，正在恢复胸牌连接。");
                sendApp(CastBridge.HOTSPOT_UNAVAILABLE, 0, null);
            }
        };
        var delivery = new WifiManager.LocalOnlyHotspotCallback() {
            @Override public void onStarted(WifiManager.LocalOnlyHotspotReservation reservation) {
                if (!control.post(() -> callback.onStarted(reservation))) reservation.close();
            }

            @Override public void onFailed(int reason) { control.post(() -> callback.onFailed(reason)); }

            @Override public void onStopped() { control.post(callback::onStopped); }
        };
        session.wifi = wifi;
        session.hotspotRequest = callback;
        try {
            if (session.hotspotConfig == null) session.hotspotConfig = createHotspotConfig();
            Executor executor = context.getMainExecutor();
            XposedHelpers.callMethod(wifi, "startLocalOnlyHotspot", session.hotspotConfig, executor, delivery);
        } catch (NoSuchMethodError | UnsupportedOperationException e) {
            Log.d(TAG, "Configured hotspot unavailable, using system default", e);
            wifi.startLocalOnlyHotspot(delivery, new Handler(Looper.getMainLooper()));
        }
    }

    private void hotspotInterrupted(Session session) {
        session.hotspot = null;
        session.waitForReconnect();
        session.send(FrameworkTransport.HOTSPOT_STOPPED, 0, 0, null);
    }

    private SoftApConfiguration createHotspotConfig() {
        byte[] suffix = new byte[4];
        byte[] password = new byte[12];
        random.nextBytes(suffix);
        random.nextBytes(password);
        Class<?> builderClass = XposedHelpers.findClass("android.net.wifi.SoftApConfiguration$Builder", null);
        Object builder = XposedHelpers.newInstance(builderClass);
        var ssid = WifiSsid.fromBytes(("Passport-" + HexFormat.of().formatHex(suffix))
                .getBytes(StandardCharsets.UTF_8));
        XposedHelpers.callMethod(builder, "setWifiSsid", ssid);
        XposedHelpers.callMethod(builder, "setPassphrase", HexFormat.of().formatHex(password),
                SoftApConfiguration.SECURITY_TYPE_WPA2_PSK);
        XposedHelpers.callMethod(builder, "setBand", SoftApConfiguration.BAND_2GHZ);
        return (SoftApConfiguration) XposedHelpers.callMethod(builder, "build");
    }

    private void pairGatt(Session session) {
        if (active != session || session.hotspot == null || session.gatt != null || session.supplied) return;
        session.tries++;
        session.gatt = session.device.connectGatt(context, false, new BluetoothGattCallback() {
            @Override public void onConnectionStateChange(BluetoothGatt gatt, int result, int state) {
                if (!session.isGatt(gatt)) return;
                if (result != BluetoothGatt.GATT_SUCCESS || state == BluetoothProfile.STATE_DISCONNECTED) {
                    retryGatt(session);
                } else if (state == BluetoothProfile.STATE_CONNECTED && !gatt.requestMtu(128)) {
                    retryGatt(session);
                }
            }

            @Override public void onMtuChanged(BluetoothGatt gatt, int mtu, int result) {
                if (!session.isGatt(gatt)) return;
                if (result != BluetoothGatt.GATT_SUCCESS || mtu - 3 < session.credentials.length
                        || !gatt.discoverServices()) retryGatt(session);
            }

            @Override public void onServicesDiscovered(BluetoothGatt gatt, int result) {
                if (!session.isGatt(gatt)) return;
                if (result != BluetoothGatt.GATT_SUCCESS) {
                    retryGatt(session);
                    return;
                }
                var service = gatt.getService(Wire.SERVICE);
                var config = service == null ? null : service.getCharacteristic(Wire.PHONE_CONFIG);
                if (config == null) {
                    stop(session, "胸牌固件缺少模块投屏入口。");
                    return;
                }
                var firmware = service.getCharacteristic(Wire.FIRMWARE);
                if (firmware == null) {
                    if (!session.checkedGattCache) {
                        session.checkedGattCache = true;
                        try {
                            if (Boolean.TRUE.equals(XposedHelpers.callMethod(gatt, "refresh")) && gatt.discoverServices()) {
                                return;
                            }
                        } catch (RuntimeException | LinkageError error) {
                            Log.d(TAG, "BLE service cache refresh unavailable", error);
                        }
                    }
                    session.reportFirmware(null, true);
                } else if (gatt.readCharacteristic(firmware)) {
                    return;
                }
                writeCredentials(gatt, config);
            }

            @Override public void onCharacteristicRead(BluetoothGatt gatt,
                    BluetoothGattCharacteristic characteristic, byte[] value, int result) {
                if (!session.isGatt(gatt) || !Wire.FIRMWARE.equals(characteristic.getUuid())) return;
                BadgeFirmware firmware = result == BluetoothGatt.GATT_SUCCESS ? BadgeFirmware.fromWire(value) : null;
                if (firmware != null) {
                    session.reportFirmware(value, false);
                    if (firmware.protocol() != Wire.VERSION) {
                        stop(session, "胸牌协议与手机模块不匹配，请查看固件更新提示。");
                        return;
                    }
                }
                var service = gatt.getService(Wire.SERVICE);
                writeCredentials(gatt, service == null ? null : service.getCharacteristic(Wire.PHONE_CONFIG));
            }

            private void writeCredentials(BluetoothGatt gatt, BluetoothGattCharacteristic config) {
                if (config == null || gatt.writeCharacteristic(config, session.credentials,
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) != BluetoothStatusCodes.SUCCESS) {
                    retryGatt(session);
                }
            }

            @Override public void onCharacteristicWrite(BluetoothGatt gatt,
                    BluetoothGattCharacteristic config, int result) {
                if (!session.isGatt(gatt) || !Wire.PHONE_CONFIG.equals(config.getUuid())) return;
                if (result == BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH) {
                    stop(session, "胸牌固件协议不匹配，请更新胸牌固件。");
                    return;
                }
                if (result != BluetoothGatt.GATT_SUCCESS) {
                    retryGatt(session);
                    return;
                }
                session.supplied = true;
                session.closeGatt();
                status("胸牌正在加入手机热点。");
            }
        }, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, control);
        if (session.gatt == null) retryGatt(session);
        else control.postDelayed(session.gattTimeout, 8500);
    }

    private void retryGatt(Session session) {
        session.closeGatt();
        if (session.supplied) return;
        if (session.tries >= 4) {
            status("胸牌蓝牙协商未确认，继续等待已经下发的连接。");
        } else {
            control.postDelayed(session.gattRetry, 750);
        }
    }

    private void stop(Session session, String detail) {
        if (closing || session != active) return;
        closing = true;
        active = null;
        if (session == null) {
            finish(detail);
            return;
        }
        control.removeCallbacks(session.transportTimeout);
        control.removeCallbacks(session.gattRetry);
        control.removeCallbacks(session.frameStale);
        capture.removeCallbacks(session.captureFrame);
        session.stopWatchingCancellation();
        try {
            session.closeGatt();
        } catch (RuntimeException | Error error) {
            Log.w(TAG, "Unable to close GATT", error);
        }
        session.send(FrameworkTransport.CLOSE, 0, 0, null);
        session.endpoint = null;
        WifiManager.LocalOnlyHotspotReservation hotspot = session.hotspot;
        control.postDelayed(() -> {
            try {
                if (hotspot != null) hotspot.close();
                else if (session.hotspotRequest != null && session.wifi != null) {
                    XposedHelpers.callMethod(session.wifi, "cancelLocalOnlyHotspotRequest");
                }
            } catch (RuntimeException | Error error) {
                Log.w(TAG, "Unable to close hotspot", error);
            }
            finish(detail);
        }, hotspot == null ? 0 : 550);
    }

    private void finish(String detail) {
        try { app.getBinder().unlinkToDeath(appDeath, 0); }
        catch (NoSuchElementException ignored) { }
        closed = true;
        sendApp(CastBridge.FINISHED, endedByBadge ? 1 : 0, detail);
        screenThread.quitSafely();
        stateThread.quitSafely();
        Log.i(TAG, detail);
    }

    private void status(String value) {
        Log.i(TAG, value);
        sendApp(CastBridge.STATUS, 0, value);
    }

    private void sendApp(int operation, int value, String detail) {
        try { app.send(appMessage(operation, value, detail)); }
        catch (RemoteException ignored) { }
    }

    private static Message appMessage(int operation, int value, String detail) {
        Message message = Message.obtain(null, operation, value, 0);
        if (detail != null) message.getData().putString(ModuleContract.STATUS, detail);
        return message;
    }

    private final class Session {
        final BluetoothAdapter adapter;
        final BluetoothDevice device;
        final SystemScreen screen;
        final byte[] key;
        final Runnable transportTimeout = () -> stop(this, "系统框架投屏服务未就绪，请检查 LSPosed 作用域。");
        final Runnable gattTimeout = () -> retryGatt(this);
        final Runnable gattRetry = () -> pairGatt(this);
        final Runnable captureFrame = this::frame;
        final Runnable frameStale = this::markFrameStale;
        final Messenger events = new Messenger(new Handler(control.getLooper(), this::receive));
        Messenger endpoint;
        int port;
        WifiManager wifi;
        WifiManager.LocalOnlyHotspotReservation hotspot;
        WifiManager.LocalOnlyHotspotCallback hotspotRequest;
        SoftApConfiguration hotspotConfig;
        boolean hotspotConflict;
        boolean reconnecting;
        BluetoothGatt gatt;
        BluetoothLeScanner cancellationScanner;
        ScanCallback cancellationWatch;
        byte[] credentials;
        int tries;
        boolean checkedGattCache;
        boolean supplied;
        volatile boolean frameRequested;
        boolean showingFrames;
        int emptyFrames;

        Session(BluetoothAdapter adapter, BluetoothDevice device, SystemScreen screen, byte[] key) {
            this.adapter = adapter;
            this.device = device;
            this.screen = screen;
            this.key = key;
        }

        private void reportFirmware(byte[] value, boolean updateRequired) {
            Bundle report = new Bundle();
            report.putByteArray(ModuleContract.BADGE_FIRMWARE, value);
            report.putBoolean(BadgeFirmware.UPDATE_REQUIRED, updateRequired);
            Message message = Message.obtain(null, CastBridge.FIRMWARE);
            message.setData(report);
            try {
                app.send(message);
            } catch (RemoteException error) {
                Log.d(TAG, "Could not report badge firmware version", error);
            }
        }

        void watchCancellation() {
            if (cancellationWatch != null) return;
            try {
                BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
                if (scanner == null) return;
                byte[] expected = SecureRecords.cancelToken(key);
                ParcelUuid serviceData = new ParcelUuid(Wire.CANCEL_DATA);
                var filter = new ScanFilter.Builder().setDeviceAddress(device.getAddress()).build();
                var settings = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
                cancellationScanner = scanner;
                cancellationWatch = new ScanCallback() {
                    @Override public void onScanResult(int callbackType, ScanResult result) {
                        ScanRecord record = result.getScanRecord();
                        byte[] token = record == null ? null : record.getServiceData(serviceData);
                        if (token == null || !MessageDigest.isEqual(expected, token)) return;
                        control.post(() -> {
                            if (active == Session.this && cancellationWatch == this) badgeEnded();
                        });
                    }

                    @Override public void onScanFailed(int error) {
                        control.post(() -> {
                            if (cancellationWatch != this) return;
                            Log.w(TAG, "Could not listen for badge cancellation: " + error);
                            stopWatchingCancellation();
                        });
                    }
                };
                scanner.startScan(List.of(filter), settings, cancellationWatch);
            } catch (GeneralSecurityException | RuntimeException error) {
                Log.w(TAG, "Could not listen for badge cancellation", error);
                stopWatchingCancellation();
            }
        }

        void stopWatchingCancellation() {
            ScanCallback previous = cancellationWatch;
            cancellationWatch = null;
            BluetoothLeScanner scanner = cancellationScanner;
            cancellationScanner = null;
            if (scanner == null || previous == null) return;
            try {
                scanner.stopScan(previous);
            } catch (RuntimeException error) {
                Log.w(TAG, "Could not stop listening for badge cancellation", error);
            }
        }

        void badgeEnded() {
            endedByBadge = true;
            stop(this, "胸牌已主动结束投屏。");
        }

        boolean isGatt(BluetoothGatt candidate) {
            return active == this && gatt == candidate;
        }

        void closeGatt() {
            control.removeCallbacks(gattTimeout);
            BluetoothGatt previous = gatt;
            gatt = null;
            if (previous != null) previous.close();
        }

        boolean send(int operation, int first, int second, byte[] data) {
            if (endpoint == null) return false;
            Message message = Message.obtain(null, operation, first, second);
            message.replyTo = events;
            if (data != null) message.getData().putByteArray(FrameworkTransport.DATA, data);
            try {
                endpoint.send(message);
                return true;
            } catch (RemoteException e) {
                return false;
            }
        }

        private boolean receive(Message message) {
            if (active != this || message.sendingUid != ModuleContract.FRAMEWORK_UID) return true;
            try {
                switch (message.what) {
                    case FrameworkTransport.READY -> {
                        if (endpoint != null || message.replyTo == null) break;
                        endpoint = message.replyTo;
                        if (!send(FrameworkTransport.OPEN, 0, 0, key)) stop(this, "系统框架投屏服务启动失败。");
                    }
                    case FrameworkTransport.LISTENING -> {
                        if (port != 0) break;
                        control.removeCallbacks(transportTimeout);
                        port = message.arg1;
                        status("正在启动手机本地热点。");
                        startHotspot(this);
                    }
                    case FrameworkTransport.CONNECTED -> connected();
                    case FrameworkTransport.LOST -> lost();
                    case FrameworkTransport.CAMERA -> openCamera();
                    case FrameworkTransport.SHUTTER -> {
                        if (!send(FrameworkTransport.SHUTTER_RESULT, message.arg1, shutter() ? 1 : 0, null)) {
                            stop(this, "无法向胸牌返回快门结果。");
                        }
                    }
                    case FrameworkTransport.FRAME_ACKNOWLEDGED -> {
                        if (!showingFrames) {
                            showingFrames = true;
                            Log.i(TAG, "Badge acknowledged the first frame");
                            sendApp(CastBridge.CONNECTED, 0, null);
                            status("正在向已绑定的胸牌投屏。");
                        }
                        requestFrame();
                    }
                    case FrameworkTransport.ENDED -> badgeEnded();
                    case FrameworkTransport.PERMISSION_MISSING -> stop(this, "请打开 AI Passport 镜像并授予局域网权限。");
                    case FrameworkTransport.FAILED -> stop(this, "模块无法监听投屏端口。");
                }
            } catch (RuntimeException | Error error) {
                Log.w(TAG, "Transport event failed", error);
                stop(this, "系统投屏操作失败，请查看 PassportModule 日志。");
            }
            return true;
        }

        private void connected() {
            if (active != this) return;
            reconnecting = false;
            showingFrames = false;
            stopWatchingCancellation();
            supplied = true;
            closeGatt();
            status("胸牌已连接，正在等待首帧。");
            requestFrame();
        }

        private void lost() {
            if (active != this) return;
            waitForReconnect();
            if (hotspot != null) status("连接暂时中断，正在等待胸牌自动重连。");
        }

        private void waitForReconnect() {
            frameRequested = false;
            capture.removeCallbacks(captureFrame);
            control.removeCallbacks(frameStale);
            if (reconnecting) return;
            reconnecting = true;
            showingFrames = false;
            watchCancellation();
            sendApp(CastBridge.RECONNECTING, 0, null);
        }

        private void requestFrame() {
            frameRequested = true;
            control.removeCallbacks(frameStale);
            control.postDelayed(frameStale, FRAME_FRESH_MS);
            capture.postDelayed(captureFrame, FRAME_MS);
        }

        private void markFrameStale() {
            if (active != this || reconnecting || !showingFrames) return;
            showingFrames = false;
            status("正在等待胸牌确认画面。");
        }

        private void openCamera() {
            if (active == this && ownerUnlocked() && !screen.openCamera()) status("未找到可打开的原厂相机。");
        }

        private boolean shutter() {
            return active == this && ownerUnlocked() && screen.cameraShutter();
        }

        private void frame() {
            if (active != this) return;
            try {
                if (!ModuleContract.unlocked(context)) {
                    control.post(() -> stop(this, "手机已锁屏，投屏已停止。"));
                    return;
                }
                if (frameRequested) {
                    byte[] jpeg = screen.currentFrame();
                    if (jpeg != null) {
                        emptyFrames = 0;
                        control.post(() -> {
                            if (active != this || !frameRequested || !ModuleContract.unlocked(context)) return;
                            frameRequested = false;
                            if (!send(FrameworkTransport.FRAME, 0, 0, jpeg)) {
                                stop(this, "模块网络服务已断开。");
                            }
                        });
                    } else if (++emptyFrames >= 6) {
                        control.post(() -> stop(this, "系统连续未返回画面，投屏已停止。"));
                    } else {
                        capture.postDelayed(captureFrame, FRAME_MS);
                    }
                }
            } catch (RuntimeException | Error error) {
                Log.w(TAG, "Capture failed", error);
                control.post(() -> stop(this, "当前系统没有可用的安全画面捕获入口。"));
            }
        }
    }
}
