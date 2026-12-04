package com.surcumference.fingerprint.runtime.bridge;

import android.graphics.Rect;
import android.content.Context;
import android.os.IBinder;
import android.os.Handler;
import android.os.IInterface;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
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
    private final int statusBarHeightId;
    private int reportedOcclusionType;
    private long reportedOcclusionAt;
    private String reportedOcclusionPackage;

    private static final class CaptureRejected extends IllegalStateException {
        final String reason;

        CaptureRejected(String message, String reason) {
            super(message);
            this.reason = reason;
        }
    }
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

    public static final class Window {
        public final String packageName;
        public final String activity;
        public final int uid, displayId, taskId;
        public final boolean protectTouch;
        public final IInterface client;
        public final IBinder token;
        private final Rect frame;

        private Window(String packageName, String activity, int uid, int displayId, int taskId, IInterface client, Rect frame, boolean protectTouch) {
            this.packageName = packageName; this.uid = uid; this.displayId = displayId; this.taskId = taskId;
            this.activity = activity; this.protectTouch = protectTouch;
            this.client = client; this.token = client.asBinder(); this.frame = new Rect(frame);
        }

        public Rect frame() { return new Rect(frame); }

        public boolean sameTarget(Window other) {
            return other != null && token.equals(other.token) && packageName.equals(other.packageName)
                    && uid == other.uid && displayId == other.displayId && taskId == other.taskId
                    && protectTouch == other.protectTouch && frame.equals(other.frame);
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
        statusBarHeightId = android.os.Build.VERSION.SDK_INT < 28
                ? context.getResources().getIdentifier("status_bar_height", "dimen", "android") : 0;
        Object found;
        try { found = Reflection.field(service, "mGlobalLock"); }
        catch (NoSuchFieldException legacy) { found = Reflection.field(service, "mWindowMap"); }
        lock = found;
    }

    public Window focused(Set<String> enabled) throws ReflectiveOperationException {
        android.app.KeyguardManager keyguard = (android.app.KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
        android.os.PowerManager power = (android.os.PowerManager) context.getSystemService(Context.POWER_SERVICE);
        if (keyguard == null || keyguard.isKeyguardLocked() || power == null || !power.isInteractive()) return null;
        Window result;
        synchronized (lock) {
            Object state = focusedStateLocked();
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
            Object record = null;
            try {
                record = Reflection.field(state, "mActivityRecord");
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
                    fullScreen && frame.height() > frame.width());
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
            if (!"com.android.systemui".equals(attrs.packageName) || !"BiometricPrompt".contentEquals(attrs.getTitle())) return false;
            uid = ownerUid(state);
        }
        String[] owners = context.getPackageManager().getPackagesForUid(uid);
        return owners != null && java.util.Arrays.asList(owners).contains("com.android.systemui");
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

    private WindowEvents.Topology topology() throws ReflectiveOperationException {
        synchronized (lock) {
            Object display = android.os.Build.VERSION.SDK_INT < 28 ? null : focusedDisplayLocked();
            int id = display == null ? 0 : ((Number) Reflection.call(display, "getDisplayId")).intValue();
            Object focus = focusedStateLocked();
            IBinder focused = focus == null ? null : ((IInterface) Reflection.field(focus, "mClient")).asBinder();
            WindowManager.LayoutParams focusAttrs = focus == null ? null : (WindowManager.LayoutParams) Reflection.field(focus, "mAttrs");
            Object focusState = Arrays.asList(id, focused);
            if (focusAttrs == null || !enabled(ownerUid(focus), focusAttrs.packageName))
                return new WindowEvents.Topology(focusState, Collections.emptyMap(), Collections.emptyMap());
            java.util.Map<?, ?> all = (java.util.Map<?, ?>) Reflection.field(service, "mWindowMap");
            if (all.size() > 2048) throw new IllegalStateException("Window metadata exceeds limit");
            java.util.Map<IBinder, Object> visible = new java.util.HashMap<>();
            boolean absoluteLayers = android.os.Build.VERSION.SDK_INT < 28;
            java.util.Map<IBinder, Object> captureWindows = absoluteLayers ? new java.util.HashMap<>() : visible;
            Rect focusFrame = absoluteLayers ? windowFrame(focus) : null;
            int focusLayer = absoluteLayers ? windowLayer(focus) : 0;
            int statusBarBottom = absoluteLayers ? collapsedStatusBarBottom(focus, focusFrame) : 0;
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
                // Windows behind or outside the focused window cannot change its exported view tree.
                if (absoluteLayers && (token.equals(focused) || layer >= focusLayer && Rect.intersects(focusFrame, frame)
                        && !collapsedStatusBar(window, attrs, frame, statusBarBottom)))
                    captureWindows.put(token, attributes);
            }
            return new WindowEvents.Topology(focusState, visible, captureWindows);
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

    private int collapsedStatusBarBottom(Object focus, Rect frame) throws ReflectiveOperationException {
        int height = statusBarHeightId == 0 ? 0 : context.getResources().getDimensionPixelSize(statusBarHeightId);
        try { height = Math.max(height, ((Rect) Reflection.field(focus, "mStableInsets")).top); }
        catch (NoSuchFieldException unavailable) { }
        return Math.min(height, frame.height() / 4);
    }

    private boolean collapsedStatusBar(Object window, WindowManager.LayoutParams attrs, Rect frame, int bottom)
            throws ReflectiveOperationException {
        // Transient status bar visibility is independent of the focused app's fullscreen layout.
        return attrs.type == WindowManager.LayoutParams.TYPE_STATUS_BAR
                && (attrs.flags & WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0
                && frame.top == 0 && frame.bottom <= bottom && !frame.isEmpty()
                && "com.android.systemui".equals(attrs.packageName) && ownerUid(window) % 100000 == systemUiAppId;
    }

    void requireUnobscured(Window target) throws ReflectiveOperationException {
        requireUnobscured(target, null);
    }

    void requireUnobscured(Window target, IBinder ownPrompt) throws ReflectiveOperationException {
        if (android.os.Build.VERSION.SDK_INT >= 28) return;
        synchronized (lock) {
            Object focus = focusedStateLocked();
            if (focus == null || !target.token.equals(((IInterface) Reflection.field(focus, "mClient")).asBinder()))
                throw new CaptureRejected("Payment focus changed", "FOCUS_CHANGED");
            Rect frame = windowFrame(focus);
            if (!target.frame.equals(frame)) throw new CaptureRejected("Payment bounds changed", "BOUNDS_CHANGED");
            Rect content = new Rect(frame);
            Rect stable = (Rect) Reflection.field(focus, "mStableFrame");
            if (stable != null) content.intersect(stable);
            int layer = windowLayer(focus), statusBarBottom = collapsedStatusBarBottom(focus, frame);
            java.util.Map<?, ?> all = (java.util.Map<?, ?>) Reflection.field(service, "mWindowMap");
            if (all.size() > 2048) throw new IllegalStateException("Window metadata exceeds limit");
            for (Object window : all.values()) {
                if (window == focus || ((Number) Reflection.call(window, "getDisplayId")).intValue() != target.displayId
                        || !visible(window) || windowLayer(window) < layer) continue;
                if (ownPrompt != null && ownPrompt.equals(((IInterface) Reflection.field(window, "mClient")).asBinder()))
                    continue;
                WindowManager.LayoutParams attrs = (WindowManager.LayoutParams) Reflection.field(window, "mAttrs");
                Rect bounds = windowFrame(window);
                if (attrs.alpha <= 0 || !Rect.intersects(content, bounds)
                        || collapsedStatusBar(window, attrs, bounds, statusBarBottom)) continue;
                long now = SystemClock.elapsedRealtime();
                if (reportedOcclusionType != attrs.type || !target.packageName.equals(reportedOcclusionPackage)
                        || now - reportedOcclusionAt >= 2000) {
                    reportedOcclusionType = attrs.type;
                    reportedOcclusionPackage = target.packageName;
                    reportedOcclusionAt = now;
                    android.util.Log.i("FingerprintPay", "FP320-CAP-OCCLUDED app=" + target.packageName + " type=" + attrs.type);
                }
                throw new CaptureRejected("Payment window is obscured", "OCCLUDED");
            }
        }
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

    IBinder focusedActivityToken(Window expected) throws ReflectiveOperationException {
        synchronized (lock) {
            Object state = focusedStateLocked();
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

    public int capture(Window target, Set<String> enabled, ViewDebugChannel channel, ViewDebugChannel.Format format,
                       ParcelFileDescriptor destination, ViewDebugChannel.CaptureWindow window)
            throws Exception {
        return capture(target, enabled, channel, format, destination, window, null);
    }

    int capture(Window target, Set<String> enabled, ViewDebugChannel channel, ViewDebugChannel.Format format,
                ParcelFileDescriptor destination, ViewDebugChannel.CaptureWindow window, IBinder ownPrompt)
            throws Exception {
        if (target == null || !target.sameTarget(focused(enabled))) {
            android.util.Log.w("FingerprintPay", "FP320-CAP-FOCUS_BEFORE");
            throw new IllegalStateException("Window changed");
        }
        requireUnobscured(target, ownPrompt);
        ViewDebugChannel.CaptureWindow current = android.os.Build.VERSION.SDK_INT < 28
                ? liveCaptureWindow(target, window, ownPrompt) : window;
        int bytes = channel.transfer(target.client, format, destination, current);
        if (!target.sameTarget(focused(enabled))) {
            android.util.Log.w("FingerprintPay", "FP320-CAP-FOCUS_AFTER app=" + target.packageName);
            throw new IllegalStateException("Window changed during capture");
        }
        requireUnobscured(target, ownPrompt);
        return bytes;
    }

    private ViewDebugChannel.CaptureWindow liveCaptureWindow(Window target, ViewDebugChannel.CaptureWindow window,
                                                            IBinder ownPrompt) {
        return new ViewDebugChannel.CaptureWindow() {
            private long nextCheck;
            private String invalidation;

            @Override public boolean isCurrent() {
                if (!window.isCurrent()) return false;
                long now = SystemClock.elapsedRealtime();
                if (now < nextCheck) return true;
                nextCheck = now + 100;
                // A non-focusable overlay can become visible before the legacy window listener is notified.
                try { requireUnobscured(target, ownPrompt); return true; }
                catch (CaptureRejected unavailable) { invalidation = unavailable.reason; }
                catch (ReflectiveOperationException | IllegalStateException unavailable) { invalidation = "WINDOW_METADATA"; }
                return false;
            }

            @Override public String invalidReason() {
                return invalidation == null ? window.invalidReason() : invalidation;
            }
        };
    }

}
