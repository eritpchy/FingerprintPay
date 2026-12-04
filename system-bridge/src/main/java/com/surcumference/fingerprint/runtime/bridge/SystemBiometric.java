package com.surcumference.fingerprint.runtime.bridge;

import android.app.KeyguardManager;
import android.content.Context;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.IInterface;
import android.os.SystemClock;
import android.util.Pair;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

public final class SystemBiometric {
    public interface Result {
        void completed(boolean authenticated, int error);
        default void promptBounds(android.graphics.Rect bounds) { }
    }
    private final Object service;
    private final boolean fingerprintOnly;
    private final Context context;
    private final Handler handler;
    private final Class<?> promptType, receiverType, preAuthType;
    private final Method preAuthenticate;
    private final String sessionField;
    private final boolean preAuthUser, requestIds;
    private volatile Request active, finishing;
    private volatile long finishingUntil;

    private final class Request implements IBinder.DeathRecipient {
        final IBinder owner, token = new Binder();
        final int user;
        final long operation, deadline = SystemClock.elapsedRealtime() + 60000;
        final String title;
        String packageName = "android";
        final int presentation, display;
        final Result result;
        volatile DirectFingerprint direct;
        volatile FingerprintDialog dialog;
        Runnable sensorChanged;
        volatile android.graphics.Rect sensor;
        long id = -1;
        Object serviceSession;
        Request(IBinder owner, int user, long operation, String title, int presentation, int display, Result result) {
            this.owner = owner; this.user = user; this.operation = operation; this.title = title; this.result = result;
            this.presentation = presentation; this.display = display;
        }
        final Runnable expiry = () -> finish(this, false, 3);
        @Override public void binderDied() { handler.post(() -> finish(this, false, 5)); }
    }

    static final class MissingServiceException extends IllegalStateException {
        MissingServiceException() { super("Local biometric service unavailable"); }
    }

    public SystemBiometric(Context context) throws ReflectiveOperationException {
        if (android.os.Process.myUid() != 1000) throw new SecurityException("System process required");
        this.context = context;
        com.surcumference.fingerprint.sensor.SensorLocation.underDisplay(context);
        Method getService = Class.forName("android.os.ServiceManager").getMethod("getService", String.class);
        fingerprintOnly = !RuntimeProtocol.supportsSystemFingerprintPrompt();
        if (fingerprintOnly) {
            Object fingerprint = getService.invoke(null, "fingerprint");
            if (fingerprint == null) throw new MissingServiceException();
            String localService = android.os.Build.VERSION.SDK_INT >= 29
                    ? "com.android.server.biometrics.fingerprint.FingerprintService$"
                    : "com.android.server.fingerprint.FingerprintService$";
            if (!fingerprint.getClass().getName().startsWith(localService))
                throw new IllegalStateException("Local fingerprint service unavailable");
            service = Reflection.field(fingerprint, "this$0");
            handler = (Handler) Reflection.field(service, "mHandler");
            new DirectFingerprint();
            promptType = receiverType = preAuthType = null;
            preAuthenticate = null;
            sessionField = null;
            preAuthUser = requestIds = false;
            return;
        }
        Object binder = getService.invoke(null, "biometric");
        if (binder == null) throw new MissingServiceException();
        if (!binder.getClass().getName().startsWith("com.android.server.biometrics.BiometricService$"))
            throw new IllegalStateException("Local biometric service unavailable");
        service = Reflection.field(binder, "this$0");
        handler = (Handler) Reflection.field(service, "mHandler");
        try {
            android.view.Display display = com.surcumference.fingerprint.sensor.SensorLocation.display(context);
            for (Object sensor : (List<?>) Reflection.field(service, "mSensors"))
                if (((Number) Reflection.field(sensor, "modality")).intValue() == 2)
                    com.surcumference.fingerprint.sensor.SensorLocation.cached(context, display,
                            ((Number) Reflection.field(sensor, "id")).intValue(), null);
        } catch (ReflectiveOperationException | RuntimeException unavailable) { }
        String field;
        try { Reflection.field(service, "mAuthSession"); field = "mAuthSession"; }
        catch (NoSuchFieldException legacy) { Reflection.field(service, "mCurrentAuthSession"); field = "mCurrentAuthSession"; }
        sessionField = field;
        promptType = Class.forName("android.hardware.biometrics.PromptInfo");
        receiverType = Class.forName("android.hardware.biometrics.IBiometricServiceReceiver");
        preAuthType = Class.forName("com.android.server.biometrics.PreAuthInfo", true, service.getClass().getClassLoader());
        String[] supported = {"android.app.trust.ITrustManager", "android.app.admin.DevicePolicyManager",
                "com.android.server.biometrics.BiometricService$SettingObserver", "java.util.List", "int",
                "android.hardware.biometrics.PromptInfo", "java.lang.String", "boolean", "android.content.Context",
                "com.android.server.biometrics.BiometricCameraManager", "android.os.UserManager",
                "com.android.server.companion.virtual.VirtualDeviceManagerInternal"};
        Method found = null;
        factory:
        for (Method method : preAuthType.getDeclaredMethods()) {
            if (!method.getName().equals("create") || method.getReturnType() != preAuthType
                    || !java.lang.reflect.Modifier.isStatic(method.getModifiers())) continue;
            Class<?>[] parameters = method.getParameterTypes();
            if (parameters.length < 8 || parameters.length > supported.length) continue;
            for (int i = 0; i < parameters.length; i++) if (!parameters[i].getName().equals(supported[i]))
                continue factory;
            if (found == null || parameters.length > found.getParameterCount()) found = method;
        }
        if (found == null) throw new NoSuchMethodException("Biometric pre-authentication unavailable");
        found.setAccessible(true);
        preAuthenticate = found;
        boolean hasUser;
        try { preAuthType.getDeclaredField("userId"); hasUser = true; }
        catch (NoSuchFieldException legacy) {
            if (found.getParameterTypes().length != 8 || !"mCurrentAuthSession".equals(sessionField))
                throw new NoSuchFieldException("Unsupported biometric user binding");
            hasUser = false;
        }
        preAuthUser = hasUser;
        requestIds = usesRequestIds(service.getClass(), receiverType, promptType, preAuthType);
        if (requestIds) Reflection.field(service, "mRequestCounter");
    }

