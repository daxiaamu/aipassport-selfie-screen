package io.aipassport.selfie;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

record ModuleConnection(String tag, String address, boolean blocked, boolean active, String status) {
    private static final int LIVE_TIMEOUT_MS = 9000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Set<Runnable> observers = new LinkedHashSet<>();
    private static final Runnable expire = () -> updateLive(null);
    private static volatile Live live;

    private record Live(String detail, long expiresAt) {}

    static void reportLive(String detail) {
        MAIN.post(() -> updateLive(detail));
    }

    private static void updateLive(String detail) {
        Live previous = live;
        long now = SystemClock.elapsedRealtime();
        live = detail == null ? null : new Live(detail, now + LIVE_TIMEOUT_MS);
        MAIN.removeCallbacks(expire);
        if (live != null) MAIN.postDelayed(expire, LIVE_TIMEOUT_MS);
        if (previous == null ? detail != null
                : !previous.detail().equals(detail) || previous.expiresAt() <= now) {
            List.copyOf(observers).forEach(Runnable::run);
        }
    }

    static void observe(Runnable callback) { observers.add(callback); }
    static void removeObserver(Runnable callback) { observers.remove(callback); }

    static ModuleConnection read(SharedPreferences prefs) {
        String tag = prefs.getString(ModuleContract.TAG, null);
        String address = prefs.getString(ModuleContract.ADDRESS, null);
        Live current = live;
        boolean phasePresent = prefs.contains(ModuleContract.PHASE);
        boolean blocked = prefs.getBoolean(ModuleContract.BLOCKED, false);
        boolean active = phasePresent && !blocked && current != null
                && current.expiresAt() > SystemClock.elapsedRealtime();
        String fallback = address == null ? "尚未绑定胸牌" : "等待连接胸牌";
        boolean expired = phasePresent && !blocked && !active;
        String detail = active ? current.detail() : expired ? "胸牌未连接，上次投屏已中断。"
                : prefs.getString(ModuleContract.STATUS, fallback);
        return new ModuleConnection(tag, address, blocked || expired, active, detail);
    }

    static boolean changed(String key) {
        return key == null || switch (key) {
            case ModuleContract.TAG, ModuleContract.ADDRESS, ModuleContract.STATUS,
                    ModuleContract.PHASE, ModuleContract.BLOCKED -> true;
            default -> false;
        };
    }

    boolean canConnect() {
        return ModuleContract.validTag(tag) && address != null && !blocked && !active;
    }

    void connect(Context context) {
        if (canConnect() && ModuleContract.unlocked(context)) {
            ModuleProvider.sendToSystem(context, ModuleContract.TAP, tag);
        }
    }

    void stop(Context context) {
        if (active) ModuleProvider.sendToSystem(context, ModuleContract.STOP, null);
    }
}
