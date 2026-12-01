package io.aipassport.selfie;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionManager;
import android.graphics.drawable.GradientDrawable;
import android.location.LocationManager;
import android.net.wifi.WifiManager;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.ComponentActivity;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.core.content.IntentCompat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;

@SuppressLint("MissingPermission")
public final class MainActivity extends ComponentActivity implements PassportLink.Listener {
    private static final String NFC_LOG_TAG = "PassportNfc";
    private static final int BACKGROUND = 0xff191720;
    private static final int PANEL = 0xff292536;
    private static final int TEXT = 0xfff3edf5;
    private static final int MUTED = 0xffcec3d2;
    private static final int ACCENT = 0xffffb593;
    private static final long BACKGROUND_GRACE_MS = 60_000;

    private record Candidate(BluetoothDevice device, String name) {}

    private final Handler main = new Handler(Looper.getMainLooper());
    private final LinkedHashMap<String, Candidate> candidates = new LinkedHashMap<>();
    private SharedPreferences bonds;
    private PassportLink link;
    private SelfieCamera camera;
    private NfcAdapter nfc;
    private PendingIntent nfcIntent;
    private Tag deferredNfcTag;
    private String pendingTag;
    private boolean resumed;
    private boolean visible;
    private boolean armed;
    private boolean foregroundDispatchEnabled;
    private boolean readerEnabled;
    private boolean manualAfterPermission;
    private boolean cameraStarted;
    private boolean waitingForShutterSettings;
    private StockCameraTarget pendingProjection;
    private int sessionGeneration;
    private TextView status;
    private TextView detail;
    private TextView lens;
    private TextView marker;
    private Button action;
    private Button select;
    private Button forget;
    private Button stockCamera;

