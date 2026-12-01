package io.aipassport.selfie;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Point;
import android.hardware.HardwareBuffer;
import android.hardware.display.DisplayManager;
import android.os.SystemClock;
import android.util.Pair;
import android.view.Display;
import android.view.KeyEvent;

import de.robv.android.xposed.XposedHelpers;

final class SystemScreen {
    private final Context context;
    private final Class<?> screenCapture;
    private final Class<?> captureBuilder;
    private final Class<?> capturePolicies;
    private final Object windowManager;

    SystemScreen(Context context) {
        this.context = context;
        if (context.checkSelfPermission("android.permission.READ_FRAME_BUFFER")
                != PackageManager.PERMISSION_GRANTED) {
            throw new SecurityException("System UI lacks READ_FRAME_BUFFER");
        }
        Class<?> builder = XposedHelpers.findClassIfExists("android.window.ScreenCaptureInternal$CaptureArgs$Builder", null);
        capturePolicies = builder == null ? null
                : XposedHelpers.findClass("android.window.ScreenCapture$ScreenCaptureParams", null);
        if (builder == null) {
            builder = XposedHelpers.findClass("android.window.ScreenCapture$CaptureArgs$Builder", null);
        }
        captureBuilder = builder;
        screenCapture = builder.getDeclaringClass().getDeclaringClass();
        Class<?> global = XposedHelpers.findClass("android.view.WindowManagerGlobal", null);
        windowManager = XposedHelpers.callStaticMethod(global, "getWindowManagerService");
    }

    @SuppressWarnings("deprecation")
    byte[] currentFrame() {
        if (!ModuleContract.unlocked(context)) return null;
        DisplayManager displays = context.getSystemService(DisplayManager.class);
        Display display = displays == null ? null : displays.getDisplay(Display.DEFAULT_DISPLAY);
        if (display == null) return null;
        Point size = new Point();
        display.getRealSize(size);
        if (size.x <= 0 || size.y <= 0) return null;
        float scale = Math.min(1f, 480f / Math.max(size.x, size.y));
        Object builder = XposedHelpers.newInstance(captureBuilder);
        XposedHelpers.callMethod(builder, "setFrameScale", scale);
        if (capturePolicies == null) {
            XposedHelpers.callMethod(builder, "setCaptureSecureLayers", false);
            XposedHelpers.callMethod(builder, "setAllowProtected", false);
        } else {
            XposedHelpers.callMethod(builder, "setSecureContentPolicy",
                    XposedHelpers.getStaticIntField(capturePolicies, "SECURE_CONTENT_POLICY_REDACT"));
            XposedHelpers.callMethod(builder, "setProtectedContentPolicy",
                    XposedHelpers.getStaticIntField(capturePolicies, "PROTECTED_CONTENT_POLICY_REDACT"));
        }
        Object arguments = XposedHelpers.callMethod(builder, "build");
        Object request = XposedHelpers.callStaticMethod(screenCapture, "createSyncCaptureListener");
        Pair<?, ?> split = request instanceof Pair<?, ?> pair ? pair : null;
        Object listener = split == null ? request : split.first;
        XposedHelpers.callMethod(windowManager, "captureDisplay", Display.DEFAULT_DISPLAY, arguments, listener);
        Object screenshot = split == null ? XposedHelpers.callMethod(request, "getBuffer")
                : XposedHelpers.callMethod(split.second, "get");
        if (screenshot == null) return null;
        HardwareBuffer buffer = (HardwareBuffer) XposedHelpers.callMethod(screenshot, "getHardwareBuffer");
        if (buffer == null) return null;
        try (buffer) {
            Bitmap hardware = (Bitmap) XposedHelpers.callMethod(screenshot, "asBitmap");
            if (hardware == null) return null;
            try {
                Bitmap pixels = hardware.copy(Bitmap.Config.ARGB_8888, false);
                if (pixels == null) return null;
                try {
                    return PreviewJpeg.encodeContent(pixels);
                } finally {
                    pixels.recycle();
                }
            } finally {
                hardware.recycle();
            }
        }
    }

    boolean openCamera() {
        StockCameraTarget camera = StockCameraTarget.find(context);
        if (camera == null || !ModuleContract.unlocked(context)) return false;
        context.startActivity(camera.openIntent());
        return true;
    }

    @SuppressWarnings("deprecation")
    private boolean cameraForeground(StockCameraTarget camera) {
        if (camera == null || !ModuleContract.unlocked(context)) return false;
        var tasks = context.getSystemService(ActivityManager.class).getRunningTasks(1);
        return !tasks.isEmpty() && tasks.get(0).topActivity != null
                && camera.packageName().equals(tasks.get(0).topActivity.getPackageName());
    }

    boolean cameraShutter() {
        if (!cameraForeground(StockCameraTarget.find(context))) return false;
        Class<?> inputGlobal = XposedHelpers.findClass("android.hardware.input.InputManagerGlobal", null);
        Object input = XposedHelpers.callStaticMethod(inputGlobal, "getInstance");
        long now = SystemClock.uptimeMillis();
        var down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN, 0);
        var up = new KeyEvent(now, now + 25, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN, 0);
        boolean sent = Boolean.TRUE.equals(XposedHelpers.callMethod(input, "injectInputEvent", down, 0));
        boolean released = Boolean.TRUE.equals(XposedHelpers.callMethod(input, "injectInputEvent", up, 0));
        return sent && released;
    }
}
