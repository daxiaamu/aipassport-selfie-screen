package io.aipassport.selfie;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

public final class UsbFlashActivity extends Activity {
    private static final String PERMISSION = ModuleContract.PACKAGE + ".USB_FLASH_PERMISSION";
    private static final AtomicBoolean FLASHING = new AtomicBoolean();
    private UsbManager usb;
    private UsbDevice pending;
    private boolean pendingFull;
    private TextView status;
    private AlertDialog progress;
    private final BroadcastReceiver permission = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class);
            if (pending == null || !pending.equals(device)) return;
            boolean full = pendingFull;
            pending = null;
            if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && usb.hasPermission(device)) {
                flash(device, full);
            } else {
                status.setText("请允许 App 访问胸牌的 USB 接口。");
            }
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        usb = getSystemService(UsbManager.class);
        registerReceiver(permission, new IntentFilter(PERMISSION), RECEIVER_NOT_EXPORTED);
        var root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff191720);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            root.setPadding(bars.left + dp(24), bars.top + dp(26), bars.right + dp(24), bars.bottom + dp(24));
            return insets;
        });
        root.addView(text("USB 刷入胸牌固件", 25));
        root.addView(text("内置固件 " + BuildConfig.VERSION_NAME + "。用支持数据传输的 USB 线把胸牌连接到手机。", 15));
        status = text("已运行自拍屏固件的胸牌请选择「更新固件」，以保留绑定。", 15);
        status.setPadding(0, dp(18), 0, dp(12));
        root.addView(status);
        root.addView(button("更新固件（保留绑定）", () -> select(false)));
        root.addView(button("完整安装", () -> new AlertDialog.Builder(this).setTitle("完整安装自拍屏")
                .setMessage("将覆盖胸牌固件并清除胸牌原有的蓝牙配对和设置。请确认 USB 线上接的是 8 MB 版 AI Passport。")
                .setNegativeButton("取消", null).setPositiveButton("确认刷入", (dialog, which) -> select(true)).show()));
        setContentView(root);
    }

    private void select(boolean full) {
        if (pending != null || FLASHING.get()) return;
        UsbDevice device = null;
        if (usb != null) {
            for (UsbDevice candidate : usb.getDeviceList().values()) {
                if (!PassportUsbSerial.matches(candidate)) continue;
                if (device != null) {
                    status.setText("请只连接一枚胸牌后重试。");
                    return;
                }
                device = candidate;
            }
        }
        if (device == null) {
            status.setText("未找到胸牌。请确认数据线和手机 OTG 已启用。");
        } else if (usb.hasPermission(device)) {
            flash(device, full);
        } else {
            pending = device;
            pendingFull = full;
            var callback = PendingIntent.getBroadcast(this, 0, new Intent(PERMISSION).setPackage(getPackageName()),
                    PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_ONE_SHOT);
            usb.requestPermission(device, callback);
        }
    }

    private void flash(UsbDevice device, boolean full) {
        if (!FLASHING.compareAndSet(false, true)) return;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        progress = new AlertDialog.Builder(this).setTitle("正在刷入胸牌")
                .setMessage("请在校验结束前保持数据线连接。").setCancelable(false).show();
        new Thread(() -> {
            String result;
            try {
                byte[] image = asset(full ? "passport-module-full.bin" : "passport-module-app.bin");
                byte[] partitions = asset("passport-partitions.bin");
                try (var serial = new PassportUsbSerial(usb, device)) {
                    boolean restarted = new Esp32C3Flasher(serial).flash(image, partitions, full,
                            step -> runOnUiThread(() -> updateProgress(step)));
                    result = restarted ? "固件已刷入并校验，胸牌正在重启。"
                            : "固件已刷入并校验。胸牌若未重启，请手动重开。";
                }
            } catch (IOException | RuntimeException failure) {
                result = "刷入未完成。 " + failure.getMessage();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                result = "刷机中断，请重新连接胸牌后重试。";
            } finally {
                FLASHING.set(false);
            }
            String detail = result;
            runOnUiThread(() -> finishFlash(detail));
        }, "PassportUsbFlash").start();
    }

    private byte[] asset(String filename) throws IOException {
        try (var input = getAssets().open("firmware/" + filename)) {
            return input.readAllBytes();
        }
    }

    private void updateProgress(String step) {
        if (!isDestroyed() && progress != null) progress.setMessage(step + "\n请保持数据线连接。");
    }

    private void finishFlash(String detail) {
        if (isDestroyed()) return;
        if (progress != null) {
            progress.dismiss();
            progress = null;
        }
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        status.setText(detail);
    }

    private TextView text(String label, int size) {
        var view = new TextView(this);
        view.setText(label);
        view.setTextColor(Color.WHITE);
        view.setTextSize(size);
        return view;
    }

    private Button button(String label, Runnable action) {
        var view = new Button(this);
        view.setText(label);
        view.setAllCaps(false);
        view.setOnClickListener(ignored -> action.run());
        return view;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override protected void onDestroy() {
        unregisterReceiver(permission);
        if (progress != null) progress.dismiss();
        super.onDestroy();
    }
}
