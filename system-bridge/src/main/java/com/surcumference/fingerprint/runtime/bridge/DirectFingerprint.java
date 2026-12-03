package com.surcumference.fingerprint.runtime.bridge;

import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.IInterface;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

final class DirectFingerprint implements AutoCloseable {
    interface Result { void completed(boolean success, int error); void rejected(); }
    private final Object service;
    private final Method legacyAuthenticate;
    private final Class<?> receiver;
    private final Object legacyService;
    private final String[] legacyClients;
    private final IBinder token = new Binder();
    private long requestId = -1;
    private volatile boolean started;
    private String opPackageName = "android";

    DirectFingerprint() throws ReflectiveOperationException {
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "fingerprint");
        if (binder == null) throw new IllegalStateException("Fingerprint service unavailable");
        service = Class.forName("android.hardware.fingerprint.IFingerprintService$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, binder);
        receiver = Class.forName("android.hardware.fingerprint.IFingerprintServiceReceiver");
        if (RuntimeProtocol.supportsSystemFingerprintPrompt()) {
            legacyAuthenticate = null;
            legacyService = null;
            legacyClients = new String[0];
            return;
        }
        int sdk = Build.VERSION.SDK_INT;
        Class<?> fingerprint = Class.forName("android.hardware.fingerprint.Fingerprint");
        if (sdk <= 24) {
            receiver.getMethod("onAuthenticationSucceeded", long.class, fingerprint);
            fingerprint.getMethod("getGroupId");
        } else if (sdk == 30) {
            receiver.getMethod("onAuthenticationSucceeded", long.class, fingerprint, int.class, boolean.class);
        } else {
            receiver.getMethod("onAuthenticationSucceeded", long.class, fingerprint, int.class);
        }
        if (sdk == 28) {
            legacyAuthenticate = service.getClass().getMethod("authenticate", IBinder.class, long.class,
                    int.class, receiver, int.class, String.class, android.os.Bundle.class,
                    Class.forName("android.hardware.biometrics.IBiometricPromptReceiver"));
        } else {
            legacyAuthenticate = service.getClass().getMethod("authenticate", IBinder.class, long.class,
                    int.class, receiver, int.class, String.class);
        }
        legacyAuthenticate.setAccessible(true);
        service.getClass().getMethod("cancelAuthentication", IBinder.class, String.class);
        legacyService = sdk < 26 ? Reflection.field(service, "this$0") : null;
        legacyClients = sdk == 23 ? new String[]{"mAuthClient", "mEnrollClient", "mRemoveClient"}
                : sdk < 26 ? new String[]{"mCurrentClient", "mPendingClient"} : new String[0];
        if (legacyService != null) {
            for (String client : legacyClients) Reflection.field(legacyService, client);
        } else service.getClass().getMethod("isClientActive");
        Object hasHardware = sdk == 30
                ? Reflection.call(service, "isHardwareDetected", new Class<?>[]{String.class}, "android")
                : Reflection.call(service, "isHardwareDetected", new Class<?>[]{long.class, String.class}, 0L, "android");
        if (!Boolean.TRUE.equals(hasHardware)) throw new IllegalStateException("Fingerprint hardware unavailable");
    }

    private boolean legacyClientActive() throws ReflectiveOperationException {
        if (legacyService == null) return Boolean.TRUE.equals(Reflection.call(service, "isClientActive"));
        for (String client : legacyClients) if (Reflection.field(legacyService, client) != null) return true;
        return false;
    }

    private boolean authenticatedUser(Object[] args, int user) throws ReflectiveOperationException {
        if (legacyAuthenticate != null && Build.VERSION.SDK_INT <= 24)
            return args.length == 2 && args[1] != null && Integer.valueOf(user).equals(Reflection.call(args[1], "getGroupId"));
        if (legacyAuthenticate != null && Build.VERSION.SDK_INT < 30)
            return args.length == 3 && Integer.valueOf(user).equals(args[2]);
        return args.length >= 3 && Boolean.TRUE.equals(args[args.length - 1])
                && Integer.valueOf(user).equals(args[args.length - 2]);
    }

