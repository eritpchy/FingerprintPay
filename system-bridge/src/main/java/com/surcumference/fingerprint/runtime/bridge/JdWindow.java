package com.surcumference.fingerprint.runtime.bridge;

import android.content.ComponentName;
import android.content.pm.ActivityInfo;

final class JdWindow {
    private JdWindow() { }

    static boolean verification(String pkg, String activity) {
        return "com.jingdong.app.mall".equals(pkg)
                && ("com.jdpay.verification.ContainerActivity".equals(activity)
                    || (pkg + "/com.jdpay.verification.ContainerActivity").equals(activity));
    }

    static boolean paymentContext(Object record, Object task, int uid) {
        if (record == null || task == null) return false;
        try {
            Object previous = Reflection.call(task, "getActivityBelow", new Class<?>[]{record.getClass()}, record);
            if (previous == null) return false;
            Object component = Reflection.field(previous, "mActivityComponent");
            Object info = Reflection.field(previous, "info");
            if (!(component instanceof ComponentName) || !(info instanceof ActivityInfo)) return false;
            ComponentName name = (ComponentName) component;
            ActivityInfo activity = (ActivityInfo) info;
            return activity.applicationInfo != null && activity.applicationInfo.uid == uid
                    && "com.jingdong.app.mall".equals(name.getPackageName())
                    && "com.wangyin.payment.jdpaysdk.counter.ui.pay.CounterActivity".equals(name.getClassName());
        } catch (ReflectiveOperationException | RuntimeException unavailable) { return false; }
    }
}