    static boolean usesRequestIds(Class<?> service, Class<?> receiver, Class<?> prompt, Class<?> preAuth)
            throws NoSuchMethodException {
        // Session field names and request identifiers changed in separate framework revisions.
        try {
            service.getDeclaredMethod("authenticateInternal", IBinder.class, long.class, long.class,
                    int.class, receiver, String.class, prompt, preAuth);
        } catch (NoSuchMethodException legacy) {
            service.getDeclaredMethod("authenticateInternal", IBinder.class, long.class, int.class,
                    receiver, String.class, prompt, preAuth);
            service.getDeclaredMethod("handleCancelAuthentication");
            return false;
        }
        service.getDeclaredMethod("handleCancelAuthentication", long.class);
        return true;
    }

    static long reserveRequestId(Object counter) throws ReflectiveOperationException {
        long id = counter instanceof java.util.concurrent.atomic.AtomicLong
                ? ((java.util.concurrent.atomic.AtomicLong) counter).incrementAndGet()
                : ((Number) Reflection.call(counter, "get")).longValue();
        if (id <= 0) throw new SecurityException("Positive biometric request identifier required");
        return id;
    }

    public synchronized void authenticate(IBinder owner, int user, long operation, String title, Result result) throws Exception {
        authenticate(owner, user, operation, title, RuntimeProtocol.PROMPT_SYSTEM, 0, result);
    }

    public synchronized void authenticate(IBinder owner, int user, long operation, String title, int presentation, int display, Result result) throws Exception {
        authenticate(owner, user, operation, title, presentation, display, "android", result);
    }

    public synchronized void authenticate(IBinder owner, int user, long operation, String title, int presentation, int display,
                                          String packageName, Result result) throws Exception {
        if (active != null || owner == null || !owner.isBinderAlive() || result == null
                || title == null || title.length() > 80 || presentation < RuntimeProtocol.PROMPT_DIALOG
                || presentation > RuntimeProtocol.PROMPT_UNDER_DISPLAY || display < 0 || packageName == null)
            throw new IllegalStateException("Biometric request unavailable");
        int profile = BiometricUserResolver.credentialOwner(context, user);
        Request request = new Request(owner, profile, operation, title, presentation(presentation), display, result);
        request.packageName = packageName;
        owner.linkToDeath(request, 0); active = request;
        if (!handler.post(() -> start(request)) || !handler.postDelayed(request.expiry, 60000)) finish(request, false, 1);
    }

