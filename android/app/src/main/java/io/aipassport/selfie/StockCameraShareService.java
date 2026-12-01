package io.aipassport.selfie;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

import androidx.core.content.IntentCompat;

import java.nio.ByteBuffer;

public final class StockCameraShareService extends Service implements PreviewNetwork.Listener {
    static final String ACTION_ENDED = "io.aipassport.selfie.STOCK_CAMERA_ENDED";
    static final String DETAIL = "detail";
    private static final String ACTION_START = "io.aipassport.selfie.STOCK_CAMERA_START";
    private static final String ACTION_STOP = "io.aipassport.selfie.STOCK_CAMERA_STOP";
    private static final String CONSENT = "consent";
    private static final String CHANNEL = "stock_camera";
    private static final String TAG = "StockCameraShare";
    private static final int NOTIFICATION_ID = 10;
    private static final int MAX_EDGE = 540;
    private static final long CAMERA_STARTUP_MS = 30_000;
    private static final long CAMERA_AWAY_MS = 60_000;

    // The UI transfers the existing connection on the main thread. It is never serialized.
    private record Launch(PreviewNetwork network, StockCameraTarget camera, Rect bounds, int density)
            implements PreviewNetwork.Listener {
        @Override public void onReady() {}
        @Override public void onShutter(int token) { network.replyToStockShutter(token, false); }
        @Override public void onFailure(String detail) {}
    }

    private static Launch pending;
    private static StockCameraShareService running;

    private volatile PreviewNetwork network;
    private StockCameraTarget camera;
    private MediaProjection projection;
    private VirtualDisplay display;
    private volatile ImageReader reader;
    private HandlerThread encoderThread;
    private Handler encoder;
    private final Handler main = new Handler(Looper.getMainLooper());
    private int density;
    private boolean projectedVisible;
    private volatile boolean canEncode;
    private long lastEncoded;
    private long started;
    private long lastVisible;
    private long lastDelivered;
    private long readyToDeliverSince;
    private int connectionGeneration;
    private boolean reportedMissingShutter;

    static boolean isSharing() {
        return pending != null || running != null;
    }

    static boolean start(Activity activity, PreviewNetwork network, StockCameraTarget camera, Intent consent) {
        if (isSharing()) {
            network.close();
            return false;
        }
        Rect bounds = activity.getWindowManager().getMaximumWindowMetrics().getBounds();
        Launch launch = new Launch(network, camera, bounds, activity.getResources().getConfiguration().densityDpi);
        pending = launch;
        network.setListener(launch);
        Intent service = new Intent(activity, StockCameraShareService.class).setAction(ACTION_START)
                .putExtra(CONSENT, consent);
        try {
            activity.startForegroundService(service);
            return true;
        } catch (RuntimeException e) {
            pending = null;
            network.close();
            Log.w(TAG, "Cannot start foreground sharing service", e);
            return false;
        }
    }

