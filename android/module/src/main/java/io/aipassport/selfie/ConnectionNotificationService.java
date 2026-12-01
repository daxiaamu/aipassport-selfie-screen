package io.aipassport.selfie;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.util.Log;

public final class ConnectionNotificationService extends Service {
    private static final String CHANNEL = "passport_connection";
    private static final int NOTIFICATION_ID = 2;
    private static final String CONNECT = ModuleContract.PACKAGE + ".CONNECT_FROM_NOTIFICATION";
    private static final String STOP = ModuleContract.PACKAGE + ".STOP_FROM_NOTIFICATION";
    private static volatile ConnectionNotificationService current;

    private NotificationManager notifications;
    private SharedPreferences prefs;
    private final Runnable connectionChanged = this::refresh;
    private final SharedPreferences.OnSharedPreferenceChangeListener changes = (preferences, key) -> {
        if (ModuleConnection.changed(key)) refresh();
    };

    static boolean allowed(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null || !manager.areNotificationsEnabled()) return false;
        NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
        return channel == null || channel.getImportance() != NotificationManager.IMPORTANCE_NONE;
    }

    static void start(Context context) {
        if (!allowed(context)) return;
        try {
            context.startForegroundService(new Intent(context, ConnectionNotificationService.class));
        } catch (RuntimeException error) {
            Log.w("PassportBoot", "Could not start the connection notification", error);
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences(ModuleContract.PREFS, MODE_PRIVATE);
        notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL, "AI Passport 连接状态",
                NotificationManager.IMPORTANCE_LOW));
        prefs.registerOnSharedPreferenceChangeListener(changes);
        ModuleConnection.observe(connectionChanged);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (!allowed(this)) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (current != this) {
            try {
                startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
                current = this;
            } catch (RuntimeException error) {
                Log.w("PassportBoot", "Could not publish the connection notification", error);
                stopSelf(startId);
                return START_NOT_STICKY;
            }
        }
        String action = intent == null ? null : intent.getAction();
        if (STOP.equals(action)) {
            ModuleConnection.read(prefs).stop(this);
        } else if (CONNECT.equals(action)) {
            ModuleConnection.read(prefs).connect(this);
        }
        return START_STICKY;
    }

    @SuppressLint("MissingPermission")
    private void refresh() {
        if (current != this || !allowed(this)) return;
        try {
            notifications.notify(NOTIFICATION_ID, notification());
        } catch (RuntimeException error) {
            Log.w("PassportBoot", "Could not update the connection notification", error);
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
        return message.build();
    }

    private void addAction(Notification.Builder notification, String title, String action, int request) {
        Intent intent = new Intent(this, ConnectionNotificationService.class).setAction(action);
        PendingIntent pending = PendingIntent.getService(this, request, intent, PendingIntent.FLAG_IMMUTABLE);
        notification.addAction(new Notification.Action.Builder(null, title, pending).build());
    }

    @Override public void onDestroy() {
        if (current == this) current = null;
        ModuleConnection.removeObserver(connectionChanged);
        prefs.unregisterOnSharedPreferenceChangeListener(changes);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
