package io.aipassport.selfie;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.UserManager;
import android.util.Log;

public final class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) return;
        UserManager users = context.getSystemService(UserManager.class);
        if (users == null || !users.isSystemUser() || !users.isUserUnlocked()) return;
        Log.i("PassportBoot", "Refreshing the badge binding after " + action);
        ModuleProvider.sendWithIdentity(context, new Intent(ModuleContract.NFC_BINDING_CHANGED)
                .setPackage(ModuleContract.NFC_PACKAGE));
        ConnectionNotificationService.start(context);
    }
}
