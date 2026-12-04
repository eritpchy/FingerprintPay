package com.surcumference.fingerprint.runtime.bridge;

import android.content.ComponentName;
import android.content.pm.ActivityInfo;
import java.lang.ref.WeakReference;
import java.util.List;

final class JdWindow {
    private static final String PACKAGE = "com.jingdong.app.mall";
    private static final String VERIFICATION = "com.jdpay.verification.ContainerActivity";
    private static final String COUNTER = "com.wangyin.payment.jdpaysdk.counter.ui.pay.CounterActivity";

    private JdWindow() { }

    static boolean verification(String pkg, String activity) {
        return PACKAGE.equals(pkg) && (VERIFICATION.equals(activity) || (pkg + "/" + VERIFICATION).equals(activity));
    }

    static boolean paymentContext(Object record, Object window, Object task, int uid) {
        if (task == null) return false;
        try {
            if (record == null && android.os.Build.VERSION.SDK_INT < 30) return legacyPaymentContext(window, task, uid);
            if (record == null) return false;
            Object previous = Reflection.call(task, "getActivityBelow", new Class<?>[]{record.getClass()}, record);
            return activityIs(previous, COUNTER, uid);
        } catch (ReflectiveOperationException | RuntimeException unavailable) { return false; }
    }

    private static boolean legacyPaymentContext(Object window, Object task, int uid) throws ReflectiveOperationException {
        // The caller holds the WMS lock. Read the adjacent server-owned window tokens without calling into AMS.
        Object current = Reflection.field(window, "mAppToken");
        if (current == null) return false;
        Object children;
        try { children = Reflection.field(task, "mChildren"); }
        catch (NoSuchFieldException legacy) { children = Reflection.field(task, "mAppTokens"); }
        if (!(children instanceof List)) return false;
        List<?> activities = (List<?>) children;
        int index = activities.indexOf(current);
        if (index < 1) return false;
        Object previous = activities.get(index - 1);
        return activityIs(activityRecord(current), VERIFICATION, uid) && activityIs(activityRecord(previous), COUNTER, uid);
    }

    private static Object activityRecord(Object windowToken) throws ReflectiveOperationException {
        if (windowToken == null) return null;
        try { return Reflection.field(windowToken, "mActivityRecord"); }
        catch (NoSuchFieldException legacy) {
            Object token = Reflection.field(windowToken, "appToken");
            if (token == null || !"com.android.server.am.ActivityRecord$Token".equals(token.getClass().getName())) return null;
            Object activity = Reflection.field(token, "weakActivity");
            return activity instanceof WeakReference ? ((WeakReference<?>) activity).get() : null;
        }
    }

    private static boolean activityIs(Object record, String expectedClass, int uid) throws ReflectiveOperationException {
        if (record == null) return false;
        Object component;
        try { component = Reflection.field(record, "mActivityComponent"); }
        catch (NoSuchFieldException legacy) { component = Reflection.field(record, "realActivity"); }
        Object info = Reflection.field(record, "info");
        if (!(component instanceof ComponentName) || !(info instanceof ActivityInfo)) return false;
        ComponentName name = (ComponentName) component;
        ActivityInfo activity = (ActivityInfo) info;
        return activity.applicationInfo != null && activity.applicationInfo.uid == uid
                && PACKAGE.equals(name.getPackageName()) && expectedClass.equals(name.getClassName());
    }
}