    int presentation(int requested) {
        return fingerprintOnly && requested == RuntimeProtocol.PROMPT_SYSTEM ? RuntimeProtocol.PROMPT_DIALOG : requested;
    }

    public boolean supportsLegacyPrompt(String packageName) {
        if (packageName == null || packageName.length() > 128) return false;
        if (fingerprintOnly) return true;
        try {
            IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "fingerprint");
            if (binder == null || !binder.getClass().getName().startsWith(
                    "com.android.server.biometrics.sensors.fingerprint.FingerprintService$")) return false;
            Object fingerprintService = Reflection.field(binder, "this$0");
            Object wrapper = Reflection.call(fingerprintService, "getWrapper");
            Object extension = Reflection.call(wrapper, "getExtImpl");
            return Boolean.TRUE.equals(Reflection.call(extension, "skipAuthWithPrompt",
                    new Class<?>[]{String.class}, packageName));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { return false; }
    }

    private synchronized void start(Request request) {
        if (active != request) return;
        try {
            KeyguardManager keyguard = (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
            if (keyguard == null || keyguard.isKeyguardLocked() || !request.owner.isBinderAlive()
                    || SystemClock.elapsedRealtime() >= request.deadline || !fingerprintOnly && Reflection.field(service, sessionField) != null)
                throw new IllegalStateException("Biometric service busy or locked");
            int foreground = (Integer) Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null);
            if (BiometricUserResolver.credentialOwner(context, foreground) != request.user)
                throw new SecurityException("Biometric user changed");
            if (fingerprintOnly) {
                startDirect(request, -1);
                return;
            }
            List<?> sensors = (List<?>) Reflection.field(service, "mSensors");
            List<Integer> allowed = new ArrayList<>();
            for (Object sensor : sensors) if (((Number) Reflection.field(sensor, "modality")).intValue() == 2
                    && ((Number) Reflection.call(sensor, "getCurrentStrength")).intValue() == 15)
                allowed.add(((Number) Reflection.field(sensor, "id")).intValue());
            if (allowed.isEmpty()) throw new IllegalStateException("Strong fingerprint sensor unavailable");
            Object prompt = promptType.getDeclaredConstructor().newInstance();
            Reflection.call(prompt, "setTitle", new Class<?>[]{CharSequence.class}, request.title);
            Reflection.call(prompt, "setNegativeButtonText", new Class<?>[]{CharSequence.class}, "取消");
            Reflection.call(prompt, "setAuthenticators", new Class<?>[]{int.class}, 15);
            Reflection.call(prompt, "setAllowedSensorIds", new Class<?>[]{List.class}, allowed);
            Reflection.call(prompt, "setAllowBackgroundAuthentication", new Class<?>[]{boolean.class}, true);
            Reflection.call(prompt, "setConfirmationRequested", new Class<?>[]{boolean.class}, false);
            Object[] arguments = new Object[preAuthenticate.getParameterTypes().length];
            arguments[0] = Reflection.field(service, "mTrustManager");
            arguments[1] = Reflection.field(service, "mDevicePolicyManager");
            arguments[2] = Reflection.field(service, "mSettingObserver");
            arguments[3] = sensors; arguments[4] = request.user; arguments[5] = prompt;
            arguments[6] = "android"; arguments[7] = true;
            if (arguments.length > 8) arguments[8] = context;
            if (arguments.length > 9) arguments[9] = Reflection.field(service, "mBiometricCameraManager");
            if (arguments.length > 10) arguments[10] = context.getSystemService(Context.USER_SERVICE);
            if (arguments.length > 11) arguments[11] = Reflection.field(service, "mVirtualDeviceManagerInternal");
            Object preAuth = preAuthenticate.invoke(null, arguments);
            Pair<?, ?> status = (Pair<?, ?>) Reflection.call(preAuth, "getPreAuthenticateStatus");
            if (!Integer.valueOf(0).equals(status.second) || !Integer.valueOf(2).equals(status.first))
                throw new IllegalStateException("Fingerprint authentication unavailable");
            if (preAuthUser && ((Number) Reflection.field(preAuth, "userId")).intValue() != request.user)
                throw new SecurityException("Authentication profile mismatch");
            if (request.presentation != RuntimeProtocol.PROMPT_SYSTEM) {
                if (android.os.Build.VERSION.SDK_INT >= 31
                        && (request.presentation == RuntimeProtocol.PROMPT_UNDER_DISPLAY
                        || request.presentation == RuntimeProtocol.PROMPT_HIDDEN)
                        && !supportsLegacyPrompt(request.packageName))
                    throw new IllegalStateException("Direct under-display authentication unavailable");
                startDirect(request, allowed.get(0));
                return;
            }
            if (requestIds)
                request.id = reserveRequestId(Reflection.field(service, "mRequestCounter"));
            Binder callbackToken = new Binder();
            Object callback = Proxy.newProxyInstance(receiverType.getClassLoader(), new Class<?>[]{receiverType}, (proxy, method, values) -> {
                switch (method.getName()) {
                    case "asBinder": return callbackToken;
                    case "hashCode": return System.identityHashCode(proxy);
                    case "equals": return proxy == values[0];
                    case "toString": return "FingerprintPayBiometricReceiver";
                    case "onAuthenticationSucceeded": finish(request, Integer.valueOf(2).equals(values[0]), 0); break;
                    case "onError": finish(request, false, ((Number) values[1]).intValue()); break;
                    case "onDialogDismissed": finish(request, false, 5); break;
                    case "onSessionStarted":
                        if (!requestIds || !Long.valueOf(request.id).equals(values[0])) finish(request, false, 1);
                        break;
                    case "onStyleUpdated": case "onHostTokenAvailable": break;
                    case "onAuthenticationFailed": case "onAcquired": case "onSystemEvent": break;
                    default: finish(request, false, 1);
                }
                return null;
            });
            callbackToken.attachInterface((IInterface) callback, receiverType.getName());
            // Both the busy check and creation run on the service queue, so another app is never displaced.
            if (requestIds)
                Reflection.call(service, "authenticateInternal", new Class<?>[]{IBinder.class, long.class, long.class, int.class,
                        receiverType, String.class, promptType, preAuthType}, request.token, request.id, request.operation,
                        request.user, callback, "android", prompt, preAuth);
            else Reflection.call(service, "authenticateInternal", new Class<?>[]{IBinder.class, long.class, int.class,
                    receiverType, String.class, promptType, preAuthType}, request.token, request.operation,
                    request.user, callback, "android", prompt, preAuth);
            request.serviceSession = ownedSession(request);
            if (!preAuthUser && (request.serviceSession == null
                    || ((Number) Reflection.field(request.serviceSession, "mUserId")).intValue() != request.user))
                throw new SecurityException("Authentication session profile mismatch");
        } catch (Throwable failure) {
            SystemBootstrap.reportUnavailable("authentication", failure);
            try { request.serviceSession = ownedSession(request); } catch (Throwable ignored) { }
            finish(request, false, 1);
        }
    }