    void authenticate(long operation, int user, int sensor, String packageName, Result result) throws Exception {
        if (packageName == null || packageName.isEmpty()) throw new IllegalArgumentException("Authentication package required");
        // Android 11 discards a successful result unless opPackageName matches the top activity
        // (AuthenticationClient.onAuthenticated background-auth guard, b/159249069); older releases lack
        // that guard, so the legacy path kept using "android" there.
        opPackageName = legacyAuthenticate == null || Build.VERSION.SDK_INT >= 30 ? packageName : "android";
        Binder callbackBinder = new Binder();
        Object callback = Proxy.newProxyInstance(receiver.getClassLoader(), new Class<?>[]{receiver}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "asBinder": return callbackBinder;
                case "hashCode": return System.identityHashCode(proxy);
                case "equals": return proxy == args[0];
                case "toString": return "FingerprintPayDirectReceiver";
                case "onAuthenticationSucceeded":
                    boolean matched;
                    try { matched = authenticatedUser(args, user); }
                    catch (ReflectiveOperationException unavailable) { matched = false; }
                    result.completed(matched, 1);
                    break;
                case "onError": result.completed(false, ((Number) args[legacyAuthenticate == null ? args.length - 2 : 1]).intValue()); break;
                case "onAuthenticationFailed": result.rejected(); break;
                case "onAcquired": case "onUdfpsPointerDown": case "onUdfpsPointerUp": case "onUdfpsOverlayShown": break;
                default: result.completed(false, 1);
            }
            return null;
        });
        callbackBinder.attachInterface((IInterface) callback, receiver.getName());
        Object id;
        // The service receives the existing keystore operation without moving crypto into system_server.
        if (legacyAuthenticate != null) {
            if (legacyClientActive()) throw new IllegalStateException("Fingerprint service busy");
            id = Build.VERSION.SDK_INT == 28
                    ? legacyAuthenticate.invoke(service, token, operation, user, callback, 0, opPackageName, null, null)
                    : legacyAuthenticate.invoke(service, token, operation, user, callback, 0, opPackageName);
        } else if (Build.VERSION.SDK_INT >= 34) {
            Class<?> builder = Class.forName("android.hardware.fingerprint.FingerprintAuthenticateOptions$Builder");
            Object options = builder.getConstructor().newInstance();
            Reflection.call(options, "setUserId", new Class<?>[]{int.class}, user);
            Reflection.call(options, "setSensorId", new Class<?>[]{int.class}, sensor);
            Reflection.call(options, "setOpPackageName", new Class<?>[]{String.class}, packageName);
            Object built = Reflection.call(options, "build");
            id = Reflection.call(service, "authenticate", new Class<?>[]{IBinder.class, long.class, receiver, built.getClass()}, token, operation, callback, built);
        } else {
            Method method = null;
            for (Method candidate : service.getClass().getMethods()) if (candidate.getName().equals("authenticate")) {
                Class<?>[] types = candidate.getParameterTypes();
                if ((types.length == 6 || types.length == 7 || types.length == 8) && types[0] == IBinder.class && types[1] == long.class
                        && types[2] == int.class && types[3] == int.class && types[4] == receiver && types[5] == String.class) {
                    method = candidate; break;
                }
            }
            if (method == null) throw new NoSuchMethodException("Unsupported fingerprint authentication interface");
            method.setAccessible(true);
            id = method.getParameterTypes().length == 6 ? method.invoke(service, token, operation, sensor, user, callback, packageName)
                    : method.getParameterTypes().length == 7 ? method.invoke(service, token, operation, sensor, user, callback, packageName, false)
                    : method.invoke(service, token, operation, sensor, user, callback, packageName, null, false);
        }
        requestId = id instanceof Number ? ((Number) id).longValue() : -1;
        if (id instanceof Number && requestId <= 0) throw new IllegalStateException("Fingerprint request unavailable");
        started = true;
    }

    boolean authenticating() { return started; }

    @Override public void close() {
        if (!started) return;
        started = false;
        try {
            if (android.os.Build.VERSION.SDK_INT <= 31)
                Reflection.call(service, "cancelAuthentication", new Class<?>[]{IBinder.class, String.class}, token, opPackageName);
            else if (android.os.Build.VERSION.SDK_INT == 32)
                Reflection.call(service, "cancelAuthentication", new Class<?>[]{IBinder.class, String.class, long.class}, token, opPackageName, requestId);
            else Reflection.call(service, "cancelAuthentication", new Class<?>[]{IBinder.class, String.class, String.class, long.class}, token, opPackageName, null, requestId);
        } catch (Exception failure) { SystemBootstrap.reportUnavailable("fingerprint-cancel", failure); }
    }
}
