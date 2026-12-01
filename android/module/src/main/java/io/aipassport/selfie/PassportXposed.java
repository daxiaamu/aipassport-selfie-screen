package io.aipassport.selfie;

import android.app.Application;
import android.app.Instrumentation;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.nfc.Tag;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Messenger;
import android.os.SystemClock;
import android.content.pm.PackageManager;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public final class PassportXposed implements IXposedHookLoadPackage {
    private final AtomicBoolean started = new AtomicBoolean();

    @Override public void handleLoadPackage(XC_LoadPackage.LoadPackageParam load) {
        try {
            if (ModuleContract.FRAMEWORK_PACKAGE.equals(load.packageName)
                    && (ModuleContract.FRAMEWORK_PACKAGE.equals(load.processName)
                        || "system_server".equals(load.processName))) {
                hookFramework(load.classLoader);
            } else if (ModuleContract.UI_PACKAGE.equals(load.packageName) && load.packageName.equals(load.processName)) {
                hookSystemUi(load);
            } else if (ModuleContract.NFC_PACKAGE.equals(load.packageName)) {
                hookNfc(load.classLoader);
            }
        } catch (Throwable error) {
            XposedBridge.log(error);
        }
    }

    private void hookFramework(ClassLoader loader) {
        Class<?> server = XposedHelpers.findClass("com.android.server.SystemServer", loader);
        XposedBridge.hookAllMethods(server, "startOtherServices", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (param.hasThrowable() || !started.compareAndSet(false, true)) return;
                try {
                    Context context = (Context) XposedHelpers.getObjectField(param.thisObject, "mSystemContext");
                    if (context != null) {
                        FrameworkTransport.register(context);
                        FrameworkNfc.register(context);
                    }
                } catch (Throwable error) {
                    XposedBridge.log(error);
                }
            }
        });
    }

    private void hookSystemUi(XC_LoadPackage.LoadPackageParam load) {
        Consumer<Context> initialize = context -> {
            if (started.compareAndSet(false, true)) new ModuleController(context).register();
        };
        afterApplicationCreate(ModuleContract.UI_PACKAGE, initialize);
        if (load.appInfo == null || load.appInfo.className == null) return;
        Class<?> type = XposedHelpers.findClassIfExists(load.appInfo.className, load.classLoader);
        while (type != null && type != Application.class) {
            try {
                Method onCreate = type.getDeclaredMethod("onCreate");
                XposedBridge.hookMethod(onCreate, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        if (param.hasThrowable()) return;
                        try {
                            initialize.accept((Application) param.thisObject);
                        } catch (RuntimeException | Error error) {
                            XposedBridge.log(error);
                        }
                    }
                });
                return;
            } catch (NoSuchMethodException e) {
                type = type.getSuperclass();
            }
        }
    }

    private void afterApplicationCreate(String packageName, Consumer<Context> callback) {
        XposedHelpers.findAndHookMethod(Instrumentation.class, "callApplicationOnCreate", Application.class,
                new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                Application application = (Application) param.args[0];
                if (param.hasThrowable() || !packageName.equals(application.getPackageName())) return;
                try {
                    callback.accept(application);
                } catch (RuntimeException | Error error) {
                    XposedBridge.log(error);
                }
            }
        });
    }

    private void hookNfc(ClassLoader loader) {
        var router = new TapRouter();
        afterApplicationCreate(ModuleContract.NFC_PACKAGE, router::start);
        Class<?> dispatcher = XposedHelpers.findClass("com.android.nfc.NfcDispatcher", loader);
        XposedBridge.hookAllMethods(dispatcher, "dispatchTag", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (!(param.method instanceof Method method) || method.getReturnType() != int.class
                        || param.args.length == 0 || !(param.args[0] instanceof Tag tag)) return;
                if (router.postTap(ModuleContract.tagId(tag.getId()))) {
                    param.setResult(1); // AOSP NfcDispatcher.DISPATCH_SUCCESS
                }
            }
        });
        hookTagEndpoint(loader, router);
    }

    private void hookTagEndpoint(ClassLoader loader, TapRouter router) {
        Class<?> handler = XposedHelpers.findClassIfExists("com.android.nfc.NfcService$NfcServiceHandler", loader);
        Class<?> endpoint = XposedHelpers.findClassIfExists("com.android.nfc.DeviceHost$TagEndpoint", loader);
        Class<?> readerMode = XposedHelpers.findClassIfExists("com.android.nfc.NfcService$ReaderModeParams", loader);
        if (handler == null || endpoint == null || readerMode == null) return;
        Method dispatch = XposedHelpers.findMethodExactIfExists(handler, "dispatchTagEndpoint", endpoint, readerMode);
        Method uid = XposedHelpers.findMethodExactIfExists(endpoint, "getUid");
        if (dispatch == null || uid == null || uid.getReturnType() != byte[].class) return;
        XposedBridge.hookMethod(dispatch, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                // Reader mode belongs to its foreground app. Otherwise observe the UID
                // before an OEM callback can skip the normal NfcDispatcher route.
                if (param.args[0] == null || param.args[1] != null) return;
                try {
                    router.postTap(ModuleContract.tagId((byte[]) uid.invoke(param.args[0])));
                } catch (ReflectiveOperationException | RuntimeException error) {
                    Log.w("PassportNfc", "Could not read discovered tag UID", error);
                }
            }
        });
        Log.i("PassportNfc", "Observing tags before OEM NFC dispatch");
    }

    private static final class TapRouter {
        private volatile Handler worker;
        private volatile String boundTag;
        private Context context;
        private Messenger replies;
        private String lastTapId;
        private long lastTap;

        synchronized void start(Context app) {
            if (worker != null) return;
            var thread = new HandlerThread("PassportNfc");
            thread.start();
            context = app;
            replies = new Messenger(new Handler(thread.getLooper(), message -> {
                if (message.sendingUid != ModuleContract.FRAMEWORK_UID || message.what != FrameworkNfc.BINDING) {
                    return true;
                }
                String received = message.getData().getString(ModuleContract.TAG);
                if (boundTag == null && received != null) Log.i("PassportNfc", "Loaded existing badge binding");
                boundTag = received;
                if (message.getData().getBoolean(ModuleContract.ACCEPTED)) {
                    Log.i("PassportNfc", "Dispatched tap for bound badge");
                }
                return true;
            }));
            worker = new Handler(thread.getLooper());
            worker.post(() -> {
                try {
                    var userEvents = new IntentFilter(Intent.ACTION_USER_UNLOCKED);
                    userEvents.addAction(Intent.ACTION_USER_PRESENT);
                    userEvents.addAction(ModuleContract.NFC_BINDING_CHANGED);
                    app.registerReceiver(new BroadcastReceiver() {
                        @Override public void onReceive(Context unused, Intent intent) {
                            if (ModuleContract.NFC_BINDING_CHANGED.equals(intent.getAction())) {
                                if (!isModule(getSentFromUid())) return;
                                boundTag = null;
                            }
                            if (boundTag == null) request(null);
                        }
                    }, userEvents, null, worker, Context.RECEIVER_EXPORTED);
                } catch (RuntimeException | Error e) {
                    XposedBridge.log(e);
                }
                request(null);
            });
        }

        boolean postTap(String id) {
            Handler queue = worker;
            if (queue == null || id == null) return false;
            String cached = boundTag;
            if (cached != null && !id.equals(cached)) return false;
            boolean queued = queue.post(() -> request(id));
            return id.equals(cached) && queued;
        }

        private boolean isModule(int uid) {
            try {
                return uid == context.getPackageManager().getPackageUid(ModuleContract.PACKAGE, 0);
            } catch (PackageManager.NameNotFoundException e) {
                return false;
            }
        }

        private void request(String id) {
            try {
                if (!ModuleContract.unlocked(context)) return;
                if (id != null) {
                    String cached = boundTag;
                    if (cached != null && !id.equals(cached)) return;
                    long now = SystemClock.elapsedRealtime();
                    if (id.equals(lastTapId) && now - lastTap < 1000) return;
                    lastTapId = id;
                    lastTap = now;
                }
                ModuleProvider.sendWithIdentity(context, new Intent(ModuleContract.NFC_REQUEST)
                        .setPackage(ModuleContract.FRAMEWORK_PACKAGE).putExtra(ModuleContract.TAG, id)
                        .putExtra(FrameworkNfc.REPLY, replies));
            } catch (RuntimeException | Error e) {
                Log.w("PassportNfc", "Could not send NFC request to the system framework", e);
            }
        }
    }

}
