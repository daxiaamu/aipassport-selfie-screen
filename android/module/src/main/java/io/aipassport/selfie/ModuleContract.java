package io.aipassport.selfie;

import android.app.BroadcastOptions;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.PowerManager;

import java.util.regex.Pattern;

final class ModuleContract {
    static final String PACKAGE = BuildConfig.APPLICATION_ID;
    static final String FRAMEWORK_PACKAGE = "android";
    static final int FRAMEWORK_UID = 1000;
    static final String NFC_PACKAGE = "com.android.nfc";
    static final String UI_PACKAGE = "com.android.systemui";
    static final String LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK";
    static final String PREFS = "passport_module";
    static final String CAST_REQUEST = PACKAGE + ".CAST_REQUEST";
    static final String REQUESTED_AT = "requested_at";
    static final String CAST_CANCEL = PACKAGE + ".CAST_CANCEL";
    static final String TRANSPORT = PACKAGE + ".TRANSPORT";
    static final String NFC_TAP = PACKAGE + ".NFC_TAP";
    static final String NFC_ARM = PACKAGE + ".NFC_ARM";
    static final String TAG = "tag";
    static final String ADDRESS = "address";
    static final String STATUS = "status";
    static final String BADGE_FIRMWARE = "badge_firmware";
    private static final Pattern TAG_ID = Pattern.compile("(?:[0-9a-f]{2}){1,16}");

    private ModuleContract() {}

    static void broadcast(Context context, Intent intent) {
        BroadcastOptions options = BroadcastOptions.makeBasic();
        options.setShareIdentityEnabled(true);
        intent.addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY);
        context.sendBroadcast(intent, null, options.toBundle());
    }

    static boolean senderIs(Context context, String name, int uid, boolean system) {
        try {
            ApplicationInfo info = context.getPackageManager().getApplicationInfo(name, 0);
            return uid == info.uid && (!system || (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0);
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    static boolean unlocked(Context context) {
        KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
        PowerManager power = context.getSystemService(PowerManager.class);
        return keyguard != null && power != null && power.isInteractive()
                && !keyguard.isKeyguardLocked() && !keyguard.isDeviceLocked();
    }

    static boolean validTag(String value) {
        return value != null && TAG_ID.matcher(value).matches();
    }

    static String tagId(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > 16) return null;
        return java.util.HexFormat.of().formatHex(bytes);
    }
}
