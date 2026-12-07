package com.surcumference.fingerprint.runtime.bridge;

import android.os.Build;
import com.surcumference.fingerprint.bridge.BuildConfig;

public final class CapturePolicy {
    private CapturePolicy() { }

    public static boolean nativeEnabled(String pkg) {
        return BuildConfig.CAPTURE_NATIVE && !wechatAutofillOnly(pkg);
    }

    public static boolean autofillEnabled(String pkg) {
        return BuildConfig.CAPTURE_AUTOFILL && WeChatParallelCapture.supports(pkg);
    }

    public static boolean accessibilityEnabled(String pkg, int display) {
        return BuildConfig.CAPTURE_ACCESSIBILITY && Build.VERSION.SDK_INT >= 24
                && display == 0 && !wechatAutofillOnly(pkg);
    }

    public static boolean cachedEnabled(String pkg, int display) {
        return BuildConfig.CAPTURE_CACHED && display == 0 && !wechatAutofillOnly(pkg);
    }

    public static boolean wechatAutofillOnly(String pkg) {
        return BuildConfig.WECHAT_AUTOFILL_ONLY && WeChatParallelCapture.PACKAGE.equals(pkg);
    }

    public static String buildMode() {
        return "native=" + BuildConfig.CAPTURE_NATIVE + " autofill=" + BuildConfig.CAPTURE_AUTOFILL
                + " accessibility=" + BuildConfig.CAPTURE_ACCESSIBILITY + " cached=" + BuildConfig.CAPTURE_CACHED;
    }
}
