package io.aipassport.selfie;

public final class StockShutterMatchTest {
    private static void expect(int actual, int expected) {
        if (actual != expected) throw new AssertionError("Expected " + expected + ", got " + actual);
    }

    public static void main(String[] args) {
        expect(StockShutterMatch.score("camera:id/shutter_button", "Shutter", null, "ImageView"), 3);
        expect(StockShutterMatch.score("camera:id/btn_shutter", null, null, "View"), 2);
        expect(StockShutterMatch.score(null, " 拍摄照片。", null, "android.widget.ImageButton"), 1);
        expect(StockShutterMatch.score("camera:id/recording_mode", "拍照", null, "Button"), 0);
        expect(StockShutterMatch.score("camera:id/shutter_button", "Start recording", null, "ImageButton"), 0);
        expect(StockShutterMatch.score("camera:id/shutter_button", null, "停止錄影", "ImageButton"), 0);
        expect(StockShutterMatch.score(null, null, "拍照", "TextView"), 0);
        expect(StockShutterMatch.score("camera:id/switch_camera", "切换相机", null, "ImageButton"), 0);
        System.out.println("PASS: system camera shutter IDs, labels, and video and mode exclusions");
    }
}
