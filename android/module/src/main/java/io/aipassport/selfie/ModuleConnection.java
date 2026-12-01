package io.aipassport.selfie;

import android.content.Context;
import android.content.SharedPreferences;
import android.bluetooth.BluetoothAdapter;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

record ModuleConnection(String tag, String address, boolean active, String status) {
    private static final Set<Runnable> observers = new LinkedHashSet<>();
    private static State session;

    private record State(boolean active, String detail) {}

    static void publish(boolean active, String detail) {
        State next = new State(active, detail);
        if (next.equals(session)) return;
        session = next;
        List.copyOf(observers).forEach(Runnable::run);
    }

    static void observe(Runnable callback) { observers.add(callback); }
    static void removeObserver(Runnable callback) { observers.remove(callback); }

    static ModuleConnection read(SharedPreferences prefs) {
        String tag = prefs.getString(ModuleContract.TAG, null);
        String address = prefs.getString(ModuleContract.ADDRESS, null);
        String fallback = address == null ? "尚未绑定胸牌" : "等待连接胸牌";
        State current = session;
        return new ModuleConnection(tag, address, current != null && current.active(),
                current == null || current.detail() == null ? fallback : current.detail());
    }

    static boolean changed(String key) {
        return key == null || ModuleContract.TAG.equals(key) || ModuleContract.ADDRESS.equals(key)
                || ModuleContract.BADGE_FIRMWARE.equals(key);
    }

    boolean canConnect() { return address != null && BluetoothAdapter.checkBluetoothAddress(address) && !active; }

    void connect(Context context) {
        if (canConnect() && ModuleContract.unlocked(context)) ConnectionNotificationService.connect(context);
    }

    void stop(Context context) {
        if (active) ConnectionNotificationService.stopCasting(context);
    }
}