    private void startDirect(Request request, int sensorId) throws Exception {
        android.hardware.display.DisplayManager displays =
                (android.hardware.display.DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        android.view.Display display = displays == null ? null : displays.getDisplay(request.display);
        if (display == null) throw new IllegalStateException("Authentication display unavailable");
        request.sensorChanged = () -> handler.post(() -> {
            synchronized (SystemBiometric.this) {
                if (active != request || !display.isValid()) return;
                try {
                    android.graphics.Rect found = com.surcumference.fingerprint.sensor.SensorLocation.bounds(
                            com.surcumference.fingerprint.sensor.SensorLocation.cached(context, display, sensorId, null));
                    if (!java.util.Objects.equals(found, request.sensor)) showPrompt(request, display, sensorId);
                } catch (RuntimeException unavailable) { finish(request, false, 1); }
            }
        });
        android.graphics.Rect knownSensor = com.surcumference.fingerprint.sensor.SensorLocation.bounds(
                com.surcumference.fingerprint.sensor.SensorLocation.cached(context, display, sensorId, request.sensorChanged));
        if (request.presentation != RuntimeProtocol.PROMPT_UNDER_DISPLAY || knownSensor != null) showPrompt(request, display, sensorId);
        else if (!handler.postDelayed(() -> {
            synchronized (SystemBiometric.this) {
                if (active == request && request.dialog == null) showPrompt(request, display, sensorId);
            }
        }, 650)) showPrompt(request, display, sensorId);
        request.direct = new DirectFingerprint();
        request.direct.authenticate(request.operation, request.user, sensorId, request.packageName, new DirectFingerprint.Result() {
            public void completed(boolean success, int error) { handler.post(() -> finish(request, success, error)); }
            public void rejected() { handler.post(() -> { if (active == request && request.dialog != null) request.dialog.rejected(); }); }
        });
    }

    private void showPrompt(Request request, android.view.Display display, int sensorId) {
        request.sensor = com.surcumference.fingerprint.sensor.SensorLocation.bounds(
                com.surcumference.fingerprint.sensor.SensorLocation.cached(context, display, sensorId, null));
        if (request.presentation == RuntimeProtocol.PROMPT_HIDDEN) return;
        if (request.dialog != null) request.dialog.close();
        request.dialog = new FingerprintDialog(context.createDisplayContext(display), request.title,
                () -> finish(request, false, 5), request.result::promptBounds, display, sensorId,
                request.presentation == RuntimeProtocol.PROMPT_UNDER_DISPLAY);
    }

    public boolean ownsPrompt(IBinder owner) {
        Request request = active;
        if (request == null && SystemClock.elapsedRealtime() < finishingUntil) request = finishing;
        if (request == null || !request.owner.equals(owner) || !owner.isBinderAlive()) return false;
        try {
            Object current = fingerprintOnly ? null : Reflection.field(service, sessionField);
            DirectFingerprint direct = request.direct;
            return current == null && (request == finishing || direct != null && direct.authenticating())
                    || current != null && current == ownedSession(request);
        } catch (ReflectiveOperationException unavailable) { return false; }
    }

    public boolean authenticating(IBinder owner) {
        Request request = active;
        return request != null && request.owner.equals(owner);
    }

    IBinder promptWindow(IBinder owner) {
        Request request = active;
        FingerprintDialog dialog = request == null || !request.owner.equals(owner) ? null : request.dialog;
        return dialog == null ? null : dialog.windowToken();
    }

    android.graphics.Rect sensorBounds(IBinder owner) {
        Request request = active;
        return request != null && request.owner.equals(owner) && request.sensor != null ? new android.graphics.Rect(request.sensor) : null;
    }

    private Object ownedSession(Request request) throws ReflectiveOperationException {
        Object session = fingerprintOnly ? null : Reflection.field(service, sessionField);
        if (session == null) return null;
        Object token;
        try { token = Reflection.field(session, "mToken"); }
        catch (NoSuchFieldException legacy) { token = Reflection.field(session, "token"); }
        return request.token.equals(token) ? session : null;
    }

    public synchronized void cancel(IBinder owner) {
        Request request = active;
        if (request != null && request.owner.equals(owner)) handler.post(() -> finish(request, false, 5));
    }

    private synchronized void finish(Request request, boolean authenticated, int error) {
        if (request != active) return;
        if (request.serviceSession != null || request.direct != null) { finishing = request; finishingUntil = SystemClock.elapsedRealtime() + 2000; }
        active = null;
        com.surcumference.fingerprint.sensor.SensorLocation.forget(request.sensorChanged);
        if (request.dialog != null) { request.dialog.close(); request.dialog = null; }
        if (request.direct != null) { request.direct.close(); request.direct = null; }
        handler.removeCallbacks(request.expiry);
        try { request.owner.unlinkToDeath(request, 0); } catch (RuntimeException ignored) { }
        boolean valid = authenticated && request.owner.isBinderAlive() && SystemClock.elapsedRealtime() < request.deadline;
        try {
            KeyguardManager keyguard = (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
            android.os.PowerManager power = (android.os.PowerManager) context.getSystemService(Context.POWER_SERVICE);
            int foreground = (Integer) Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null);
            valid &= keyguard != null && !keyguard.isKeyguardLocked() && power != null && power.isInteractive()
                    && BiometricUserResolver.credentialOwner(context, foreground) == request.user;
        } catch (Throwable unavailable) { valid = false; }
        if (!valid) handler.post(() -> {
            try {
                if (request.serviceSession == null || Reflection.field(service, sessionField) != request.serviceSession) return;
                if (requestIds) Reflection.call(service, "handleCancelAuthentication", new Class<?>[]{long.class}, request.id);
                else Reflection.call(service, "handleCancelAuthentication");
            }
            catch (Throwable ignored) { }
        });
        try { request.result.completed(valid, valid ? 0 : error == 0 ? 1 : error); } catch (Throwable ignored) { }
    }
}
