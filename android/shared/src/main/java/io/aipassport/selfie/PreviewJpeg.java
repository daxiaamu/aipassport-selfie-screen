package io.aipassport.selfie;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;

import java.io.ByteArrayOutputStream;

final class PreviewJpeg {
    private PreviewJpeg() {}

    static byte[] encode(Bitmap source, int width, int height, int rotation, boolean mirror, boolean fit) {
        Bitmap output = Bitmap.createBitmap(Wire.WIDTH, Wire.HEIGHT, Bitmap.Config.ARGB_8888);
        try {
            boolean sideways = rotation == 90 || rotation == 270;
            float scaleX = (float) Wire.WIDTH / (sideways ? height : width);
            float scaleY = (float) Wire.HEIGHT / (sideways ? width : height);
            float scale = fit ? Math.min(scaleX, scaleY) : Math.max(scaleX, scaleY);
            Canvas canvas = new Canvas(output);
            canvas.drawColor(Color.BLACK);
            canvas.translate(Wire.WIDTH / 2f, Wire.HEIGHT / 2f);
            canvas.scale(mirror ? -scale : scale, scale);
            canvas.rotate(rotation);
            canvas.drawBitmap(source, new Rect(0, 0, width, height),
                    new RectF(-width / 2f, -height / 2f, width / 2f, height / 2f),
                    new Paint(Paint.FILTER_BITMAP_FLAG));
            return compress(output);
        } finally {
            output.recycle();
        }
    }

    static byte[] encodeContent(Bitmap source) {
        float scale = (float) Wire.HEIGHT / Math.max(source.getWidth(), source.getHeight());
        int width = Math.max(1, Math.round(source.getWidth() * scale));
        int height = Math.max(1, Math.round(source.getHeight() * scale));
        Bitmap scaled = Bitmap.createScaledBitmap(source, width, height, true);
        try {
            return compress(scaled);
        } finally {
            if (scaled != source) scaled.recycle();
        }
    }

    private static byte[] compress(Bitmap bitmap) {
        ByteArrayOutputStream encoded = new ByteArrayOutputStream(4096);
        for (int quality = 72; quality >= 22; quality -= 10) {
            encoded.reset();
            if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, encoded)
                    && encoded.size() <= Wire.MAX_JPEG) return encoded.toByteArray();
        }
        return null;
    }
}
