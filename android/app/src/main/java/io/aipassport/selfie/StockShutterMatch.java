package io.aipassport.selfie;

import java.util.Locale;
import java.util.Set;

final class StockShutterMatch {
    private static final Set<String> SHUTTER_IDS = Set.of("shutter", "shutter_button",
            "btn_shutter", "camera_shutter_button", "photo_shutter_button",
            "shutter_button_inner", "take_picture_button", "take_photo_button");
    private static final Set<String> SHUTTER_LABELS = Set.of("shutter", "take photo", "take a photo",
            "take picture", "take a picture", "capture photo", "photo shutter",
            "拍照", "拍照按钮", "拍照快门", "拍摄照片", "快门", "快门按钮", "拍攝照片", "拍照按鈕", "快門");

    private StockShutterMatch() {}

    static int score(String viewId, CharSequence description, CharSequence text, CharSequence className) {
        String label = normalized(description);
        String caption = normalized(text);
        if (videoControl(label) || videoControl(caption)) return 0;
        String id = viewId == null ? "" : viewId.substring(viewId.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        boolean shutterId = SHUTTER_IDS.contains(id);
        if (shutterId) return SHUTTER_LABELS.contains(label) ? 3 : 2;
        String type = normalized(className);
        boolean button = type.endsWith("button") || type.endsWith("imageview");
        if (id.contains("mode") || id.contains("switch") || id.contains("tab")) return 0;
        return button && SHUTTER_LABELS.contains(label) ? 1 : 0;
    }

    private static String normalized(CharSequence label) {
        if (label == null) return "";
        String value = label.toString().trim().toLowerCase(Locale.ROOT);
        if (value.endsWith(".") || value.endsWith("。")) return value.substring(0, value.length() - 1);
        return value;
    }

    private static boolean videoControl(String label) {
        return label.contains("record") || label.contains("video") || label.contains("录制")
                || label.contains("录像") || label.contains("錄製") || label.contains("錄影");
    }
}
