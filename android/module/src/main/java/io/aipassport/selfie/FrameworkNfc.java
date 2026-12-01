package io.aipassport.selfie;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.util.Log;

final class FrameworkNfc {
    static final String REPLY = "reply";
    static final int BINDING = 1;

    private FrameworkNfc() {}

    static void register(Context context) {
        var thread = new HandlerThread("PassportFrameworkNfc");
        thread.start();
        var worker = new Handler(thread.getLooper());
        worker.post(() -> {
            try {
                context.registerReceiver(new BroadcastReceiver() {
                    @Override public void onReceive(Context unused, Intent intent) {
                        request(context, getSentFromUid(), intent);
                    }
                }, new IntentFilter(ModuleContract.NFC_REQUEST), "android.permission.NFC", worker,
                        Context.RECEIVER_EXPORTED);
                Log.i("PassportNfc", "Framework NFC receiver registered");
            } catch (RuntimeException | Error error) {
                Log.w("PassportNfc", "Could not register the framework NFC receiver", error);
                thread.quitSafely();
            }
        });
    }

    private static void request(Context context, int caller, Intent intent) {
        try {
            ApplicationInfo nfc = context.getPackageManager().getApplicationInfo(ModuleContract.NFC_PACKAGE, 0);
            if (caller != nfc.uid || (nfc.flags & ApplicationInfo.FLAG_SYSTEM) == 0
                    || !ModuleContract.unlocked(context)) return;
            Messenger reply = intent.getParcelableExtra(REPLY, Messenger.class);
            if (reply == null) return;
            String id = intent.getStringExtra(ModuleContract.TAG);
            if (id != null && !ModuleContract.validTag(id)) return;
            Bundle result = context.getContentResolver().call(ModuleContract.URI, id == null ? "tag" : "tap",
                    id, null);
            if (result == null) return;
            Message message = Message.obtain(null, BINDING);
            message.setData(result);
            reply.send(message);
        } catch (RemoteException ignored) {
            // The NFC service may have restarted while the provider was being opened.
        } catch (Exception | Error error) {
            Log.w("PassportNfc", "Could not access the binding from the system framework", error);
        }
    }
}
