package com.surcumference.fingerprint.runtime.bridge;

public final class AlipayWindow {
    private AlipayWindow() { }
    public static boolean matches(String pkg, String activity) {
        if (activity != null && pkg != null && activity.startsWith(pkg + "/")) activity = activity.substring(pkg.length() + 1);
        return PaymentApplications.alipay(pkg) && activity != null && activity.startsWith("com.alipay.")
                && (activity.endsWith(".MspContainerActivity") || activity.endsWith(".MspUniRenderActivity") || activity.endsWith(".FlyBirdWindowActivity")
                    || activity.endsWith(".PayPwdDialogActivity") || activity.endsWith(".PayPwdHalfActivity")
                    || activity.endsWith(".PayPwdActivity"));
    }
}
