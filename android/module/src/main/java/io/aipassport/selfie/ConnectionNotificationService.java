package io.aipassport.selfie;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

public final class ConnectionNotificationService extends Service {
    private static final String CHANNEL = "passport_connection";
    private static final int NOTIFICATION_ID = 2;
    private static final String CONNECT = ModuleContract.PACKAGE + ".CONNECT_FROM_NOTIFICATION";
    private static final String STOP = ModuleContract.PACKAGE + ".STOP_FROM_NOTIFICATION";
    private static final String EXIT = ModuleContract.PACKAGE + ".STOP_BACKGROUND_SERVICE";
    private static final String TAG = "PassportService";
    private static volatile ConnectionNotificationService current;

    private NotificationManager notifications;
    private SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Binder presence = new Binder();
    private AppCastSession casting;
    private long lastBadgeEnd = -1;
    private final Runnable connectionChanged = this::refresh;
    private final SharedPreferences.OnSharedPreferenceChangeListener changes = (preferences, key) -> {
        if (ModuleContract.TAG.equals(key) || ModuleContract.ADDRESS.equals(key)) armNfc();
        if (ModuleConnection.changed(key)) refresh();
    };
    private final BroadcastReceiver taps = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (current != ConnectionNotificationService.this || !ModuleContract.senderIs(context,
                    ModuleContract.NFC_PACKAGE, getSentFromUid(), true)) return;
            String tag = intent.getStringExtra(ModuleContract.TAG);
            if (!ModuleContract.validTag(tag) || !tag.equals(prefs.getString(ModuleContract.TAG, null))) return;
            armNfc();
            begin(tag, intent.getLongExtra(ModuleContract.REQUESTED_AT, 0));
        }
    };

    static boolean allowed(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null || !manager.areNotificationsEnabled()) return false;
        NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
        return channel == null || channel.getImportance() != NotificationManager.IMPORTANCE_NONE;
    }

    static void start(Context context) {
        ConnectionNotificationService service = current;
        if (service == null) dispatch(context, null);
        else service.refresh();
    }

    static void connect(Context context) { dispatch(context, CONNECT); }
    static void stopCasting(Context context) { if (current != null) dispatch(context, STOP); }

    private static void dispatch(Context context, String action) {
        try {
            context.startForegroundService(new Intent(context, ConnectionNotificationService.class).setAction(action));
        } catch (RuntimeException error) {
            Log.w(TAG, "Could not start the connection service", error);
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences(ModuleContract.PREFS, MODE_PRIVATE);
        notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL, "AI Passport 连接状态",
                NotificationManager.IMPORTANCE_LOW));
        registerReceiver(taps, new IntentFilter(ModuleContract.NFC_TAP), "android.permission.NFC",
                null, RECEIVER_EXPORTED);
        prefs.registerOnSharedPreferenceChangeListener(changes);
        ModuleConnection.observe(connectionChanged);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (current != this) {
            try {
                startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
                current = this;
                armNfc();
            } catch (RuntimeException error) {
                Log.w(TAG, "Could not start the foreground service", error);
                stopSelf(startId);
                return START_NOT_STICKY;
            }
        }
        String action = intent == null ? null : intent.getAction();
        if (STOP.equals(action)) {
            if (casting != null) casting.stop("已停止投屏。");
        } else if (CONNECT.equals(action)) {
            begin(prefs.getString(ModuleContract.TAG, null), SystemClock.elapsedRealtime());
        } else if (EXIT.equals(action)) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    private void armNfc() {
        String tag = current == this ? prefs.getString(ModuleContract.TAG, null) : null;
        Bundle extras = new Bundle();
        extras.putString(ModuleContract.TAG, tag);
        extras.putBinder(CastBridge.CLIENT, presence);
        ModuleContract.broadcast(this, new Intent(ModuleContract.NFC_ARM)
                .setPackage(ModuleContract.NFC_PACKAGE).putExtras(extras));
    }

    private void begin(String tag, long requestedAt) {
        ModuleConnection badge = ModuleConnection.read(prefs);
        if (casting != null || !badge.canConnect() || !badge.tag().equals(tag) || requestedAt <= lastBadgeEnd
                || !ModuleContract.unlocked(this) || !BluetoothAdapter.checkBluetoothAddress(badge.address())) return;
        casting = new AppCastSession(this, main, badge);
        casting.start();
    }

    void sessionEnded(AppCastSession session, String detail, boolean badgeEnded) {
        if (casting != session) return;
        casting = null;
        if (badgeEnded) lastBadgeEnd = SystemClock.elapsedRealtime();
        ModuleConnection.publish(false, detail);
    }

    void saveFirmware(ModuleConnection badge, Bundle report) {
        if (!badge.tag().equals(prefs.getString(ModuleContract.TAG, null))
                || !badge.address().equals(prefs.getString(ModuleContract.ADDRESS, null))) return;
        BadgeFirmware firmware = BadgeFirmware.fromWire(report.getByteArray(ModuleContract.BADGE_FIRMWARE));
        if (firmware == null && !report.getBoolean(BadgeFirmware.UPDATE_REQUIRED)) return;
        String setting = firmware == null ? BadgeFirmware.UPDATE_REQUIRED : firmware.setting();
        prefs.edit().putString(ModuleContract.BADGE_FIRMWARE,
                BadgeFirmware.bindingPrefix(badge.tag(), badge.address()) + setting).apply();
    }

    @SuppressLint("MissingPermission")
    private void refresh() {
        if (current != this || !allowed(this)) return;
        try {
            notifications.notify(NOTIFICATION_ID, notification());
        } catch (RuntimeException error) {
            Log.w(TAG, "Could not update the connection notification", error);
        }
    }

    private Notification notification() {
        var connection = ModuleConnection.read(prefs);
        String detail = connection.status();
        var settings = new Intent(this, ModuleSetupActivity.class);
        var message = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_slideshow)
                .setContentTitle("AI Passport 镜像")
                .setContentText(detail)
                .setStyle(new Notification.BigTextStyle().bigText(detail))
                .setContentIntent(PendingIntent.getActivity(this, 0, settings, PendingIntent.FLAG_IMMUTABLE))
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        if (connection.active()) addAction(message, "停止投屏", STOP, 1);
        else if (connection.canConnect()) addAction(message, "连接胸牌", CONNECT, 2);
        addAction(message, "关闭后台服务", EXIT, 3);
        return message.build();
    }

    private void addAction(Notification.Builder notification, String title, String action, int request) {
        Intent intent = new Intent(this, ConnectionNotificationService.class).setAction(action);
        PendingIntent pending = PendingIntent.getService(this, request, intent, PendingIntent.FLAG_IMMUTABLE);
        notification.addAction(new Notification.Action.Builder(null, title, pending).build());
    }

    @Override public void onDestroy() {
        if (current == this) {
            current = null;
            armNfc();
        }
        unregisterReceiver(taps);
        ModuleConnection.removeObserver(connectionChanged);
        prefs.unregisterOnSharedPreferenceChangeListener(changes);
        if (casting != null) casting.stop("后台服务已关闭。");
        else ModuleConnection.publish(false, null);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