    private final Runnable backgroundTimeout = () -> {
        if (!visible) {
            resetConnection();
            onStatus("后台暂停超时", "返回自拍屏后，可以重新连接胸牌。");
        }
    };
    private final Runnable restoreLiveStatus = () -> {
        if (link.isReady()) showLive();
    };
    private final BroadcastReceiver bondReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (!BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(intent.getAction())) return;
            BluetoothDevice device = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class)
                    : intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (device != null) link.onBondChanged(device,
                    intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE),
                    intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.BOND_NONE));
        }
    };

    private final BroadcastReceiver stockShareReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            onStatus("系统相机取景已结束", intent.getStringExtra(StockCameraShareService.DETAIL));
            ensureCamera();
        }
    };

    private final androidx.activity.result.ActivityResultLauncher<Intent> shutterSettings =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                waitingForShutterSettings = false;
                ensureCamera();
                if (link.isReady()) {
                    onStatus("系统相机快门", StockCameraShutterService.isAvailable()
                            ? "快门服务已开启，可再次点击「系统相机」。"
                            : "启用「自拍屏 · 系统相机快门」后，可再次点击「系统相机」。");
                }
            });

    private final androidx.activity.result.ActivityResultLauncher<Intent> projectionConsent =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result ->
                    onProjectionResult(result.getResultCode(), result.getData()));

    private final androidx.activity.result.ActivityResultLauncher<String[]> permissions =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), result -> {
                if (missingPermissions().isEmpty()) {
                    preparePairing(manualAfterPermission);
                } else {
                    onStatus("需要权限", "请在应用设置中允许相机和附近设备权限。Android 12 还需精确位置权限以连接 Wi-Fi。");
                }
            });

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        bonds = getSharedPreferences("nfc_bindings", MODE_PRIVATE);
        nfc = NfcAdapter.getDefaultAdapter(this);
        if (nfc != null) {
            Intent delivery = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            nfcIntent = PendingIntent.getActivity(this, 0, delivery, PendingIntent.FLAG_MUTABLE);
        }
        link = new PassportLink(this, this);
        PreviewView preview = buildContent();
        camera = new SelfieCamera(this, this, preview, link);
        IntentFilter filter = new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(bondReceiver, filter, Context.RECEIVER_EXPORTED);
        else registerReceiver(bondReceiver, filter);
        ContextCompat.registerReceiver(this, stockShareReceiver, new IntentFilter(StockCameraShareService.ACTION_ENDED),
                ContextCompat.RECEIVER_NOT_EXPORTED);
        onStatus("等待连接", "按一下胸牌确定键，然后选择碰一碰连接或搜索胸牌。");
    }

    private PreviewView buildContent() {
        LinearLayout screen = new LinearLayout(this);
        screen.setOrientation(LinearLayout.VERTICAL);
        screen.setBackgroundColor(BACKGROUND);
        screen.setOnApplyWindowInsetsListener((view, windowInsets) -> {
            var insets = windowInsets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(insets.left + dp(16), insets.top + dp(8), insets.right + dp(16), insets.bottom + dp(10));
            return windowInsets;
        });

        LinearLayout titleBar = new LinearLayout(this);
        titleBar.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = label("自拍屏", 29, TEXT);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titleBar.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        lens = label("后置相机", 13, ACCENT);
        lens.setPadding(dp(12), dp(10), dp(12), dp(10));
        lens.setBackground(rounded(PANEL, 10));
        lens.setEnabled(false);
        lens.setOnClickListener(view -> {
            if (camera.switchLens()) updateLens();
            else android.widget.Toast.makeText(this, "当前无法切换相机", android.widget.Toast.LENGTH_SHORT).show();
        });
        titleBar.addView(lens);
        screen.addView(titleBar);

        PreviewView preview = new PreviewView(this);
        preview.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        preview.setScaleType(PreviewView.ScaleType.FILL_CENTER);
        preview.setBackgroundColor(Color.BLACK);
        FrameLayout finder = new FrameLayout(this) {
            @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
                super.onSizeChanged(width, height, oldWidth, oldHeight);
                int imageWidth = Math.min(width, height * 3 / 4);
                FrameLayout.LayoutParams size = (FrameLayout.LayoutParams) preview.getLayoutParams();
                if (size.width != imageWidth || size.height != imageWidth * 4 / 3) {
                    post(() -> preview.setLayoutParams(new FrameLayout.LayoutParams(
                            imageWidth, imageWidth * 4 / 3, Gravity.CENTER)));
                }
            }
        };
        finder.setBackground(rounded(0xff211e2a, 16));
        finder.setClipToOutline(true);
        finder.addView(preview, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        finder.addView(new View(this) {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas canvas) {
                int width = Math.min(getWidth(), getHeight() * 3 / 4);
                int height = width * 4 / 3;
                int left = (getWidth() - width) / 2 + dp(11);
                int top = (getHeight() - height) / 2 + dp(11);
                int right = getWidth() - left;
                int bottom = getHeight() - top;
                int arm = dp(17);
                paint.setColor(ACCENT);
                paint.setStrokeWidth(dp(2));
                for (int corner = 0; corner < 4; corner++) {
                    int x = (corner & 1) == 0 ? left : right;
                    int y = corner < 2 ? top : bottom;
                    canvas.drawLine(x, y, x + (x == left ? arm : -arm), y, paint);
                    canvas.drawLine(x, y, x, y + (y == top ? arm : -arm), paint);
                }
            }
        }, new FrameLayout.LayoutParams(-1, -1));
        marker = label("等待相机", 14, MUTED);
        marker.setGravity(Gravity.CENTER);
        finder.addView(marker, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout.LayoutParams finderSize = new LinearLayout.LayoutParams(-1, 0, 1);
        finderSize.topMargin = dp(12);
        finderSize.bottomMargin = dp(12);
        screen.addView(finder, finderSize);

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(dp(12), dp(9), dp(12), dp(8));
        controls.setBackground(rounded(PANEL, 16));
        status = label("", 17, ACCENT);
        detail = label("", 13, MUTED);
        detail.setPadding(0, dp(4), 0, dp(5));
        controls.addView(status);
        controls.addView(detail);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setGravity(Gravity.CENTER_VERTICAL);
        action = button("碰一碰连接", true);
        action.setOnClickListener(view -> primaryAction());
        buttons.addView(action, new LinearLayout.LayoutParams(0, -2, 1));
        select = button("搜索胸牌", false);
        select.setOnClickListener(view -> {
            if (candidates.isEmpty()) preparePairing(true);
            else chooseDevice();
        });
        buttons.addView(select);
        forget = button("清除绑定", false);
        forget.setOnClickListener(view -> {
            bonds.edit().clear().apply();
            resetConnection();
            onStatus("已清除触碰绑定", "重新碰一碰，可选择要连接的胸牌。");
        });
        buttons.addView(forget);
        stockCamera = button("系统相机", false);
        stockCamera.setOnClickListener(view -> requestStockCamera());
        buttons.addView(stockCamera);
        controls.addView(buttons);
        screen.addView(controls);
        setContentView(screen);
        return preview;
    }

    private TextView label(String text, int size, int color) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextSize(size);
        label.setTextColor(color);
        return label;
    }

    private Button button(String text, boolean primary) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setMinHeight(dp(44));
        button.setMinimumHeight(dp(44));
        button.setMinWidth(0);
        button.setTextColor(primary ? BACKGROUND : TEXT);
        button.setBackground(rounded(primary ? ACCENT : PANEL, 9));
        return button;
    }

    private GradientDrawable rounded(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private ArrayList<String> missingPermissions() {
        ArrayList<String> wanted = new ArrayList<>();
        wanted.add(Manifest.permission.CAMERA);
        wanted.add(Manifest.permission.BLUETOOTH_SCAN);
        wanted.add(Manifest.permission.BLUETOOTH_CONNECT);
        if (Build.VERSION.SDK_INT >= 33) {
            wanted.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        } else {
            wanted.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        wanted.removeIf(permission -> checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED);
        if (Build.VERSION.SDK_INT < 33 && wanted.contains(Manifest.permission.ACCESS_FINE_LOCATION)) {
            wanted.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        return wanted;
    }

    private void primaryAction() {
        if (StockCameraShareService.isSharing()) {
            StockCameraShareService.stop(this);
            return;
        }
        if (link.isBusy()) {
            resetConnection();
        }
        preparePairing(false);
    }

    private void preparePairing(boolean manual) {
        var wanted = missingPermissions();
        if (!wanted.isEmpty()) {
            manualAfterPermission = manual;
            permissions.launch(wanted.toArray(new String[0]));
            return;
        }
        ensureCamera();
        if (!getSystemService(WifiManager.class).isWifiEnabled()) {
            onStatus("请开启 Wi-Fi", "打开手机 Wi-Fi 后，就可以连上胸牌的取景网络。");
            return;
        }
        if (Build.VERSION.SDK_INT < 33 && !getSystemService(LocationManager.class).isLocationEnabled()) {
            onStatus("请开启位置服务", "Android 12 需要开启位置服务才能申请连接胸牌的 Wi-Fi。");
            return;
        }
        if (manual) searchForPassport(false, null);
        else armReader();
    }

    private void armReader() {
        if (nfc == null || !nfc.isEnabled()) {
            armed = false;
            onStatus("请开启 NFC", "可打开手机 NFC 后再碰一碰，也可以直接点击「搜索胸牌」。");
            return;
        }
        armed = true;
        onStatus("等待碰一碰", "按一下胸牌确定键，再让手机背面的 NFC 区域贴近胸牌。也可以直接搜索胸牌。");
        enableNfcInputs();
    }

    private void enableNfcInputs() {
        if (!resumed || !armed || nfc == null || !nfc.isEnabled()) return;
        if (!foregroundDispatchEnabled) {
            try {
                nfc.enableForegroundDispatch(this, nfcIntent, null, null);
                foregroundDispatchEnabled = true;
            } catch (IllegalStateException | UnsupportedOperationException | SecurityException e) {
                Log.w(NFC_LOG_TAG, "Cannot enable foreground NFC delivery", e);
            }
        }
        if (!readerEnabled) {
            try {
                int flags = NfcAdapter.FLAG_READER_NFC_A | NfcAdapter.FLAG_READER_NFC_B
                        | NfcAdapter.FLAG_READER_NFC_F | NfcAdapter.FLAG_READER_NFC_V
                        | NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK;
                nfc.enableReaderMode(this, tag -> onTag(tag, "reader"), flags, null);
                readerEnabled = true;
            } catch (IllegalStateException | UnsupportedOperationException | SecurityException e) {
                Log.w(NFC_LOG_TAG, "Cannot enable NFC reader mode", e);
            }
        }
        if (!readerEnabled && !foregroundDispatchEnabled && !link.isBusy()) {
            onStatus("NFC 读取不可用", "点击「搜索胸牌」继续连接。");
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (!armed) return;
        Tag tag = IntentCompat.getParcelableExtra(intent, NfcAdapter.EXTRA_TAG, Tag.class);
        if (tag == null) return;
        if (resumed) onTag(tag, "foreground dispatch");
        else deferredNfcTag = tag;
    }

    private void onTag(Tag tag, String source) {
        main.post(() -> {
            if (!resumed || !armed || link.isBusy() || StockCameraShareService.isSharing()) return;
            byte[] uid = tag.getId();
            int length = uid == null ? 0 : uid.length;
            Log.d(NFC_LOG_TAG, "NFC tag delivered via " + source + ", UID length " + length);
            StringBuilder key = new StringBuilder(length * 2);
            if (uid != null) {
                for (byte value : uid) key.append(String.format(Locale.ROOT, "%02x", value & 0xff));
            }
            searchForPassport(true, length == 0 ? null : key.toString());
        });
    }

    private void searchForPassport(boolean fromNfc, String uid) {
        candidates.clear();
        pendingTag = uid;
        String address = uid == null ? null : bonds.getString(uid, null);
        onStatus(fromNfc ? "已读到 NFC，正在搜索" : "正在搜索胸牌", address == null
                ? "选择与胸牌屏幕编号相同的设备。"
                : "正在查找这张 NFC 标签已绑定的胸牌。");
        link.scan(address);
        refreshButtons();
    }

    private void chooseDevice() {
        if (candidates.isEmpty()) return;
        var choices = new ArrayList<>(candidates.values());
        String[] names = choices.stream().map(Candidate::name).toArray(String[]::new);
        new AlertDialog.Builder(this).setTitle("选择胸牌").setItems(names, (dialog, index) -> {
            BluetoothDevice device = choices.get(index).device();
            if (candidates.containsKey(device.getAddress())) link.connect(device);
            candidates.clear();
            refreshButtons();
        }).setNegativeButton("取消", null).show();
    }

    private void ensureCamera() {
        if (!visible || cameraStarted || waitingForShutterSettings || pendingProjection != null
                || StockCameraShareService.isSharing()
                || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        cameraStarted = true;
        camera.start(() -> {
            marker.setVisibility(View.GONE);
            lens.setEnabled(true);
            updateLens();
        }, () -> {
            cameraStarted = false;
            marker.setText("相机打开失败，点下方按钮重试");
            marker.setVisibility(View.VISIBLE);
        });
    }

    private void updateLens() {
        lens.setText(camera.isFront() ? "前置相机  ⇄" : "后置相机  ⇄");
        lens.setContentDescription(camera.isFront() ? "切换到后置相机" : "切换到前置相机");
    }

    private void refreshButtons() {
        boolean sharing = StockCameraShareService.isSharing();
        action.setText(sharing ? "停止共享" : link.isReady() ? "断开取景" : link.isBusy() ? "取消连接" : "碰一碰连接");
        select.setText(candidates.isEmpty() ? "搜索胸牌" : "选择胸牌");
        select.setVisibility(sharing || (link.isBusy() && candidates.isEmpty()) ? View.GONE : View.VISIBLE);
        forget.setVisibility(!sharing && !link.isBusy() && !bonds.getAll().isEmpty() ? View.VISIBLE : View.GONE);
        stockCamera.setVisibility(!sharing && link.isReady() ? View.VISIBLE : View.GONE);
    }

    @Override public void onCandidate(BluetoothDevice device, String name) {
        if (candidates.putIfAbsent(device.getAddress(), new Candidate(device, name)) == null) {
            onStatus("已找到胸牌", "点击「选择胸牌」，核对设备屏幕上的编号。");
        }
    }

    @Override public void onScanFinished() {
        if (candidates.isEmpty()) {
            onStatus("未找到胸牌", "确认胸牌显示 TAP TO PAIR，再点击「搜索胸牌」。");
        } else {
            onStatus("已找到胸牌", "点击「选择胸牌」，核对设备屏幕上的编号。");
        }
    }

    @Override public void onStatus(String title, String message) {
        status.setText(title);
        detail.setText(message);
        refreshButtons();
    }

    @Override public void onConnected(String address) {
        sessionGeneration++;
        if (pendingTag != null) bonds.edit().putString(pendingTag, address).apply();
        candidates.clear();
        showLive();
    }

    private void showLive() {
        onStatus("取景已连接", "短按胸牌下键拍照，也可切到系统相机使用原厂拍照功能。");
    }

    private void requestStockCamera() {
        if (!link.isReady()) return;
        if (Build.VERSION.SDK_INT < 34) {
            onStatus("系统相机需要 Android 14 或更新版本", "当前仍可用自拍屏内置相机取景和拍照。");
            return;
        }
        int capabilities = link.capabilities();
        if (capabilities < 0) {
            onStatus("正在读取胸牌能力", "稍候再点击「系统相机」。");
            return;
        }
        if ((capabilities & Wire.CAP_STOCK_SHUTTER) == 0) {
            onStatus("请更新胸牌固件", "升级到支持系统相机的自拍屏固件后，再连接胸牌。");
            return;
        }
        StockCameraTarget target = StockCameraTarget.find(this);
        if (target == null) {
            onStatus("没有找到系统相机", "请检查手机自带相机是否已启用。");
            return;
        }
        if (!StockCameraShutterService.isAvailable()) {
            new AlertDialog.Builder(this).setTitle("允许胸牌按键控制快门")
                    .setMessage("在无障碍设置中开启「自拍屏 · 系统相机快门」。它只会在你共享系统相机、并按下胸牌快门键时控制拍照。")
                    .setPositiveButton("打开无障碍设置", (dialog, which) -> {
                        waitingForShutterSettings = true;
                        try {
                            shutterSettings.launch(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                        } catch (RuntimeException e) {
                            waitingForShutterSettings = false;
                            onStatus("无法打开无障碍设置", "请从手机设置中启用「自拍屏 · 系统相机快门」。");
                        }
                    }).setNegativeButton("取消", null).show();
            return;
        }
        new AlertDialog.Builder(this).setTitle("共享系统相机")
                .setMessage("在下一页选择「单个应用」，再选择「" + target.label()
                        + "」。相机会保留原厂取景和拍照功能，退出相机后共享将停止。")
                .setPositiveButton("选择要共享的相机", (dialog, which) -> beginProjectionConsent(target))
                .setNegativeButton("取消", null).show();
    }

    private void beginProjectionConsent(StockCameraTarget target) {
        if (!link.isReady()) return;
        pendingProjection = target;
        camera.stop();
        cameraStarted = false;
        lens.setEnabled(false);
        onStatus("等待共享授权", "在系统共享面板中选择原厂相机。");
        try {
            MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
            projectionConsent.launch(manager.createScreenCaptureIntent());
        } catch (RuntimeException e) {
            pendingProjection = null;
            ensureCamera();
            onStatus("无法打开共享授权", "请重新点击「系统相机」。");
        }
    }

    private void onProjectionResult(int resultCode, Intent consent) {
        StockCameraTarget target = pendingProjection;
        pendingProjection = null;
        if (target == null) return;
        if (resultCode != RESULT_OK || consent == null) {
            ensureCamera();
            if (link.isReady()) onStatus("共享已取消", "可继续使用自拍屏内置相机。");
            return;
        }
        PreviewNetwork connection = link.takeReadyNetwork();
        if (connection == null) {
            ensureCamera();
            onStatus("胸牌已断开", "请先重新连接胸牌，再共享系统相机。");
            return;
        }
        sessionGeneration++;
        if (!StockCameraShareService.start(this, connection, target, consent)) {
            ensureCamera();
            onStatus("共享启动失败", "请重新连接胸牌，再试一次。");
            return;
        }
        marker.setText("系统相机正在共享");
        marker.setVisibility(View.VISIBLE);
        onStatus("系统相机取景", "在原厂相机里使用拍照模式，短按胸牌下键触发快门。");
        if (!StockCameraShutterService.isCameraActive(target.packageName())) {
            try {
                startActivity(target.openIntent());
            } catch (RuntimeException e) {
                Log.w("StockCamera", "Cannot open the system camera", e);
                // The system's single-app selector can also open the camera itself.
            }
        }
    }

    @Override public void onDisconnected(String reason) {
        sessionGeneration++;
        candidates.clear();
        onStatus("取景未连接", reason);
    }

    @Override public void onShutter(int token) {
        if (!visible) {
            link.replyToShutter(token, false);
            return;
        }
        int session = sessionGeneration;
        main.removeCallbacks(restoreLiveStatus);
        onStatus("正在拍照", "保持手机稳定，照片保存后胸牌会显示结果。");
        camera.takePhoto(saved -> {
            if (session != sessionGeneration || !link.isReady()) return;
            link.replyToShutter(token, saved);
            onStatus(saved ? "照片已保存" : "拍照失败", saved
                    ? "在手机相册的 AI Passport 文件夹查看照片。"
                    : "检查相机权限和手机存储空间后，再按一次快门。");
            main.postDelayed(restoreLiveStatus, 2400);
        });
    }

    private void resetConnection() {
        link.close();
        sessionGeneration++;
        pendingTag = null;
        candidates.clear();
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        main.removeCallbacks(backgroundTimeout);
        ensureCamera();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        link.setUiResumed(true);
        if (StockCameraShareService.isSharing()) {
            marker.setText("系统相机正在共享");
            marker.setVisibility(View.VISIBLE);
            onStatus("系统相机取景", "返回原厂相机可继续取景。");
        } else if (armed) {
            enableNfcInputs();
        } else if (!link.isBusy() && nfc != null && nfc.isEnabled() && missingPermissions().isEmpty()) {
            preparePairing(false);
        }
        if (link.isReady() && !waitingForShutterSettings && pendingProjection == null) showLive();
        Tag tag = deferredNfcTag;
        deferredNfcTag = null;
        if (tag != null) onTag(tag, "foreground dispatch");
    }

    @Override protected void onPause() {
        resumed = false;
        link.setUiResumed(false);
        if (foregroundDispatchEnabled) {
            nfc.disableForegroundDispatch(this);
            foregroundDispatchEnabled = false;
        }
        if (readerEnabled) {
            nfc.disableReaderMode(this);
            readerEnabled = false;
        }
        super.onPause();
    }

    @Override protected void onStop() {
        visible = false;
        camera.stop();
        cameraStarted = false;
        lens.setEnabled(false);
        if (link.isBusy()) {
            boolean settingUpStockCamera = waitingForShutterSettings || pendingProjection != null;
            main.postDelayed(backgroundTimeout, settingUpStockCamera ? 120_000 : BACKGROUND_GRACE_MS);
            if (link.isReady() && !settingUpStockCamera) {
                onStatus("取景已暂停", "短暂切换应用后，返回自拍屏即可继续取景。");
            }
        }
        super.onStop();
    }

    @Override protected void onDestroy() {
        unregisterReceiver(bondReceiver);
        unregisterReceiver(stockShareReceiver);
        main.removeCallbacksAndMessages(null);
        resetConnection();
        camera.destroy();
        super.onDestroy();
    }
}
