package io.aipassport.selfie;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayDeque;
import java.util.function.Consumer;

public final class StockCameraShutterService extends AccessibilityService {
    private static StockCameraShutterService connected;
    private static final int MAX_NODES = 256;

    static boolean isAvailable() {
        return connected != null;
    }

    static boolean isCameraActive(String packageName) {
        return connected != null && connected.cameraRoot(packageName) != null;
    }

    static void fire(String packageName, Consumer<Boolean> result) {
        if (connected == null) result.accept(false);
        else connected.clickShutter(packageName, result);
    }

    @Override protected void onServiceConnected() {
        connected = this;
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {}

    @Override public void onInterrupt() {}

    @Override public boolean onUnbind(Intent intent) {
        if (connected == this) connected = null;
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        if (connected == this) connected = null;
        super.onDestroy();
    }

    private AccessibilityNodeInfo cameraRoot(String packageName) {
        AccessibilityNodeInfo root = Build.VERSION.SDK_INT >= 33
                ? getRootInActiveWindow(0) : getRootInActiveWindow();
        if (root == null || !root.isVisibleToUser() || !packageName.contentEquals(
                root.getPackageName() == null ? "" : root.getPackageName())) return null;
        return root;
    }

    private void clickShutter(String packageName, Consumer<Boolean> result) {
        AccessibilityNodeInfo root = cameraRoot(packageName);
        if (root == null) {
            result.accept(false);
            return;
        }
        AccessibilityNodeInfo shutter = findShutter(root, packageName);
        if (shutter == null || !shutter.refresh() || !shutter.isEnabled() || !shutter.isVisibleToUser()) {
            result.accept(false);
            return;
        }
        if (shutter.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            result.accept(true);
            return;
        }
        Rect bounds = new Rect();
        shutter.getBoundsInScreen(bounds);
        AccessibilityNodeInfo active = cameraRoot(packageName);
        if (bounds.isEmpty() || active == null || active.getWindowId() != shutter.getWindowId()) {
            result.accept(false);
            return;
        }
        Path path = new Path();
        path.moveTo(bounds.exactCenterX(), bounds.exactCenterY());
        var gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, 50)).build();
        if (!dispatchGesture(gesture, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription description) {
                result.accept(true);
            }

            @Override public void onCancelled(GestureDescription description) {
                result.accept(false);
            }
        }, null)) result.accept(false);
    }

    private AccessibilityNodeInfo findShutter(AccessibilityNodeInfo root, String packageName) {
        ArrayDeque<AccessibilityNodeInfo> nodes = new ArrayDeque<>();
        nodes.add(root);
        AccessibilityNodeInfo best = null;
        int bestScore = 0;
        boolean ambiguous = false;
        for (int visited = 0; visited < MAX_NODES && !nodes.isEmpty(); visited++) {
            AccessibilityNodeInfo node = nodes.remove();
            if (!node.isVisibleToUser() || !packageName.contentEquals(
                    node.getPackageName() == null ? "" : node.getPackageName())) continue;
            for (int i = 0; i < node.getChildCount() && nodes.size() + visited < MAX_NODES; i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) nodes.add(child);
            }
            if (!node.isEnabled() || !node.isClickable() || node.isSelected()) continue;
            int score = StockShutterMatch.score(node.getViewIdResourceName(), node.getContentDescription(),
                    node.getText(), node.getClassName());
            if (score > bestScore) {
                best = node;
                bestScore = score;
                ambiguous = false;
            } else if (score != 0 && score == bestScore) {
                ambiguous = true;
            }
        }
        return ambiguous ? null : best;
    }
}
