package com.surcumference.fingerprint.runtime.bridge;

public final class RuntimeProtocol {
    public static boolean supportsSystemFingerprintPrompt() {
        return android.os.Build.VERSION.SDK_INT >= 31;
    }

    public static final String BRIDGE = "com.surcumference.fingerprint.runtime.bridge.v1";
    public static final String WORKER = "com.surcumference.fingerprint.runtime.worker.v1";
    public static final int VERSION = 15, ZYGISK = 1, XPOSED = 2;
    public static final int PROMPT_DIALOG = 0, PROMPT_HIDDEN = 1, PROMPT_SYSTEM = 2, PROMPT_UNDER_DISPLAY = 3;
    public static final int CONNECT = 1, WINDOW = 2, STATE = 3, AUTH_RESULT = 4, CANCELED = 5, WINDOW_CLOSED = 6, DISCONNECTED = 7;
    public static final int AUTH_INPUT_NOT_READY = -1;
    public static final int HELLO = 1, STATUS = 2, AUTHENTICATE = 3, CANCEL_AUTH = 4,
            CAPTURE = 5, PROTECT = 6, TAP = 7, RELEASE = 8, ENABLED = 9, BEGIN_INPUT = 10, CONNECT_USER = 11, END_EPISODE = 12, CHARACTER = 13, CONFIRM = 14, LEGACY_PROMPT = 15;
    public static final int STARTING = 0, ACTIVE = 1, CONFLICT = 2, UNSUPPORTED = 3, FAILED = 4;
    public static final int WECHAT_AUTOFILL = 16, PARALLEL_NATIVE_CAPTURE = 17, ACCESSIBILITY_CAPTURE = 18;
    public static final int CACHED_CAPTURE = 19, CANCEL_CAPTURE_RACE = 20;
    public static final String CAPTURE_RETRY = "captureRetry";
    public static final String CONTROLS_WITHDRAWN = "controlsWithdrawn";
    public static final String SELECTING_PAYMENT_METHOD = "selectingPaymentMethod";
    static android.os.Bundle capturePending(String reason) {
        android.os.Bundle result = new android.os.Bundle();
        result.putString(CAPTURE_RETRY, reason);
        return result;
    }
    public static final String APK = "com.surcumference.fingerprintpay";
    public static final String SERVICE = "com.surcumference.fingerprint.runtime.worker.RuntimeService";
    public static final String REGISTER = "com.surcumference.fingerprint.runtime.REGISTER";
    private RuntimeProtocol() { }
}
