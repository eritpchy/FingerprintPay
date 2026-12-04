package com.surcumference.fingerprint.runtime.bridge;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;

public final class WeChatParallelCapture {
    static final String PACKAGE = "com.tencent.mm";
    static final String ACTIVITY = PACKAGE + ".framework.app.UIPageFragmentActivity";
    public static final long VERSION = 3220;

    private WeChatParallelCapture() { }

    public static boolean supports(Context context, String pkg, String activity, int uid) {
        if (Build.VERSION.SDK_INT < 26 || uid < 10000 || uid >= 100000 || !PACKAGE.equals(pkg)
                || !ACTIVITY.equals(activity) && !(PACKAGE + "/" + ACTIVITY).equals(activity)
                        && !(PACKAGE + "/" + ACTIVITY.substring(PACKAGE.length())).equals(activity)) return false;
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(PACKAGE, 0);
            ApplicationInfo app = info.applicationInfo;
            long version = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
            return version == VERSION && app != null && app.uid == uid
                    && (app.flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0;
        } catch (PackageManager.NameNotFoundException unavailable) {
            return false;
        }
    }
}