    static void stop(Context context) {
        if (running != null) {
            running.finish("已停止共享系统相机。");
        } else if (pending != null) {
            pending.network().close();
            pending = null;
            context.stopService(new Intent(context, StockCameraShareService.class));
            announceEnded(context, "已停止共享系统相机。");
        }
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            finish("已停止共享系统相机。");
            return START_NOT_STICKY;
        }
        if (!ACTION_START.equals(intent.getAction()) || pending == null) {
            if (running != this) stopSelf(startId);
            return START_NOT_STICKY;
        }
        Launch launch = pending;
        pending = null;
        running = this;
        network = launch.network();
        network.setListener(this);
        camera = launch.camera();
        density = Math.max(1, launch.density());
        try {
            setForegroundStatus("仅向已连接的胸牌发送相机取景。");
            Intent consent = IntentCompat.getParcelableExtra(intent, CONSENT, Intent.class);
            if (consent == null || !network.isReady()) {
                finish("取景连接已断开，请重新连接胸牌。");
                return START_NOT_STICKY;
            }
            beginProjection(consent, launch.bounds());
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot start camera projection", e);
            finish("系统相机共享启动失败，请重新连接并授权共享相机应用。");
        }
        return START_NOT_STICKY;
    }

    private Notification notification(String detail) {
        NotificationManager service = getSystemService(NotificationManager.class);
        service.createNotificationChannel(new NotificationChannel(CHANNEL, "系统相机取景",
                NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 0,
                new Intent(this, StockCameraShareService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent show = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.icon)
                .setContentTitle("正在共享系统相机").setContentText(detail)
                .setContentIntent(show).setOngoing(true).setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(null, "停止共享", stop).build()).build();
    }

    private void setForegroundStatus(String detail) {
        startForeground(NOTIFICATION_ID, notification(detail), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
    }

    private void updateForegroundStatus(String detail) {
        try {
            setForegroundStatus(detail);
        } catch (IllegalStateException | SecurityException e) {
            Log.d(TAG, "Sharing status changed before notification update", e);
        }
    }

    private final MediaProjection.Callback projectionEvents = new MediaProjection.Callback() {
        @Override public void onStop() {
            finish("Android 已停止共享系统相机。");
        }

        @Override public void onCapturedContentResize(int width, int height) {
            if (width > 0 && height > 0 && display != null) {
                try {
                    updateSurface(width, height);
                } catch (RuntimeException e) {
                    Log.w(TAG, "Cannot resize projection surface", e);
                }
            }
        }

        @Override public void onCapturedContentVisibilityChanged(boolean visible) {
            projectedVisible = visible;
            if (!visible) canEncode = false;
        }
    };

    private void beginProjection(Intent consent, Rect bounds) {
        projection = getSystemService(MediaProjectionManager.class).getMediaProjection(Activity.RESULT_OK, consent);
        if (projection == null) throw new IllegalStateException("Missing media projection");
        projection.registerCallback(projectionEvents, main);
        encoderThread = new HandlerThread("StockCameraFrames");
        encoderThread.start();
        encoder = new Handler(encoderThread.getLooper());
        started = SystemClock.elapsedRealtime();
        updateSurface(bounds.width(), bounds.height());
        main.post(checkCamera);
    }

    private void updateSurface(int sourceWidth, int sourceHeight) {
        float scale = Math.min(1f, (float) MAX_EDGE / Math.max(sourceWidth, sourceHeight));
        int width = Math.max(2, Math.round(sourceWidth * scale));
        int height = Math.max(2, Math.round(sourceHeight * scale));
        ImageReader previous = reader;
        if (previous != null && previous.getWidth() == width && previous.getHeight() == height) return;
        ImageReader next = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        next.setOnImageAvailableListener(this::onImage, encoder);
        try {
            if (display == null) {
                display = projection.createVirtualDisplay("AI Passport camera", width, height, density,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, next.getSurface(), null, main);
                if (display == null) throw new IllegalStateException("Missing virtual display");
            } else {
                display.resize(width, height, density);
                display.setSurface(next.getSurface());
            }
            reader = next;
        } catch (RuntimeException e) {
            closeReader(next);
            throw e;
        }
        closeReader(previous);
    }

    private final Runnable checkCamera = new Runnable() {
        @Override public void run() {
            if (network == null) return;
            long now = SystemClock.elapsedRealtime();
            canEncode = cameraVisible();
            if (canEncode) lastVisible = now;
            if (!canEncode || !network.isReady()) readyToDeliverSince = 0;
            else if (readyToDeliverSince == 0) readyToDeliverSince = now;
            if (lastVisible != 0 && now - lastVisible > CAMERA_AWAY_MS) {
                finish("长时间离开系统相机，共享已停止。");
            } else if (lastVisible == 0 && now - started > CAMERA_STARTUP_MS) {
                finish("未收到系统相机画面。请在共享选项中选择原厂相机。");
            } else if (lastDelivered == 0 && readyToDeliverSince != 0
                    && now - readyToDeliverSince > CAMERA_STARTUP_MS) {
                finish("系统相机共享未产生可传输画面，请重新发起共享。");
            } else {
                main.postDelayed(this, 200);
            }
        }
    };

    private boolean cameraVisible() {
        return projectedVisible && camera != null && StockCameraShutterService.isCameraActive(camera.packageName());
    }

    private void onImage(ImageReader source) {
        try (Image image = source.acquireLatestImage()) {
            PreviewNetwork connection = network;
            long now = SystemClock.elapsedRealtime();
            if (image == null || source != reader || !canEncode || connection == null
                    || !connection.wantsFrame() || now - lastEncoded < 66) return;
            lastEncoded = now;
            Image.Plane plane = image.getPlanes()[0];
            int stride = plane.getRowStride();
            if (plane.getPixelStride() != 4 || stride % 4 != 0 || stride < image.getWidth() * 4) return;
            Bitmap pixels = Bitmap.createBitmap(stride / 4, image.getHeight(), Bitmap.Config.ARGB_8888);
            try {
                ByteBuffer data = plane.getBuffer();
                if (data.remaining() < pixels.getByteCount()) {
                    ByteBuffer padded = ByteBuffer.allocate(pixels.getByteCount());
                    padded.put(data);
                    padded.position(0);
                    data = padded;
                }
                pixels.copyPixelsFromBuffer(data);
                byte[] frame = PreviewJpeg.encode(pixels, image.getWidth(), image.getHeight(), 0, false, true);
                if (frame != null) main.post(() -> {
                    if (network == connection && source == reader && connection.wantsFrame() && cameraVisible()) {
                        connection.offerFrame(frame);
                        lastDelivered = SystemClock.elapsedRealtime();
                    }
                });
            } finally {
                pixels.recycle();
            }
        } catch (RuntimeException e) {
            if (source == reader) Log.w(TAG, "Cannot read shared camera frame", e);
        }
    }

    @Override public void onReady() {
        connectionGeneration++;
        updateForegroundStatus("胸牌已重连，可继续取景。");
    }

    @Override public void onReconnecting() {
        connectionGeneration++;
        readyToDeliverSince = 0;
        updateForegroundStatus("正在重连胸牌，恢复后会自动继续取景。");
    }

    @Override public void onShutter(int token) {
        PreviewNetwork connection = network;
        if (connection == null) return;
        if (!cameraVisible()) {
            connection.replyToStockShutter(token, false);
            return;
        }
        int generation = connectionGeneration;
        StockCameraShutterService.fire(camera.packageName(), triggered -> {
            if (connection != network || generation != connectionGeneration) return;
            connection.replyToStockShutter(token, triggered);
            if (!triggered && !reportedMissingShutter) {
                reportedMissingShutter = true;
                Toast.makeText(this, "未找到系统相机快门，请确认在拍照模式。", Toast.LENGTH_LONG).show();
                updateForegroundStatus("未找到拍照快门，请保持原厂相机在拍照模式。");
            }
        });
    }

    @Override public void onFailure(String detail) {
        finish(detail);
    }

    private void closeReader(ImageReader old) {
        if (old == null) return;
        old.setOnImageAvailableListener(null, null);
        encoder.post(old::close);
    }

    private void finish(String detail) {
        release();
        announceEnded(this, detail);
        stopSelf();
    }

    private static void announceEnded(Context context, String detail) {
        context.sendBroadcast(new Intent(ACTION_ENDED).setPackage(context.getPackageName()).putExtra(DETAIL, detail));
    }

    private void release() {
        if (running == this) running = null;
        canEncode = false;
        main.removeCallbacksAndMessages(null);
        PreviewNetwork previous = network;
        network = null;
        if (previous != null) previous.close();
        if (display != null) {
            display.release();
            display = null;
        }
        if (projection != null) {
            projection.unregisterCallback(projectionEvents);
            projection.stop();
            projection = null;
        }
        ImageReader lastReader = reader;
        reader = null;
        closeReader(lastReader);
        if (encoderThread != null) {
            encoderThread.quitSafely();
            encoderThread = null;
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
    }

    @Override public void onDestroy() {
        release();
        super.onDestroy();
    }
}
