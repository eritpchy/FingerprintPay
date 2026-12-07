package com.surcumference.fingerprint.runtime.bridge;

import android.graphics.Rect;
import android.content.Context;
import android.os.IBinder;
import android.os.Handler;
import android.os.IInterface;
import android.os.ParcelFileDescriptor;
import android.view.WindowManager;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public final class SystemWindowAccess {
    private static final Set<String> TARGETS = PaymentApplications.TARGETS;
    private final Object service, lock;
    private final Context context;
    private final int systemUiAppId;
    private volatile java.util.Map<Integer, Set<String>> enabledUsers = java.util.Collections.emptyMap();

    void enabled(java.util.Map<Integer, Set<String>> users) {
        java.util.Map<Integer, Set<String>> copy = new java.util.HashMap<>();
        for (java.util.Map.Entry<Integer, Set<String>> entry : users.entrySet())
            copy.put(entry.getKey(), java.util.Collections.unmodifiableSet(new HashSet<>(entry.getValue())));
        enabledUsers = java.util.Collections.unmodifiableMap(copy);
    }

    private boolean enabled(int uid, String pkg) {
        Set<String> packages = enabledUsers.get(uid / 100000);
        return packages != null && packages.contains(pkg);
    }

    private static int ownerUid(Object state) throws ReflectiveOperationException {
        try { return (Integer) Reflection.call(state, "getOwningUid"); }
        catch (NoSuchMethodException legacy) { return (Integer) Reflection.field(state, "mOwnerUid"); }
    }

    private static Rect windowFrame(Object state) throws ReflectiveOperationException {
        try { return (Rect) Reflection.call(state, "getFrame"); }
        catch (NoSuchMethodException legacy) {
            try { return (Rect) Reflection.call(state, "getFrameLw"); }
            catch (NoSuchMethodException fieldOnly) { return (Rect) Reflection.field(state, "mFrame"); }
        }
    }

    private static Object activityRecord(Object state) throws ReflectiveOperationException {
        try { return Reflection.field(state, "mActivityRecord"); }
        catch (NoSuchFieldException legacy) {
            try {
                Object token = Reflection.field(state, "mAppToken");
                return token == null ? null : Reflection.field(token, "mActivityRecord");
            } catch (NoSuchFieldException unavailable) { return null; }
        }
    }

    private static long departureTime(Object activity) throws ReflectiveOperationException {
        // Android can complete a pause without scheduling its timeout.
        return Math.max(activityTime(activity, "pauseTime"), activityTime(activity, "topResumedStateLossTime"));
    }

    private static long activityTime(Object activity, String field) throws ReflectiveOperationException {
        if (activity == null) return -1;
        try {
            Object value = Reflection.field(activity, field);
            return value instanceof Long && (Long) value >= 0 ? (Long) value : -1;
        } catch (NoSuchFieldException unavailable) { return -1; }
    }

    private static boolean inactiveActivity(Object activity) throws ReflectiveOperationException {
        if (activity == null) return false;
        try { if (Boolean.TRUE.equals(Reflection.field(activity, "finishing"))) return true; }
        catch (NoSuchFieldException unavailable) { }
        try {
            Object state = Reflection.call(activity, "getState");
            return state instanceof Enum<?> && !"RESUMED".equals(((Enum<?>) state).name());
        } catch (NoSuchMethodException unavailable) { return false; }
    }

    public static final class Window {
        public final String packageName;
        public final String activity;
        public final int uid, displayId, taskId;
        public final boolean protectTouch;
        public final IInterface client;
        public final IBinder token;
        private final Rect frame;
        private final long departureTime;

        private Window(String packageName, String activity, int uid, int displayId, int taskId, IInterface client,
                       Rect frame, boolean protectTouch, long departureTime) {
            this.packageName = packageName; this.uid = uid; this.displayId = displayId; this.taskId = taskId;
            this.activity = activity; this.protectTouch = protectTouch;
            this.client = client; this.token = client.asBinder(); this.frame = new Rect(frame);
            this.departureTime = departureTime;
        }

        public Rect frame() { return new Rect(frame); }

        public boolean sameTarget(Window other) {
            return sameActivityWindow(other) && departureTime == other.departureTime
                    && protectTouch == other.protectTouch && frame.equals(other.frame);
        }

        boolean resumedAfter(Window previous) {
            return sameActivityWindow(previous) && previous.departureTime >= 0 && departureTime > previous.departureTime;
        }

        private boolean sameActivityWindow(Window other) {
            return other != null && token.equals(other.token) && packageName.equals(other.packageName)
                    && activity.equals(other.activity) && uid == other.uid && displayId == other.displayId && taskId == other.taskId;
        }
    }

    public SystemWindowAccess() throws ReflectiveOperationException {
        if (android.os.Process.myUid() != 1000) throw new SecurityException("System process required");
        service = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "window");
        if (service == null || !service.getClass().getName().contains("WindowManagerService"))
            throw new IllegalStateException("Local window service required");
        context = (Context) Reflection.field(service, "mContext");
        try { systemUiAppId = context.getPackageManager().getApplicationInfo("com.android.systemui", 0).uid % 100000; }
        catch (android.content.pm.PackageManager.NameNotFoundException unavailable) { throw new IllegalStateException("SystemUI identity unavailable"); }
        Object found;
        try { found = Reflection.field(service, "mGlobalLock"); }
        catch (NoSuchFieldException legacy) { found = Reflection.field(service, "mWindowMap"); }
        lock = found;
    }

    boolean tapTargetsPayment(Window target, float x, float y) throws ReflectiveOperationException {
        synchronized (lock) {
            Object state = focusedStateLocked();
            if (state == null || !target.token.equals(((IInterface) Reflection.field(state, "mClient")).asBinder()))
                return false;
            Object display = Reflection.call(state, "getDisplayContent");
            Object recipient = Reflection.call(display, "getTouchableWinAtPointLocked",
                    new Class<?>[]{float.class, float.class}, x, y);
            if (recipient == state) return true;
            Object activity = Reflection.field(state, "mAppToken");
            return recipient != null && activity != null && ownerUid(recipient) == target.uid
                    && activity == Reflection.field(recipient, "mAppToken");
        }
    }

    public Window focused(Set<String> enabled) throws ReflectiveOperationException {
        return readWindow(enabled, false);
    }

    Window paymentWindow(Set<String> enabled) throws ReflectiveOperationException {
        return readWindow(enabled, true);
    }

    private Window readWindow(Set<String> enabled, boolean observePayment) throws ReflectiveOperationException {
        android.app.KeyguardManager keyguard = (android.app.KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
        android.os.PowerManager power = (android.os.PowerManager) context.getSystemService(Context.POWER_SERVICE);
        if (keyguard == null || keyguard.isKeyguardLocked() || power == null || !power.isInteractive()) return null;
        Window result;
        synchronized (lock) {
            Object state = observePayment ? paymentStateLocked() : focusedStateLocked();
            if (state == null) return null;
            WindowManager.LayoutParams attrs = (WindowManager.LayoutParams) Reflection.field(state, "mAttrs");
            if (!TARGETS.contains(attrs.packageName) || !enabled.contains(attrs.packageName)) return null;
            boolean visible;
            try { visible = Boolean.TRUE.equals(Reflection.call(state, "isVisible")); }
            catch (NoSuchMethodException legacy) { visible = Boolean.TRUE.equals(Reflection.call(state, "isVisibleLw")); }
            if (!visible) return null;
            if (((Number) Reflection.field(state, "mGlobalScale")).floatValue() != 1f) return null;
            int uid = ownerUid(state);
            if (!enabled(uid, attrs.packageName)) return null;
            Object task;
            try { task = Reflection.call(state, "getTask"); }
            catch (NoSuchMethodException legacy) {
                Object app = Reflection.field(state, "mAppToken");
                task = app == null ? null : Reflection.field(app, "mTask");
            }
            if (task == null) return null;
            int taskId = ((Number) Reflection.field(task, "mTaskId")).intValue();
            int displayId = ((Number) Reflection.call(state, "getDisplayId")).intValue();
            IInterface client = (IInterface) Reflection.field(state, "mClient");
            Rect frame = windowFrame(state);
            if (uid % 100000 < 10000 || taskId < 0 || displayId < 0 || frame.isEmpty()) return null;
            String activity = String.valueOf(attrs.getTitle());
            Object record = activityRecord(state);
            if (inactiveActivity(record)) return null;
            try {
                Object component = record == null ? null : Reflection.field(record, "mActivityComponent");
                if (component instanceof android.content.ComponentName) activity = ((android.content.ComponentName) component).getClassName();
            } catch (NoSuchFieldException legacy) { }
            if (activity.length() > 256) return null;
            if (JdWindow.verification(attrs.packageName, activity) && !JdWindow.paymentContext(record, state, task, uid)) return null;
            boolean fullScreen;
            try { fullScreen = ((Number) Reflection.call(task, "getWindowingMode")).intValue() == 1; }
            catch (NoSuchMethodException legacy) {
                try { fullScreen = Boolean.TRUE.equals(Reflection.field(task, "mFullscreen")); }
                catch (NoSuchFieldException unavailable) {
                    if (android.os.Build.VERSION.SDK_INT == 23) {
                        Object stack = Reflection.field(task, "mStack");
                        fullScreen = stack != null && Boolean.TRUE.equals(Reflection.call(stack, "isFullscreen"));
                    } else {
                        fullScreen = android.os.Build.VERSION.SDK_INT < 28
                                && Boolean.TRUE.equals(Reflection.call(state, "inFullscreenContainer"));
                    }
                }
            }
            result = new Window(attrs.packageName, activity, uid, displayId, taskId, client, frame,
                    fullScreen && frame.height() > frame.width(), departureTime(record));
        }
        String[] owners = context.getPackageManager().getPackagesForUid(result.uid);
        if (owners == null || owners.length != 1 || !result.packageName.equals(owners[0])) return null;
        return result;
    }

    public boolean focusMissing() throws ReflectiveOperationException {
        android.app.KeyguardManager keyguard = (android.app.KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
        android.os.PowerManager power = (android.os.PowerManager) context.getSystemService(Context.POWER_SERVICE);
        if (keyguard == null || keyguard.isKeyguardLocked() || power == null || !power.isInteractive()) return false;
        synchronized (lock) { return focusedStateLocked() == null; }
    }

    public boolean biometricPromptFocused() throws ReflectiveOperationException {
        android.app.KeyguardManager keyguard = (android.app.KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
        android.os.PowerManager power = (android.os.PowerManager) context.getSystemService(Context.POWER_SERVICE);
        if (keyguard == null || keyguard.isKeyguardLocked() || power == null || !power.isInteractive()) return false;
        int uid;
        synchronized (lock) {
            Object state = focusedStateLocked();
            if (state == null) return false;
            WindowManager.LayoutParams attrs = (WindowManager.LayoutParams) Reflection.field(state, "mAttrs");
            if (!isBiometricPrompt(attrs)) return false;
            uid = ownerUid(state);
        }
        String[] owners = context.getPackageManager().getPackagesForUid(uid);
        return owners != null && java.util.Arrays.asList(owners).contains("com.android.systemui");
    }

    private static boolean isBiometricPrompt(WindowManager.LayoutParams attrs) {
        return "com.android.systemui".equals(attrs.packageName) && "BiometricPrompt".contentEquals(attrs.getTitle());
    }

    public boolean biometricPromptPresent(int display) throws ReflectiveOperationException {
        synchronized (lock) {
            java.util.Map<?, ?> map = (java.util.Map<?, ?>) Reflection.field(service, "mWindowMap");
            for (Object state : map.values()) {
                WindowManager.LayoutParams attrs = (WindowManager.LayoutParams) Reflection.field(state, "mAttrs");
                if (!"com.android.systemui".equals(attrs.packageName) || !"BiometricPrompt".contentEquals(attrs.getTitle())) continue;
                int uid = ownerUid(state);
                if (uid % 100000 != systemUiAppId || ((Number) Reflection.call(state, "getDisplayId")).intValue() != display) continue;
                boolean visible;
                try { visible = Boolean.TRUE.equals(Reflection.call(state, "isVisible")); }
                catch (NoSuchMethodException legacy) { visible = Boolean.TRUE.equals(Reflection.call(state, "isVisibleLw")); }
                if (visible) return true;
            }
        }
        return false;
    }

    public boolean fingerprintOverlayPresent(int display) throws ReflectiveOperationException {
        synchronized (lock) {
            java.util.Map<?, ?> map = (java.util.Map<?, ?>) Reflection.field(service, "mWindowMap");
            if (map.size() > 2048) throw new IllegalStateException("Window metadata exceeds limit");
            for (Object state : map.values()) {
                WindowManager.LayoutParams attrs = (WindowManager.LayoutParams) Reflection.field(state, "mAttrs");
                String title = String.valueOf(attrs.getTitle());
                if (!"com.android.systemui".equals(attrs.packageName)
                        || !("OnScreenFingerprintIcon".equals(title) || "OnScreenFingerprintPressedIcon".equals(title)
                        || "UdfpsControllerOverlay".equals(title) || "UdfpsView".equals(title))
                        || ownerUid(state) % 100000 != systemUiAppId
                        || ((Number) Reflection.call(state, "getDisplayId")).intValue() != display) continue;
                boolean visible;
                try { visible = Boolean.TRUE.equals(Reflection.call(state, "isVisible")); }
                catch (NoSuchMethodException legacy) { visible = Boolean.TRUE.equals(Reflection.call(state, "isVisibleLw")); }
                if (visible) return true;
            }
        }
        return false;
    }

    public boolean registered(Window window) throws ReflectiveOperationException {
        synchronized (lock) {
            Object map = Reflection.field(service, "mWindowMap");
            return Boolean.TRUE.equals(Reflection.call(map, "containsKey", new Class<?>[]{Object.class}, window.token));
        }
    }

    boolean attemptEnded(Window window) throws ReflectiveOperationException {
        synchronized (lock) {
            java.util.Map<?, ?> map = (java.util.Map<?, ?>) Reflection.field(service, "mWindowMap");
            Object state = map.get(window.token);
            if (state == null || ownerUid(state) != window.uid) return true;
            Object activity = activityRecord(state);
            if (inactiveActivity(activity)) return true;
            Object foreground = paymentStateLocked();
            if (activity == null || foreground == null || foreground == state
                    || ((Number) Reflection.call(foreground, "getDisplayId")).intValue() != window.displayId
                    || ownerUid(foreground) / 100000 != window.uid / 100000) return false;
            Object foregroundActivity = activityRecord(foreground);
            return foregroundActivity != null && foregroundActivity != activity && !inactiveActivity(foregroundActivity);
        }
    }

    boolean activityUnchanged(Window window) throws ReflectiveOperationException {
        synchronized (lock) {
            java.util.Map<?, ?> map = (java.util.Map<?, ?>) Reflection.field(service, "mWindowMap");
            Object state = map.get(window.token);
            if (state == null || ownerUid(state) != window.uid) return false;
            Object activity = activityRecord(state);
            return !inactiveActivity(activity) && departureTime(activity) == window.departureTime;
        }
    }

    android.graphics.Region fingerprintRegion(int display, Rect sensor) throws ReflectiveOperationException {
        if (sensor == null || sensor.isEmpty()) return null;
        synchronized (lock) {
            java.util.Map<?, ?> map = (java.util.Map<?, ?>) Reflection.field(service, "mWindowMap");
            for (Object state : map.values()) {
                WindowManager.LayoutParams attrs = (WindowManager.LayoutParams) Reflection.field(state, "mAttrs");
                String title = String.valueOf(attrs.getTitle());
                if (!"com.android.systemui".equals(attrs.packageName)
                        || !("UdfpsControllerOverlay".equals(title) || "UdfpsView".equals(title))
                        || (attrs.flags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0
                        || ownerUid(state) % 100000 != systemUiAppId
                        || ((Number) Reflection.call(state, "getDisplayId")).intValue() != display
                        || !Boolean.TRUE.equals(Reflection.call(state, "isVisible"))) continue;
                android.graphics.Region region = new android.graphics.Region();
                Reflection.call(state, "getTouchableRegion", new Class<?>[]{android.graphics.Region.class}, region);
                region.op(sensor, android.graphics.Region.Op.INTERSECT);
                return region.isEmpty() ? null : region;
            }
        }
        return null;
    }

    public WindowEvents observe(Handler handler, WindowEvents.Observer observer) throws ReflectiveOperationException {
        return new WindowEvents(service, handler, observer, this::topology);
    }

    private Object focusedDisplayLocked() throws ReflectiveOperationException {
        Object root = Reflection.field(service, "mRoot");
        Object display;
        try { display = Reflection.call(root, "getTopFocusedDisplayContent"); }
        catch (NoSuchMethodException legacy) { display = Reflection.call(root, "getDisplayContent", new Class<?>[]{int.class}, 0); }
        if (display == null) return null;
        Object info = Reflection.field(display, "mDisplayInfo");
        int type = ((Number) Reflection.field(info, "type")).intValue();
        // A private virtual display must not replace the user's physical input target.
        if (type == 4 || type == 5)
            display = Reflection.call(root, "getDisplayContent", new Class<?>[]{int.class}, 0);
        return display;
    }

    private Object focusedStateLocked() throws ReflectiveOperationException {
        if (android.os.Build.VERSION.SDK_INT < 28) return Reflection.field(service, "mCurrentFocus");
        if (android.os.Build.VERSION.SDK_INT == 28) {
            Object focus = Reflection.field(service, "mCurrentFocus");
            return focus != null && Integer.valueOf(0).equals(Reflection.call(focus, "getDisplayId")) ? focus : null;
        }
        Object display = focusedDisplayLocked();
        return display == null ? null : Reflection.field(display, "mCurrentFocus");
    }

    private Object paymentStateLocked() throws ReflectiveOperationException {
        Object focus = focusedStateLocked();
        int sdk = android.os.Build.VERSION.SDK_INT;
        if (sdk < 26) return focus;
        if (focus != null) {
            WindowManager.LayoutParams attrs = (WindowManager.LayoutParams) Reflection.field(focus, "mAttrs");
            if (attrs.type < WindowManager.LayoutParams.FIRST_SYSTEM_WINDOW) return focus;
        }
        try {
            Object owner = sdk < 29 ? service : focusedDisplayLocked();
            if (owner == null) return focus;
            Object app = Reflection.field(owner, "mFocusedApp");
            return app == null ? null : Reflection.call(app, "findMainWindow");
        } catch (NoSuchFieldException | NoSuchMethodException unavailable) { return focus; }
    }

    private WindowEvents.Topology topology() throws ReflectiveOperationException {
        synchronized (lock) {
            Object display = android.os.Build.VERSION.SDK_INT < 28 ? null : focusedDisplayLocked();
            int id = display == null ? 0 : ((Number) Reflection.call(display, "getDisplayId")).intValue();
            Object focus = paymentStateLocked();
            IBinder focused = focus == null ? null : ((IInterface) Reflection.field(focus, "mClient")).asBinder();
            WindowManager.LayoutParams focusAttrs = focus == null ? null : (WindowManager.LayoutParams) Reflection.field(focus, "mAttrs");
            Object activity = focus == null ? null : activityRecord(focus);
            Object focusState = Arrays.asList(id, focused, departureTime(activity), inactiveActivity(activity),
                    focus == null ? null : windowFrame(focus));
            if (focusAttrs == null || !enabled(ownerUid(focus), focusAttrs.packageName))
                return new WindowEvents.Topology(focusState, Collections.emptyMap());
            java.util.Map<?, ?> all = (java.util.Map<?, ?>) Reflection.field(service, "mWindowMap");
            if (all.size() > 2048) throw new IllegalStateException("Window metadata exceeds limit");
            java.util.Map<IBinder, Object> visible = new java.util.HashMap<>();
            for (Object window : all.values()) {
                if (((Number) Reflection.call(window, "getDisplayId")).intValue() != id) continue;
                if (!visible(window)) continue;
                WindowManager.LayoutParams attrs = (WindowManager.LayoutParams) Reflection.field(window, "mAttrs");
                Rect frame = windowFrame(window);
                int layer = windowLayer(window);
                IBinder token = ((IInterface) Reflection.field(window, "mClient")).asBinder();
                Object attributes = Arrays.asList(new Rect(frame), attrs.flags, Reflection.field(attrs, "privateFlags"),
                        attrs.type, attrs.alpha, attrs.dimAmount);
                visible.put(token, Arrays.asList(attributes, layer));
            }
            Object inputFocus = focusedStateLocked();
            boolean biometricFocus = inputFocus != null && inputFocus != focus
                    && isBiometricPrompt((WindowManager.LayoutParams) Reflection.field(inputFocus, "mAttrs"));
            return new WindowEvents.Topology(focusState, Arrays.asList(visible, biometricFocus));
        }
    }

    private static int windowLayer(Object window) throws ReflectiveOperationException {
        try { return ((Number) Reflection.field(window, "mLastLayer")).intValue(); }
        catch (NoSuchFieldException legacy) { return ((Number) Reflection.field(window, "mLayer")).intValue(); }
    }

    private static boolean visible(Object window) throws ReflectiveOperationException {
        try { return Boolean.TRUE.equals(Reflection.call(window, "isVisible")); }
        catch (NoSuchMethodException legacy) { return Boolean.TRUE.equals(Reflection.call(window, "isVisibleLw")); }
    }

    static final class DimTarget {
        final Object parent;
        final Rect bounds;
        final int layerStack, layer;
        DimTarget(Object parent, Rect bounds, int layerStack, int layer) {
            this.parent = parent; this.bounds = new Rect(bounds); this.layerStack = layerStack; this.layer = layer;
        }
    }

    DimTarget dimTarget(Window window) throws ReflectiveOperationException {
        synchronized (lock) {
            java.util.Map<?, ?> map = (java.util.Map<?, ?>) Reflection.field(service, "mWindowMap");
            Object state = map.get(window.token);
            if (state == null) throw new IllegalStateException("Dim window removed");
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                Object activity;
                try { activity = Reflection.field(state, "mActivityRecord"); }
                catch (NoSuchFieldException legacy) { activity = Reflection.field(state, "mAppToken"); }
                if (activity == null) throw new IllegalStateException("Dim activity unavailable");
                Object parent = Reflection.call(activity, "getSurfaceControl");
                Rect bounds = (Rect) Reflection.call(activity, "getBounds");
                return new DimTarget(parent, bounds, 0, 0);
            }
            Object display = Reflection.call(state, "getDisplayContent");
            Object info = Reflection.call(display, "getDisplayInfo");
            int stack = ((Number) Reflection.field(info, "layerStack")).intValue();
            int layer = ((Number) Reflection.field(Reflection.field(state, "mWinAnimator"), "mAnimLayer")).intValue();
            if (layer < 0 || layer == Integer.MAX_VALUE) throw new IllegalStateException("Dim layer unavailable");
            return new DimTarget(null, window.frame(), stack, layer + 1);
        }
    }

    public Context context() { return context; }

    IBinder activityToken(Window expected) throws ReflectiveOperationException {
        synchronized (lock) {
            java.util.Map<?, ?> map = (java.util.Map<?, ?>) Reflection.field(service, "mWindowMap");
            Object state = map.get(expected.token);
            if (state == null || ownerUid(state) != expected.uid) return null;
            IInterface client = (IInterface) Reflection.field(state, "mClient");
            if (client == null || !expected.token.equals(client.asBinder())) return null;
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                Object activity = Reflection.field(state, "mActivityRecord");
                return activity == null ? null : (IBinder) Reflection.field(activity, "token");
            }
            Object windowToken = Reflection.field(state, "mAppToken");
            return windowToken == null ? null : (IBinder) Reflection.field(windowToken, "token");
        }
    }

    int capture(Window target, ViewDebugChannel channel, ViewDebugChannel.Format format,
                ParcelFileDescriptor destination) throws Exception {
        return capture(target, channel, format, destination, null);
    }

    int capture(Window target, ViewDebugChannel channel, ViewDebugChannel.Format format,
                ParcelFileDescriptor destination, android.os.CancellationSignal signal) throws Exception {
        if (!registered(target)) throw new IllegalStateException("Capture window closed");
        int bytes = channel.transfer(target.client, format, destination, signal);
        if (!registered(target)) throw new IllegalStateException("Capture window closed");
        return bytes;
    }
}
