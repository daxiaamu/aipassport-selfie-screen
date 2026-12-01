package io.aipassport.selfie;

import android.app.BroadcastOptions;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.SystemClock;

public final class ModuleProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }

    @Override public synchronized Bundle call(String method, String argument, Bundle extras) {
        Context context = getContext();
        if (context == null) return Bundle.EMPTY;
        int caller = Binder.getCallingUid();
        SharedPreferences prefs = context.getSharedPreferences(ModuleContract.PREFS, Context.MODE_PRIVATE);
        Bundle result = new Bundle();
        String boundTag = prefs.getString(ModuleContract.TAG, null);
        boolean matches = ModuleContract.validTag(argument) && argument.equals(boundTag);
        if (("tag".equals(method) || "tap".equals(method))
                && isSystemPackage(context, caller, ModuleContract.FRAMEWORK_PACKAGE)) {
            result.putString(ModuleContract.TAG, boundTag);
            if ("tap".equals(method) && matches && prefs.contains(ModuleContract.ADDRESS)) {
                long identity = Binder.clearCallingIdentity();
                try {
                    sendToSystem(context, ModuleContract.TAP, argument);
                    result.putBoolean(ModuleContract.ACCEPTED, true);
                } finally {
                    Binder.restoreCallingIdentity(identity);
                }
            }
        } else if (isSystemPackage(context, caller, ModuleContract.UI_PACKAGE)) {
            switch (method) {
                case "address" -> {
                    if (matches) result.putString(ModuleContract.ADDRESS, prefs.getString(ModuleContract.ADDRESS, null));
                }
                case "begin" -> {
                    if (!matches) break;
                    String previous = prefs.getString(ModuleContract.PHASE, null);
                    if (previous == null) {
                        String connecting = "正在连接胸牌。";
                        boolean recorded = prefs.edit()
                                .putString(ModuleContract.PHASE, "启动本地热点")
                                .putString(ModuleContract.STATUS, connecting).commit();
                        if (recorded) ModuleConnection.reportLive(connecting);
                        result.putBoolean(ModuleContract.ACCEPTED, recorded);
                    } else {
                        prefs.edit().putBoolean(ModuleContract.BLOCKED, true)
                                .putString(ModuleContract.STATUS, "上次投屏在「" + previous
                                        + "」阶段异常中断。自动投屏已暂停。").apply();
                    }
                }
                case "phase" -> {
                    if (argument != null && prefs.contains(ModuleContract.PHASE)) {
                        result.putBoolean(ModuleContract.ACCEPTED, prefs.edit()
                                .putString(ModuleContract.PHASE, argument).commit());
                    }
                }
                case "finish" -> {
                    prefs.edit().remove(ModuleContract.PHASE).remove(ModuleContract.BLOCKED)
                            .putString(ModuleContract.STATUS, argument).commit();
                    ModuleConnection.reportLive(null);
                }
                case "live" -> {
                    if (argument != null && prefs.contains(ModuleContract.PHASE)
                            && !prefs.getBoolean(ModuleContract.BLOCKED, false)) {
                        ModuleConnection.reportLive(argument);
                    }
                }
                case "status" -> {
                    if (argument != null && !prefs.getBoolean(ModuleContract.BLOCKED, false)) {
                        prefs.edit().putString(ModuleContract.STATUS, argument).commit();
                    }
                }
                default -> throw new SecurityException("Unsupported module provider call");
            }
        } else {
            throw new SecurityException("Unsupported module provider call");
        }
        return result;
    }

    private boolean isSystemPackage(Context context, int uid, String expected) {
        if (!expected.equals(getCallingPackage())) return false;
        try {
            PackageManager pm = context.getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(expected, 0);
            return info.uid == uid && (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    static void sendToSystem(Context context, String action, String tag) {
        sendWithIdentity(context, new Intent(action).setPackage(ModuleContract.UI_PACKAGE)
                .putExtra(ModuleContract.TAG, tag).putExtra(ModuleContract.REQUESTED_AT, SystemClock.elapsedRealtime()));
    }

    static void sendWithIdentity(Context context, Intent intent) {
        BroadcastOptions options = BroadcastOptions.makeBasic();
        options.setShareIdentityEnabled(true);
        context.sendBroadcast(intent, null, options.toBundle());
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        throw new UnsupportedOperationException();
    }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
}
