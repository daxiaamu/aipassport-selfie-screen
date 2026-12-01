package io.aipassport.selfie;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.provider.MediaStore;

record StockCameraTarget(ComponentName component, String label) {
    static StockCameraTarget find(Context context) {
        PackageManager packages = context.getPackageManager();
        Intent query = new Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA);
        int flags = PackageManager.MATCH_DEFAULT_ONLY | PackageManager.MATCH_SYSTEM_ONLY;
        var candidates = packages.queryIntentActivities(query, flags);
        if (candidates.isEmpty()) return null;
        ResolveInfo preferred = packages.resolveActivity(query, flags);
        for (ResolveInfo camera : candidates) {
            if (preferred != null && camera.activityInfo.packageName.equals(preferred.activityInfo.packageName)
                    && camera.activityInfo.name.equals(preferred.activityInfo.name)) {
                return of(camera, packages);
            }
        }
        return of(candidates.get(0), packages);
    }

    private static StockCameraTarget of(ResolveInfo camera, PackageManager packages) {
        var info = camera.activityInfo;
        return new StockCameraTarget(new ComponentName(info.packageName, info.name),
                info.applicationInfo.loadLabel(packages).toString());
    }

    String packageName() {
        return component.getPackageName();
    }

    Intent openIntent() {
        return new Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
                .setComponent(component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }
}
