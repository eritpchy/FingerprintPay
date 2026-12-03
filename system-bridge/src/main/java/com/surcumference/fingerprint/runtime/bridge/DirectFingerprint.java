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
        if (Build.VERSION.SDK_INT < 28) {
            receiver.getMethod("onAuthenticationSucceeded", long.class, Class.forName("android.hardware.fingerprint.Fingerprint"), int.class);
            legacyAuthenticate = service.getClass().getMethod("authenticate", IBinder.class, long.class,
                    int.class, receiver, int.class, String.class);
            legacyAuthenticate.setAccessible(true);
            service.getClass().getMethod("cancelAuthentication", IBinder.class, String.class);
            service.getClass().getMethod("isClientActive");
            if (!Boolean.TRUE.equals(Reflection.call(service, "isHardwareDetected",
                    new Class<?>[]{long.class, String.class}, 0L, "android")))
                throw new IllegalStateException("Fingerprint hardware unavailable");
        } else legacyAuthenticate = null;
    }

    void authenticate(long operation, int user, int sensor, String packageName, Result result) throws Exception {
        if (packageName == null || packageName.isEmpty()) throw new IllegalArgumentException("Authentication package required");
        opPackageName = legacyAuthenticate == null ? packageName : "android";
        Binder callbackBinder = new Binder();
        Object callback = Proxy.newProxyInstance(receiver.getClassLoader(), new Class<?>[]{receiver}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "asBinder": return callbackBinder;
                case "hashCode": return System.identityHashCode(proxy);
                case "equals": return proxy == args[0];
                case "toString": return "FingerprintPayDirectReceiver";
                case "onAuthenticationSucceeded":
                    if (legacyAuthenticate != null) {
                        result.completed(args.length == 3 && args[2] instanceof Integer && (Integer) args[2] == user, 1);
                    } else {
                        boolean strong = args[args.length - 1] instanceof Boolean && (Boolean) args[args.length - 1];
                        result.completed(strong && ((Number) args[args.length - 2]).intValue() == user, 1);
                    }
                    break;
                case "onError": result.completed(false, ((Number) args[args.length - 2]).intValue()); break;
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
            if (Boolean.TRUE.equals(Reflection.call(service, "isClientActive")))
                throw new IllegalStateException("Fingerprint service busy");
            id = legacyAuthenticate.invoke(service, token, operation, user, callback, 0, opPackageName);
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
