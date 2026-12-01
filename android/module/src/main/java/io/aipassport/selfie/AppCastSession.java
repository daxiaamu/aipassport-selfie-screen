package io.aipassport.selfie;

import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;

import java.util.NoSuchElementException;

final class AppCastSession {
    private static final int START_MS = 48_000;
    private static final int RECOVERY_MS = 46_000;
    private static final int HOTSPOT_RETRY_MS = 1500;
    private final ConnectionNotificationService service;
    private final Handler main;
    private final ModuleConnection badge;
    private final Messenger client;
    private final Runnable attachTimeout = () -> end("投屏服务未就绪，请检查 LSPosed 作用域。", false, true);
    private final Runnable timeout = () -> end("胸牌连接超时，请确认胸牌开机后重新连接。", false, true);
    private final Runnable hotspotRetry = this::retryHotspot;
    private final IBinder.DeathRecipient bridgeDeath;
    private Messenger bridge;
    private boolean reconnecting;
    private boolean finished;

    AppCastSession(ConnectionNotificationService service, Handler main, ModuleConnection badge) {
        this.service = service;
        this.main = main;
        this.badge = badge;
        client = new Messenger(new Handler(main.getLooper(), this::receive));
        bridgeDeath = () -> main.post(() -> end("投屏服务已结束，请重新连接胸牌。", false, false));
    }

    void start() {
        ModuleConnection.publish(true, "正在连接胸牌。");
        main.postDelayed(attachTimeout, 5000);
        ModuleContract.broadcast(service, request(ModuleContract.CAST_REQUEST)
                .putExtra(ModuleContract.TAG, badge.tag()).putExtra(ModuleContract.ADDRESS, badge.address()));
    }

    private Intent request(String action) {
        return new Intent(action).setPackage(ModuleContract.UI_PACKAGE).putExtra(CastBridge.CLIENT, client);
    }

    private boolean receive(Message message) {
        if (finished || !ModuleContract.senderIs(service, ModuleContract.UI_PACKAGE, message.sendingUid, true)) return true;
        switch (message.what) {
            case CastBridge.READY -> {
                if (bridge != null || message.replyTo == null) break;
                bridge = message.replyTo;
                try {
                    bridge.getBinder().linkToDeath(bridgeDeath, 0);
                } catch (RemoteException error) {
                    end("投屏服务已结束，请重新连接胸牌。", false, false);
                    break;
                }
                main.removeCallbacks(attachTimeout);
                main.postDelayed(timeout, START_MS);
            }
            case CastBridge.STATUS -> ModuleConnection.publish(true, message.getData().getString(ModuleContract.STATUS));
            case CastBridge.CONNECTED -> {
                reconnecting = false;
                main.removeCallbacks(timeout);
                main.removeCallbacks(hotspotRetry);
            }
            case CastBridge.RECONNECTING -> {
                if (!reconnecting) {
                    reconnecting = true;
                    main.removeCallbacks(timeout);
                    main.postDelayed(timeout, RECOVERY_MS);
                }
            }
            case CastBridge.HOTSPOT_UNAVAILABLE -> {
                main.removeCallbacks(hotspotRetry);
                main.postDelayed(hotspotRetry, HOTSPOT_RETRY_MS);
            }
            case CastBridge.FINISHED -> end(message.getData().getString(ModuleContract.STATUS), message.arg1 != 0, false);
            case CastBridge.FIRMWARE -> service.saveFirmware(badge, message.getData());
        }
        return true;
    }

    private void retryHotspot() {
        if (!send(CastBridge.RETRY_HOTSPOT)) end("投屏服务已结束，请重新连接胸牌。", false, true);
    }

    private boolean send(int operation) {
        if (bridge == null) return false;
        try {
            Message request = Message.obtain(null, operation);
            request.replyTo = client;
            bridge.send(request);
            return true;
        } catch (RemoteException error) {
            return false;
        }
    }

    void stop(String detail) { end(detail, false, true); }

    private void end(String detail, boolean badgeEnded, boolean tellBridge) {
        if (finished) return;
        finished = true;
        main.removeCallbacks(attachTimeout);
        main.removeCallbacks(timeout);
        main.removeCallbacks(hotspotRetry);
        if (tellBridge && !send(CastBridge.STOP)) ModuleContract.broadcast(service, request(ModuleContract.CAST_CANCEL));
        if (bridge != null) {
            try { bridge.getBinder().unlinkToDeath(bridgeDeath, 0); }
            catch (NoSuchElementException ignored) { }
            bridge = null;
        }
        service.sessionEnded(this, detail, badgeEnded);
    }
}
