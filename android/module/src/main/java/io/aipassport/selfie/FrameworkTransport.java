package io.aipassport.selfie;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.util.Log;

import java.io.IOException;
import java.util.NoSuchElementException;

final class FrameworkTransport {
    static final int OPEN = 1;
    static final int CLOSE = 2;
    static final int FRAME = 3;
    static final int SHUTTER_RESULT = 4;
    static final int LISTENING = 5;
    static final int CONNECTED = 6;
    static final int LOST = 7;
    static final int CAMERA = 8;
    static final int SHUTTER = 9;
    static final int FRAME_ACKNOWLEDGED = 10;
    static final int ENDED = 11;
    static final int PERMISSION_MISSING = 12;
    static final int FAILED = 13;
    static final int READY = 14;
    static final int HOTSPOT_STOPPED = 15;

    static final String CLIENT = "client";
    static final String DATA = "data";

    private static final String TAG = "PassportTransport";
    private final Context context;
    private final HandlerThread worker;
    private final Handler control;
    private final Messenger endpoint;
    private Session active;
    private volatile boolean closed;

    static void register(Context context) {
        context.registerReceiver(new BroadcastReceiver() {
            private FrameworkTransport current;

            @Override public void onReceive(Context unused, Intent intent) {
                if (!ModuleContract.senderIs(context, ModuleContract.UI_PACKAGE, getSentFromUid(), true)) return;
                Messenger client = intent.getParcelableExtra(CLIENT, Messenger.class);
                if (client == null || !client.getBinder().isBinderAlive()) return;
                if (current != null && !current.closed) {
                    FrameworkTransport previous = current;
                    previous.control.post(() -> {
                        if (previous.active != null) previous.active.close();
                    });
                }
                FrameworkTransport next = new FrameworkTransport(context);
                current = next;
                next.control.post(() -> next.attach(client));
            }
        }, new IntentFilter(ModuleContract.TRANSPORT), "android.permission.STATUS_BAR_SERVICE",
                null, Context.RECEIVER_EXPORTED);
    }

    private FrameworkTransport(Context context) {
        this.context = context;
        worker = new HandlerThread("PassportFrameworkTransport");
        worker.start();
        control = new Handler(worker.getLooper(), this::receive) {
            @Override public void dispatchMessage(Message message) {
                try {
                    super.dispatchMessage(message);
                } catch (RuntimeException | Error error) {
                    Log.w(TAG, "Framework transport failed", error);
                    if (active != null) {
                        active.send(FAILED, 0);
                        if (active != null) active.close();
                    }
                }
            }
        };
        endpoint = new Messenger(control);
    }

    private boolean isSystemUi(int uid) {
        try {
            return ModuleContract.senderIs(context, ModuleContract.UI_PACKAGE, uid, true);
        } catch (RuntimeException error) { return false; }
    }

    private void attach(Messenger client) {
        if (client == null) return;
        if (active != null) active.close();
        Session session = new Session(client);
        active = session;
        try {
            client.getBinder().linkToDeath(session.death, 0);
            Message ready = Message.obtain(null, READY);
            ready.replyTo = endpoint;
            control.postDelayed(session.openTimeout, 5000);
            client.send(ready);
        } catch (RemoteException e) {
            session.close();
        }
    }

    private boolean receive(Message message) {
        Session session = active;
        if (session == null || !isSystemUi(message.sendingUid) || message.replyTo == null
                || !session.client.getBinder().equals(message.replyTo.getBinder())) return true;
        switch (message.what) {
            case OPEN -> open(session, message.getData().getByteArray(DATA));
            case CLOSE -> session.close();
            case HOTSPOT_STOPPED -> {
                if (session.link != null) session.link.disconnectPeer();
            }
            case FRAME -> {
                byte[] jpeg = message.getData().getByteArray(DATA);
                if (session.link != null && jpeg != null) session.link.offerFrame(jpeg);
            }
            case SHUTTER_RESULT -> {
                if (session.link != null) session.link.reportShutter(message.arg1, message.arg2 != 0);
            }
        }
        return true;
    }

    private void open(Session session, byte[] key) {
        if (session.link != null || key == null || key.length != 16) return;
        if (Build.VERSION.SDK_INT >= 37 && context.getPackageManager().checkPermission(
                ModuleContract.LOCAL_NETWORK_PERMISSION, ModuleContract.PACKAGE) != PackageManager.PERMISSION_GRANTED) {
            session.send(PERMISSION_MISSING, 0);
            session.close();
            return;
        }
        try {
            control.removeCallbacks(session.openTimeout);
            session.link = new PhoneLink(control, key, session);
            session.link.start();
            session.send(LISTENING, session.link.port());
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Failed to start the framework TCP listener", e);
            session.send(FAILED, 0);
            session.close();
        }
    }

    private final class Session implements PhoneLink.Listener {
        final Messenger client;
        final IBinder.DeathRecipient death = () -> control.post(this::close);
        final Runnable openTimeout = this::close;
        PhoneLink link;

        Session(Messenger client) {
            this.client = client;
        }

        void close() {
            if (active != this) return;
            active = null;
            closed = true;
            control.removeCallbacks(openTimeout);
            try {
                client.getBinder().unlinkToDeath(death, 0);
            } catch (NoSuchElementException ignored) {
                // The client may already have died.
            }
            if (link != null) link.close();
            if (link == null) worker.quitSafely();
            else control.postDelayed(worker::quitSafely, 550);
        }

        void send(int operation, int value) {
            if (active != this) return;
            try {
                client.send(Message.obtain(null, operation, value, 0));
            } catch (RemoteException e) {
                close();
            }
        }

        @Override public void onConnected() { send(CONNECTED, 0); }
        @Override public void onLost() { send(LOST, 0); }
        @Override public void onCamera() { send(CAMERA, 0); }
        @Override public void onShutter(int request) { send(SHUTTER, request); }
        @Override public void onFrameAcknowledged() { send(FRAME_ACKNOWLEDGED, 0); }
        @Override public void onEnded() {
            send(ENDED, 0);
            close();
        }
    }
}
