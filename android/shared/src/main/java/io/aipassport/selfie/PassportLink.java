package io.aipassport.selfie;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

@SuppressLint("MissingPermission")
final class PassportLink {
    interface Listener {
        void onCandidate(BluetoothDevice device, String name);
        void onScanFinished();
        void onStatus(String title, String detail);
        void onConnected(String address);
        void onDisconnected(String reason);
        void onShutter(int token);
        default boolean onBondVerified(String address, boolean phoneHotspotSupported) { return true; }
    }

    private final Context context;
    private final Listener listener;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private BluetoothLeScanner scanner;
    private ScanCallback scan;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic configuration;
    private boolean phoneHotspotSupported;
    private boolean waitingForBond;
    private boolean uiResumed;
    private Runnable pendingWifiRequest;
    private volatile PreviewNetwork network;
    private final Runnable setupTimeout = () -> fail("蓝牙配对超时，请重新碰一碰设备。");

    PassportLink(Context context, Listener listener) {
        this.context = context;
        this.listener = listener;
    }

    boolean isBusy() {
        return scan != null || gatt != null || network != null;
    }

    boolean isReady() {
        PreviewNetwork current = network;
        return current != null && current.isReady();
    }

    boolean wantsFrame() {
        PreviewNetwork current = network;
        return current != null && current.wantsFrame();
    }

    int capabilities() {
        return network == null ? -1 : network.capabilities();
    }

    PreviewNetwork takeReadyNetwork() {
        if (!isReady()) return null;
        PreviewNetwork ready = network;
        network = null;
        return ready;
    }

    void offerFrame(byte[] frame) {
        if (network != null) network.offerFrame(frame);
    }

    void replyToShutter(int token, boolean saved) {
        if (network != null) network.replyToShutter(token, saved);
    }

    void setUiResumed(boolean resumed) {
        uiResumed = resumed;
        if (resumed && pendingWifiRequest != null) {
            Runnable request = pendingWifiRequest;
            pendingWifiRequest = null;
            request.run();
        }
    }

    void scan(String knownAddress) {
        close();
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        try {
            scanner = adapter == null ? null : adapter.getBluetoothLeScanner();
            if (scanner == null) {
                fail("请打开手机蓝牙，再碰一碰设备。");
                return;
            }
            scan = new ScanCallback() {
                @Override public void onScanResult(int callbackType, ScanResult result) {
                    handler.post(() -> {
                        if (scan != this || result.getScanRecord() == null) return;
                        BluetoothDevice device = result.getDevice();
                        String address = device.getAddress();
                        if (knownAddress != null) {
                            if (knownAddress.equals(address)) connect(device);
                            return;
                        }
                        String name = "Passport-" + address.substring(address.length() - 5).replace(":", "");
                        listener.onCandidate(device, name);
                    });
                }

                @Override public void onScanFailed(int errorCode) {
                    handler.post(() -> {
                        if (scan == this) fail("蓝牙搜索失败，请重新打开蓝牙后再试。");
                    });
                }
            };
            ScanFilter service = new ScanFilter.Builder()
                    .setServiceUuid(new ParcelUuid(Wire.SERVICE)).build();
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            scanner.startScan(List.of(service), settings, scan);
            ScanCallback activeScan = scan;
            handler.postDelayed(() -> {
                if (scan == activeScan) {
                    stopScan();
                    listener.onScanFinished();
                }
            }, 12_000);
        } catch (SecurityException | IllegalStateException e) {
            fail("请确认蓝牙已开启且已允许附近设备权限。");
        }
    }

