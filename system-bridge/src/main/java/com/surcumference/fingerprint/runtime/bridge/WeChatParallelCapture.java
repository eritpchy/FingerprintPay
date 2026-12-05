package com.surcumference.fingerprint.runtime.bridge;

import android.os.Build;

public final class WeChatParallelCapture {
    static final String PACKAGE = "com.tencent.mm";

    private WeChatParallelCapture() { }

    public static boolean supports(String pkg) {
        return Build.VERSION.SDK_INT >= 26 && PACKAGE.equals(pkg);
    }
}
