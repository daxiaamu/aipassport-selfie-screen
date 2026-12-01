package io.aipassport.selfie;

import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.util.Size;

import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.core.resolutionselector.AspectRatioStrategy;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.LifecycleOwner;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

final class SelfieCamera {
    private final Context context;
    private final LifecycleOwner owner;
    private final PreviewView view;
    private final PassportLink link;
    private final Executor main;
    private final ExecutorService analysisExecutor = Executors.newSingleThreadExecutor();
    private ProcessCameraProvider provider;
    private ImageCapture capture;
    private boolean front;
    private boolean takingPhoto;
    private volatile int generation;
    private long lastFrame;

    SelfieCamera(Context context, LifecycleOwner owner, PreviewView view, PassportLink link) {
        this.context = context;
        this.owner = owner;
        this.view = view;
        this.link = link;
        main = ContextCompat.getMainExecutor(context);
    }

    void start(Runnable onReady, Runnable onError) {
        int request = ++generation;
        var future = ProcessCameraProvider.getInstance(context);
        future.addListener(() -> {
            if (request != generation) return;
            try {
                provider = future.get();
                if (!provider.hasCamera(selector())) front = !front;
                bind();
                onReady.run();
            } catch (Exception e) {
                Log.w("SelfieCamera", "Cannot start camera", e);
                onError.run();
            }
        }, main);
    }

    boolean switchLens() {
        if (provider == null || capture == null || takingPhoto) return false;
        boolean previous = front;
        front = !front;
        try {
            if (!provider.hasCamera(selector())) {
                front = previous;
                return false;
            }
            bind();
            return true;
        } catch (Exception e) {
            front = previous;
            try {
                bind();
            } catch (RuntimeException recovery) {
                Log.w("SelfieCamera", "Cannot restore camera", recovery);
            }
            Log.w("SelfieCamera", "Cannot switch camera", e);
            return false;
        }
    }

    boolean isFront() {
        return front;
    }

    private CameraSelector selector() {
        return front ? CameraSelector.DEFAULT_FRONT_CAMERA : CameraSelector.DEFAULT_BACK_CAMERA;
    }

    private void bind() {
        int request = ++generation;
        capture = null;
        boolean mirror = front;
        int rotation = view.getDisplay().getRotation();
        Preview preview = new Preview.Builder().setTargetRotation(rotation).build();
        preview.setSurfaceProvider(view.getSurfaceProvider());
        ResolutionSelector resolution = new ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(new ResolutionStrategy(new Size(640, 480),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)).build();
        ImageAnalysis analysis = new ImageAnalysis.Builder().setTargetRotation(rotation)
                .setResolutionSelector(resolution)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build();
        analysis.setAnalyzer(analysisExecutor, image -> analyze(image, mirror, request));
        ImageCapture still = new ImageCapture.Builder().setTargetRotation(rotation)
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build();
        provider.unbindAll();
        provider.bindToLifecycle(owner, selector(), preview, analysis, still);
        capture = still;
    }

    private void analyze(ImageProxy image, boolean mirror, int request) {
        try (image) {
            long now = SystemClock.elapsedRealtime();
            if (request != generation || !link.wantsFrame() || now - lastFrame < 66) return;
            lastFrame = now;
            Bitmap source = image.toBitmap();
            try {
                byte[] jpeg = PreviewJpeg.encode(source, source.getWidth(), source.getHeight(),
                        image.getImageInfo().getRotationDegrees(), mirror, false);
                if (jpeg != null) main.execute(() -> {
                    if (request == generation) link.offerFrame(jpeg);
                });
            } finally {
                source.recycle();
            }
        } catch (RuntimeException e) {
            Log.w("SelfieCamera", "Cannot encode preview frame", e);
        }
    }

    void takePhoto(Consumer<Boolean> result) {
        if (capture == null || takingPhoto) {
            result.accept(false);
            return;
        }
        takingPhoto = true;
        String time = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.ROOT).format(new Date());
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, "Passport_" + time + ".jpg");
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        values.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/AI Passport");
        ImageCapture.Metadata metadata = new ImageCapture.Metadata();
        metadata.setReversedHorizontal(front);
        ImageCapture.OutputFileOptions options = new ImageCapture.OutputFileOptions.Builder(
                context.getContentResolver(), MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                .setMetadata(metadata).build();
        capture.takePicture(options, main, new ImageCapture.OnImageSavedCallback() {
            @Override public void onImageSaved(ImageCapture.OutputFileResults saved) {
                takingPhoto = false;
                result.accept(true);
            }

            @Override public void onError(ImageCaptureException exception) {
                takingPhoto = false;
                Log.w("SelfieCamera", "Cannot save photo", exception);
                result.accept(false);
            }
        });
    }

    void stop() {
        generation++;
        capture = null;
        if (provider != null) provider.unbindAll();
    }

    void destroy() {
        stop();
        analysisExecutor.shutdown();
    }
}
