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
import android.os.IBinder;
import android.os.SystemClock;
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
                    }
                } catch (Throwable error) {
                    XposedBridge.log(error);
                }
            }
        });
    }

    private void hookSystemUi(XC_LoadPackage.LoadPackageParam load) {
        Consumer<Context> initialize = context -> {
            if (started.compareAndSet(false, true)) ModuleController.register(context);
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
        private volatile Binding binding;
        private Context context;
        private String lastTapId;
        private long lastTap;

        private record Binding(String tag, IBinder service) {}

        synchronized void start(Context app) {
            if (worker != null) return;
            context = app;
            Handler handler = new Handler(app.getMainLooper());
            app.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context unused, Intent intent) {
                    if (!ModuleContract.senderIs(app, ModuleContract.PACKAGE, getSentFromUid(), false)) return;
                    Bundle data = intent.getExtras();
                    String tag = intent.getStringExtra(ModuleContract.TAG);
                    IBinder service = data == null ? null : data.getBinder(CastBridge.CLIENT);
                    binding = ModuleContract.validTag(tag) && service != null ? new Binding(tag, service) : null;
                }
            }, new IntentFilter(ModuleContract.NFC_ARM), null, handler, Context.RECEIVER_EXPORTED);
            worker = handler;
        }

        boolean postTap(String id) {
            Handler queue = worker;
            if (queue == null || !ModuleContract.validTag(id)) return false;
            String cached = liveTag();
            if (cached != null && !id.equals(cached)) return false;
            boolean queued = queue.post(() -> dispatch(id));
            return id.equals(cached) && queued;
        }

        private String liveTag() {
            Binding current = binding;
            return current != null && current.service().isBinderAlive() ? current.tag() : null;
        }

        private void dispatch(String id) {
            try {
                if (!ModuleContract.unlocked(context)) return;
                String cached = liveTag();
                if (cached != null && !id.equals(cached)) return;
                long now = SystemClock.elapsedRealtime();
                if (id.equals(lastTapId) && now - lastTap < 1000) return;
                lastTapId = id;
                lastTap = now;
                ModuleContract.broadcast(context, new Intent(ModuleContract.NFC_TAP)
                        .setPackage(ModuleContract.PACKAGE).putExtra(ModuleContract.TAG, id)
                        .putExtra(ModuleContract.REQUESTED_AT, now));
            } catch (RuntimeException | Error e) {
                Log.w("PassportNfc", "Could not send NFC tap to the running app", e);
            }
        }
    }

}