    void connect(BluetoothDevice device) {
        if (gatt != null || network != null) return;
        stopScan();
        listener.onStatus("正在配对", "首次连接时，请在手机上输入胸牌屏幕的六位验证码。");
        try {
            gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE,
                    BluetoothDevice.PHY_LE_1M_MASK, handler);
            if (gatt == null) {
                fail("无法连接设备，请重新碰一碰。");
                return;
            }
            handler.postDelayed(setupTimeout, 55_000);
        } catch (SecurityException e) {
            fail("请允许附近设备权限后重试。");
        }
    }

    void onBondChanged(BluetoothDevice device, int state, int previous) {
        if (gatt == null || !waitingForBond || !gatt.getDevice().equals(device)) return;
        if (state == BluetoothDevice.BOND_BONDED) {
            bondReady();
        } else if (state == BluetoothDevice.BOND_NONE && previous == BluetoothDevice.BOND_BONDING) {
            fail("配对未完成，请重新碰一碰并输入胸牌上的验证码。");
        }
    }

    private void bondReady() {
        if (listener.onBondVerified(gatt.getDevice().getAddress(), phoneHotspotSupported)) {
            readConfiguration();
        } else {
            closeGatt();
        }
    }

    private void readConfiguration() {
        waitingForBond = false;
        if (!gatt.readCharacteristic(configuration)) {
            fail("胸牌未提供连接信息，请重新碰一碰。");
        }
    }

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt link, int status, int state) {
            if (gatt != link) return;
            if (status != BluetoothGatt.GATT_SUCCESS || state == BluetoothProfile.STATE_DISCONNECTED) {
                fail("蓝牙配对中断，按一下胸牌确定键后重新碰一碰。");
            } else if (state == BluetoothProfile.STATE_CONNECTED && !link.requestMtu(128)) {
                discover(link);
            }
        }

        @Override public void onMtuChanged(BluetoothGatt link, int mtu, int status) {
            if (gatt == link && configuration == null) discover(link);
        }

        @Override public void onServicesDiscovered(BluetoothGatt link, int status) {
            if (gatt != link) return;
            var service = link.getService(Wire.SERVICE);
            if (status != BluetoothGatt.GATT_SUCCESS || service == null
                    || (configuration = service.getCharacteristic(Wire.CONFIG)) == null) {
                fail("胸牌未提供自拍屏服务，请检查固件版本。");
                return;
            }
            phoneHotspotSupported = service.getCharacteristic(Wire.PHONE_CONFIG) != null;
            BluetoothDevice device = link.getDevice();
            if (device.getBondState() == BluetoothDevice.BOND_BONDED) {
                bondReady();
            } else {
                waitingForBond = true;
                if (device.getBondState() != BluetoothDevice.BOND_BONDING && !device.createBond()) {
                    fail("无法启动蓝牙配对，请重新碰一碰。");
                }
            }
        }

        @Override public void onCharacteristicRead(BluetoothGatt link,
                BluetoothGattCharacteristic characteristic, byte[] value, int status) {
            if (gatt != link || !Wire.CONFIG.equals(characteristic.getUuid())) return;
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail("无法读取加密连接信息。若胸牌刚刷过固件，请在手机蓝牙设置中取消旧配对。");
                return;
            }
            if (value.length != 48 || value[0] != Wire.VERSION) {
                fail("手机应用和胸牌的自拍屏版本不匹配。");
                return;
            }
            String ssid = new String(value, 17, 13, StandardCharsets.US_ASCII);
            String password = new String(value, 30, 18, StandardCharsets.US_ASCII);
            if (!ssid.matches("Passport-[0-9A-F]{4}") || !password.matches("[0-9a-f]{18}")) {
                fail("胸牌提供的连接信息无效。");
                return;
            }
            String address = link.getDevice().getAddress();
            byte[] key = Arrays.copyOfRange(value, 1, 17);
            closeGatt();
            listener.onStatus("正在连接取景 Wi-Fi", "出现系统提示时，请允许连接到 " + ssid + "。");
            PreviewNetwork session = new PreviewNetwork(context, key, new PreviewNetwork.Listener() {
                @Override public void onReady() {
                    listener.onConnected(address);
                }

                @Override public void onReconnecting() {
                    listener.onStatus("正在重连胸牌", "连接恢复后会自动继续取景。");
                }

                @Override public void onShutter(int token) {
                    listener.onShutter(token);
                }

                @Override public void onFailure(String detail) {
                    fail(detail);
                }
            });
            network = session;
            if (uiResumed) session.connect(ssid, password);
            else pendingWifiRequest = () -> session.connect(ssid, password);
        }
    };

    private void discover(BluetoothGatt link) {
        if (!link.discoverServices()) fail("无法获取胸牌的自拍屏服务。");
    }

    private void fail(String reason) {
        close();
        listener.onDisconnected(reason);
    }

    private void stopScan() {
        ScanCallback current = scan;
        scan = null;
        if (current != null) {
            try {
                scanner.stopScan(current);
            } catch (SecurityException | IllegalStateException ignored) {
                // The system can disable scanning while the session is open.
            }
        }
        scanner = null;
    }

    void close() {
        stopScan();
        closeGatt();
        pendingWifiRequest = null;
        PreviewNetwork previous = network;
        network = null;
        if (previous != null) previous.close();
    }

    private void closeGatt() {
        handler.removeCallbacks(setupTimeout);
        BluetoothGatt previous = gatt;
        gatt = null;
        waitingForBond = false;
        configuration = null;
        phoneHotspotSupported = false;
        if (previous != null) {
            try {
                previous.disconnect();
                previous.close();
            } catch (SecurityException ignored) {
                // The system can revoke Bluetooth permission while the session is open.
            }
        }
    }
}
