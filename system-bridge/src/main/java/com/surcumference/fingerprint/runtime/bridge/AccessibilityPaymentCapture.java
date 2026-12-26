package com.surcumference.fingerprint.runtime.bridge;

import android.app.UiAutomation;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.graphics.Rect;
import android.os.Binder;
import android.os.Bundle;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import android.text.TextUtils;
import android.text.InputType;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;

final class AccessibilityPaymentCapture {
    private static final long ROOT_WAIT_MS = 180;
    private static final long ANCHOR_ROOT_WAIT_MS = 320;
    private static final long CAPTURE_LIMIT_MS = 500;
    private static final int ANCHOR_NODE_LIMIT = 384;
    private static final long FAILURE_LOG_INTERVAL_MS = 5000;
    private static WeakReference<IBinder> loggedWindow = new WeakReference<>(null);
    private static String loggedStage, loggedReason;
    private static long loggedAt;
    private static final Object CONNECTION_LOCK = new Object();
    private static HandlerThread callbacks;
    private static ReadSession session;
    private static final java.util.concurrent.ThreadPoolExecutor READER = new java.util.concurrent.ThreadPoolExecutor(
            2, 2, 10, java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue<>(2),
            work -> new Thread(work, "FingerprintPay-accessibility"));

    static { READER.allowCoreThreadTimeOut(true); }

    private AccessibilityPaymentCapture() { }

    static Bundle capture(SystemWindowAccess windows, SystemWindowAccess.Window target,
                          android.os.CancellationSignal signal) throws InterruptedException {
        if (!CapturePolicy.accessibilityEnabled(target.packageName, target.displayId)) return null;
        return capture(windows, target, null, signal);
    }

    static Bundle captureAnchors(SystemWindowAccess windows, SystemWindowAccess.Window target, String[] anchors,
                                 android.os.CancellationSignal signal)
            throws InterruptedException {
        if (!CapturePolicy.cachedEnabled(target.packageName, target.displayId)) return null;
        return capture(windows, target, anchors, signal);
    }

    private static Bundle capture(SystemWindowAccess windows, SystemWindowAccess.Window target, String[] anchors,
                                  android.os.CancellationSignal signal)
            throws InterruptedException {
        if (signal != null) signal.throwIfCanceled();
        long started = SystemClock.elapsedRealtime();
        java.util.concurrent.Future<Bundle> task;
        try {
            task = READER.submit(() -> sample(windows, target, started + CAPTURE_LIMIT_MS, anchors));
        } catch (RejectedExecutionException busy) {
            report(target, "schedule", "READER_BUSY", null, started);
            return RuntimeProtocol.capturePending("READER_BUSY");
        }
        try {
            if (signal != null) signal.setOnCancelListener(() -> task.cancel(true));
            return task.get(CAPTURE_LIMIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException timeout) {
            report(target, "schedule", "ACCESSIBILITY_TIMEOUT", null, started);
            return RuntimeProtocol.capturePending("ACCESSIBILITY_TIMEOUT");
        } catch (java.util.concurrent.ExecutionException unavailable) {
            report(target, "schedule", unavailable.getClass().getSimpleName(), null, started);
            return null;
        } finally {
            if (signal != null) signal.setOnCancelListener(null);
            task.cancel(true);
            if (task instanceof Runnable) READER.remove((Runnable) task);
        }
    }

    private static Bundle sample(SystemWindowAccess windows, SystemWindowAccess.Window target, long deadline,
                                 String[] anchors) {
        ReadSession reader = null;
        AccessibilityNodeInfo root = null;
        Scan scan = null;
        String stage = "activity";
        String reason = "NO_ACTIVITY";
        long started = SystemClock.elapsedRealtime(), traversalStarted = -1;
        String path = anchors == null ? "ACCESSIBILITY" : "CACHED";
        boolean prefetchLiteAnchors = anchors != null && android.os.Build.VERSION.SDK_INT >= 33
                && WeChatParallelCapture.PACKAGE.equals(target.packageName)
                && WeChatParallelCapture.litePayment(target.activity);
        boolean retryableRoot = anchors != null && (target.packageName.equals("com.tencent.mobileqq")
                || target.packageName.equals("com.unionpay") || target.packageName.equals("com.jingdong.app.mall"));
        try {
            IBinder activity = windows.activityToken(target);
            if (activity == null) return null;
            Object manager = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                    .invoke(null, "accessibility");
            int user = target.uid / 100000;
            synchronized (Reflection.field(manager, "mLock")) {
                if ((Integer) Reflection.field(manager, "mCurrentUserId") != user) {
                    reason = "USER_CHANGED";
                    return null;
                }
            }
            stage = "connect";
            if (Thread.currentThread().isInterrupted() || SystemClock.elapsedRealtime() >= deadline) return null;
            reader = ReadSession.acquire(manager, user);
            stage = "root";
            boolean[] registered = {false};
            traversalStarted = SystemClock.elapsedRealtime();
            Log.d("FingerprintPay", "FP320-A11Y-READ-START path=" + path + " connection=" + reader.id
                    + " elapsedRealtimeMs=" + traversalStarted);
            root = rootOf(reader.id, manager, target, deadline, retryableRoot ? ANCHOR_ROOT_WAIT_MS : ROOT_WAIT_MS,
                    registered, prefetchLiteAnchors);
            if (root == null) {
                reason = registered[0] ? "ROOT_UNAVAILABLE" : "WINDOW_NOT_REGISTERED";
                return RuntimeProtocol.capturePending(anchors == null ? reason : "ANCHOR_ROOT_PENDING");
            }
            stage = "tree";
            scan = new Scan(target, root, deadline);
            boolean selecting = ControlAnchors.unionPayCashier(target.packageName, target.activity)
                    && scan.selectingPaymentMethod(root);
            if (!selecting && anchors == null) scan.read(root, null, null, 0);
            else if (!selecting && !scan.readAnchors(root, anchors, prefetchLiteAnchors)) {
                stage = "anchors";
                reason = "NO_VISIBLE_ANCHOR";
                return RuntimeProtocol.capturePending(reason);
            }
            if (!activity.equals(windows.activityToken(target))) {
                reason = "ACTIVITY_CHANGED";
                return null;
            }
            if (selecting) {
                stage = "payment-methods";
                reason = null;
                Bundle observation = new Bundle();
                observation.putBoolean(RuntimeProtocol.SELECTING_PAYMENT_METHOD, true);
                return observation;
            }
            Bundle result = scan.result();
            stage = result == null ? "controls" : "complete";
            reason = result == null ? scan.incompleteReason() : null;
            if ("INPUT_NOT_FOUND".equals(reason) || "KEYPAD_INCOMPLETE".equals(reason))
                return RuntimeProtocol.capturePending(reason);
            return result;
        } catch (Exception unavailable) {
            reason = unavailable.getClass().getSimpleName();
            if (anchors != null && "connect".equals(stage)
                    && unavailable instanceof java.lang.reflect.InvocationTargetException)
                return RuntimeProtocol.capturePending("ANCHOR_CONNECT_PENDING");
            return null;
        } finally {
            if (root != null) root.recycle();
            if (reader != null) {
                Log.d("FingerprintPay", "FP320-A11Y-READ-END path=" + path + " connection=" + reader.id
                        + " startedAt=" + traversalStarted + " elapsedMs=" + (SystemClock.elapsedRealtime() - traversalStarted));
                reader.release();
            }
            report(target, stage, reason, scan, started);
        }
    }

    private static final class ReadSession {
        final int user, id;
        final UiAutomation automation;
        private int readers = 1;

        private ReadSession(UiAutomation automation, int user) throws ReflectiveOperationException {
            this.automation = automation;
            this.user = user;
            id = (Integer) Reflection.call(automation, "getConnectionId");
        }

        static ReadSession acquire(Object manager, int user) throws ReflectiveOperationException {
            synchronized (CONNECTION_LOCK) {
                // Android permits only one accessibility UiAutomation registration.
                if (session != null) {
                    if (session.user != user) throw new IllegalStateException("Accessibility user changed");
                    session.readers++;
                    return session;
                }
                if (callbacks == null) {
                    callbacks = new HandlerThread("FingerprintPay-accessibility-callback");
                    callbacks.start();
                }
                Class<?> type = Class.forName("android.app.IUiAutomationConnection");
                ReadConnection link = new ReadConnection(manager, user);
                Object binder = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, link);
                UiAutomation automation = UiAutomation.class.getConstructor(Looper.class, type)
                        .newInstance(callbacks.getLooper(), binder);
                boolean connected = false;
                try {
                    Reflection.call(automation, "connect", new Class<?>[]{int.class}, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
                    connected = true;
                    return session = new ReadSession(automation, user);
                } finally {
                    if (session == null) {
                        if (connected) Reflection.call(automation, "disconnect");
                        else link.close();
                    }
                }
            }
        }

        void release() {
            synchronized (CONNECTION_LOCK) {
                if (--readers != 0) return;
                session = null;
                try {
                    Reflection.call(automation, "disconnect");
                } catch (Exception unavailable) {
                    Log.w("FingerprintPay", "Accessibility connection cleanup unavailable");
                }
            }
        }
    }

    private static synchronized boolean shouldLogFailure(IBinder window, String stage, String reason, long now) {
        if (window.equals(loggedWindow.get()) && stage.equals(loggedStage) && reason.equals(loggedReason)
                && now - loggedAt < FAILURE_LOG_INTERVAL_MS) return false;
        loggedWindow = new WeakReference<>(window);
        loggedStage = stage;
        loggedReason = reason;
        loggedAt = now;
        return true;
    }

    private static void report(SystemWindowAccess.Window target, String stage, String reason, Scan scan, long started) {
        long now = SystemClock.elapsedRealtime();
        if (reason == null ? !Log.isLoggable("FingerprintPay", Log.DEBUG)
                : !shouldLogFailure(target.token, stage, reason, now)) return;
        String detail = "FP-A11Y-CAPTURE app=" + target.packageName + " outcome=" + stage
                + " nodes=" + (scan == null ? 0 : scan.visited) + " elapsedMs=" + (now - started)
                + (reason == null ? "" : " reason=" + reason)
                + (scan == null ? "" : " input=" + (scan.inputId != null) + " lengthKnown=" + (scan.length >= 0)
                + " mappedKeys=" + (scan.jdVerification ? scan.jdKeys.size() : scan.digits)
                + (scan.cachedLiteAnchors == null ? "" : " anchorLookup=prefetch matchedAnchors=" + scan.matchedCachedAnchors)
                + (scan.inputKind == null ? "" : " inputKind=" + scan.inputKind));
        Log.println(reason == null ? Log.DEBUG : Log.INFO, "FingerprintPay", detail);
    }

    private static final class ReadConnection implements InvocationHandler {
        private final Object manager;
        private final int user;
        private final Binder owner = new Binder();
        private final Class<?> clientType = Class.forName("android.accessibilityservice.IAccessibilityServiceClient");
        private CallbackRelay relay;
        private Object registered;

        ReadConnection(Object manager, int user) throws ClassNotFoundException {
            this.manager = manager;
            this.user = user;
        }

        @Override public Object invoke(Object proxy, Method method, Object[] args) throws ReflectiveOperationException {
            switch (method.getName()) {
                case "asBinder": return owner;
                case "connect":
                    // The callback owns its parcel copy even when both endpoints are in system_server.
                    relay = new CallbackRelay(((IInterface) args[0]).asBinder());
                    Object client = Class.forName(clientType.getName() + "$Stub")
                            .getMethod("asInterface", IBinder.class).invoke(null, relay);
                    AccessibilityServiceInfo info = new AccessibilityServiceInfo();
                    // ViewRoot publishes its accessibility window registration via this state event.
                    info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED | AccessibilityEvent.TYPE_WINDOWS_CHANGED;
                    info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
                    info.flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                            | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                            | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
                    // Oreo expects this capability on synthetic services with no package ResolveInfo.
                    // Requesting touch exploration still requires a service flag, which this reader omits.
                    Reflection.call(info, "setCapabilities", new Class<?>[]{int.class},
                            AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT
                                    | AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_TOUCH_EXPLORATION);
                    // Android 14+ returns ACCESSIBILITY_DATA_SENSITIVE nodes (payment keypad keys)
                    // only to a tool-identity connection; locked in at registration, not via setServiceInfo.
                    markAccessibilityTool(info);
                    register(client, info);
                    registered = client;
                    return null;
                case "disconnect": close(); return null;
                default: throw new UnsupportedOperationException(method.getName());
            }
        }

        // Diagnostic: tool identity must reach the connection to unlock sensitive nodes. Log where it is
        // lost - the reflective setter, the local object, or the parcel copy that crosses to the service.
        private static void markAccessibilityTool(AccessibilityServiceInfo info) {
            String setter;
            try {
                Reflection.call(info, "setAccessibilityTool", new Class<?>[]{boolean.class}, true);
                setter = "ok";
            } catch (Exception toolIdentityUnavailable) {
                setter = "unavailable:" + toolIdentityUnavailable.getClass().getSimpleName();
            }
            Log.i("FingerprintPay", "FP-A11Y-TOOL setter=" + setter
                    + " isAccessibilityTool=" + readToolFlag(info)
                    + " afterParcel=" + readToolFlagAfterParcel(info));
        }

        private static String readToolFlag(AccessibilityServiceInfo info) {
            try {
                return String.valueOf(Reflection.call(info, "isAccessibilityTool"));
            } catch (Exception unavailable) {
                return "n/a";
            }
        }

        private static String readToolFlagAfterParcel(AccessibilityServiceInfo info) {
            Parcel out = Parcel.obtain();
            Parcel in = Parcel.obtain();
            try {
                info.writeToParcel(out, 0);
                byte[] bytes = out.marshall();
                in.unmarshall(bytes, 0, bytes.length);
                in.setDataPosition(0);
                return readToolFlag(AccessibilityServiceInfo.CREATOR.createFromParcel(in));
            } catch (Exception unavailable) {
                return "n/a";
            } finally {
                out.recycle();
                in.recycle();
            }
        }

        private void register(Object client, AccessibilityServiceInfo info) throws ReflectiveOperationException {
            int flags = UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES;
            try {
                Reflection.call(manager, "registerUiTestAutomationService",
                        new Class<?>[]{IBinder.class, clientType, AccessibilityServiceInfo.class, int.class, int.class},
                        owner, client, info, user, flags);
            } catch (NoSuchMethodException legacy) {
                Reflection.call(manager, "registerUiTestAutomationService",
                        new Class<?>[]{IBinder.class, clientType, AccessibilityServiceInfo.class, int.class},
                        owner, client, info, flags);
            }
        }

        void close() throws ReflectiveOperationException {
            try {
                if (registered != null) {
                    Reflection.call(manager, "unregisterUiTestAutomationService", new Class<?>[]{clientType}, registered);
                    registered = null;
                }
            } finally {
                if (relay != null) relay.stopCallbacks();
            }
        }
    }

    static final class CallbackRelay extends Binder {
        private final IBinder receiver;
        private volatile boolean callbacksStopped;

        CallbackRelay(IBinder receiver) { this.receiver = receiver; }

        @Override public IInterface queryLocalInterface(String descriptor) { return null; }

        void stopCallbacks() { callbacksStopped = true; }

        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            boolean callback = (flags & IBinder.FLAG_ONEWAY) != 0;
            if (callback && callbacksStopped) return true;
            try {
                return receiver.transact(code, data, reply, flags);
            } catch (RejectedExecutionException handlerStopped) {
                if (!callback) throw handlerStopped;
                // A local one-way Binder call can outlive UiAutomation's receiver looper.
                stopCallbacks();
                Log.d("FingerprintPay", "FP-A11Y-CALLBACK-STOPPED");
                return true;
            }
        }
    }

    private static final class Scan {
        final SystemWindowAccess.Window target;
        final int window;
        final Rect frame;
        final Rect[] keys = new Rect[10];
        final String[] keyIds = new String[10];
        final String[] keyResources = new String[10];
        final boolean flybird;
        final boolean jdVerification;
        final boolean unionPay;
        final boolean qq;
        final boolean weChatLite;
        final long deadline;
        Rect keyboard, confirm, keyArea = new Rect();
        final Rect editableKeys = new Rect();
        String inputId, keyboardId, confirmId, inputParent, confirmParent;
        String inputResource, keyboardResource, confirmationResource, jdTitleResource, backspaceResource;
        final Set<String> editableResources = new LinkedHashSet<>();
        final ArrayList<Rect> jdKeys = new ArrayList<>();
        final ArrayList<String> jdKeyIds = new ArrayList<>(), jdLabels = new ArrayList<>();
        Rect backspace;
        String inputKind;
        boolean jdTitle;
        int jdDelete = -1;
        Set<String> visitedAnchors;
        Set<String> qqDigitAnchors;
        Set<String> cachedLiteAnchors;
        int matchedCachedAnchors;
        int length = -1, digits, visited, editableControls;
        boolean ambiguous, ambiguousInput, ambiguousBackspace, password, longForm;

        Scan(SystemWindowAccess.Window target, AccessibilityNodeInfo root, long deadline) {
            this.target = target;
            this.window = root.getWindowId();
            this.frame = target.frame();
            flybird = "com.eg.android.AlipayGphone".equals(target.packageName) || "com.taobao.taobao".equals(target.packageName);
            unionPay = "com.unionpay".equals(target.packageName);
            qq = "com.tencent.mobileqq".equals(target.packageName);
            weChatLite = WeChatParallelCapture.PACKAGE.equals(target.packageName)
                    && WeChatParallelCapture.litePayment(target.activity);
            jdVerification = "com.jingdong.app.mall".equals(target.packageName)
                    && ("com.jdpay.verification.ContainerActivity".equals(target.activity)
                    || "com.jingdong.app.mall/com.jdpay.verification.ContainerActivity".equals(target.activity));
            this.deadline = deadline;
        }

        void read(AccessibilityNodeInfo node, String parent, String parentResource, int depth)
                throws ReflectiveOperationException {
            read(node, parent, parentResource, depth, false);
        }

        private void read(AccessibilityNodeInfo node, String parent, String parentResource, int depth, boolean inKeyboard)
                throws ReflectiveOperationException {
            if (depth > 64 || ++visited > (visitedAnchors == null ? 8192 : ANCHOR_NODE_LIMIT)
                    || Thread.currentThread().isInterrupted()
                    || SystemClock.elapsedRealtime() >= deadline) throw new IllegalStateException("Accessibility traversal limit exceeded");
            if (!node.isVisibleToUser() || node.getWindowId() != window || !samePackage(node, target)) return;
            if (visitedAnchors != null && !visitedAnchors.add(sourceId(node))) return;
            Rect area = new Rect();
            node.getBoundsInScreen(area);
            String resource = ControlAnchors.qualified(node.getViewIdResourceName(), target.packageName);
            if (!area.isEmpty() && frame.contains(area) && node.isEnabled()
                    && (cachedLiteAnchors == null || cachedLiteAnchors.contains(resource))) {
                if (cachedLiteAnchors != null) matchedCachedAnchors++;
                collect(node, resource, area, parent, parentResource, inKeyboard);
            }
            int children = node.getChildCount();
            String source = children == 0 ? null : sourceId(node);
            inKeyboard |= jdVerification && resource != null && resource.endsWith(":id/keyboard_buttons")
                    || qq && TextUtils.equals("android.widget.ScrollView", node.getClassName());
            if (resource == null) resource = parentResource;
            for (int index = children - 1; index >= 0; index--) {
                AccessibilityNodeInfo child = node.getChild(index);
                if (child == null) { ambiguous = true; continue; }
                try { read(child, source, resource, depth + 1, inKeyboard); }
                finally { child.recycle(); }
            }
        }

        private boolean keyboardResource(String id) {
            return id.equals("tenpay_num_keyboard") || id.equals("keyBoard_pay_pwd");
        }

        boolean selectingPaymentMethod(AccessibilityNodeInfo root) {
            // Both sheets replace the keypad. UnionPay 10.4.0 no longer exposes lv_card_list.
            String id = target.packageName + ":id/tv_title";
            List<AccessibilityNodeInfo> titles = root.findAccessibilityNodeInfosByViewId(id);
            try {
                Rect bounds = new Rect();
                for (AccessibilityNodeInfo title : titles) {
                    if (!title.isVisibleToUser() || title.getWindowId() != window || !samePackage(title, target)
                            || !id.equals(title.getViewIdResourceName()) || title.isEditable() || title.isPassword()) continue;
                    title.getBoundsInScreen(bounds);
                    if (bounds.isEmpty() || !frame.contains(bounds)) continue;
                    CharSequence text = title.getText();
                    if (text != null && ControlAnchors.unionPaySelector(text.toString().trim())) return true;
                }
                return false;
            } finally {
                for (AccessibilityNodeInfo title : titles) title.recycle();
            }
        }

        boolean readAnchors(AccessibilityNodeInfo root, String[] anchors, boolean prefetched) throws ReflectiveOperationException {
            visitedAnchors = new HashSet<>();
            if (prefetched) {
                // Independent ID queries can straddle a keypad rebuild. Use the prefetched
                // nodes from this window and accept only the requested resource IDs.
                cachedLiteAnchors = new HashSet<>(Arrays.asList(anchors));
                read(root, null, null, 0);
                return matchedCachedAnchors != 0;
            }
            if (qq) qqDigitAnchors = new HashSet<>(Arrays.asList(anchors));
            String paymentRoot = null;
            if (flybird && anchors.length > 1) {
                for (String anchor : anchors) {
                    if (!anchor.endsWith(":id/flybird_main_layout")) continue;
                    if (SystemClock.elapsedRealtime() >= deadline || Thread.currentThread().isInterrupted()) return false;
                    paymentRoot = anchor;
                    if (readMatches(root, anchor) == 1 && !longForm && ready()) {
                        Set<String> observed = new HashSet<>(Arrays.asList(keyResources));
                        observed.add(anchor);
                        observed.add(inputResource);
                        observed.add(keyboardResource);
                        if (observed.containsAll(Arrays.asList(anchors))) return true;
                    }
                    break;
                }
            }
            for (String anchor : anchors) {
                if (SystemClock.elapsedRealtime() >= deadline || Thread.currentThread().isInterrupted()) return false;
                if (!anchor.equals(paymentRoot)) readMatches(root, anchor);
            }
            if (inputId == null && (keyboard != null || digits == 10 || editableControls == 3)) {
                AccessibilityNodeInfo focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                if (focused != null) {
                    try { readAnchor(focused); }
                    finally { focused.recycle(); }
                }
                if (flybird && inputId == null && digits == 10) {
                    List<AccessibilityNodeInfo> counters = root.findAccessibilityNodeInfosByText("密码共6位");
                    try {
                        for (AccessibilityNodeInfo counter : counters) readAnchor(counter);
                    } finally { for (AccessibilityNodeInfo counter : counters) counter.recycle(); }
                }
            }
            return !visitedAnchors.isEmpty();
        }

        private int readMatches(AccessibilityNodeInfo root, String anchor) throws ReflectiveOperationException {
            List<AccessibilityNodeInfo> matches = root.findAccessibilityNodeInfosByViewId(anchor);
            int visibleMatches = 0;
            try {
                for (AccessibilityNodeInfo match : matches) {
                    if (!match.isVisibleToUser() || match.getWindowId() != window || !samePackage(match, target)) continue;
                    visibleMatches++;
                    if (flybird && anchor.endsWith(":id/au_num_1") && digits < 10) {
                        AccessibilityNodeInfo row = match.getParent();
                        if (row != null) {
                            try {
                                AccessibilityNodeInfo grid = row.getParent();
                                try { read(grid == null ? row : grid, null, null, 0); }
                                finally { if (grid != null) grid.recycle(); }
                            } finally { row.recycle(); }
                        }
                    }
                    if (!visitedAnchors.contains(sourceId(match))) readAnchor(match);
                }
            } finally {
                for (AccessibilityNodeInfo match : matches) match.recycle();
            }
            return visibleMatches;
        }

        private void readAnchor(AccessibilityNodeInfo node) throws ReflectiveOperationException {
            AccessibilityNodeInfo parent = node.getParent();
            try {
                read(node, parent == null ? null : sourceId(parent), parent == null ? null
                        : ControlAnchors.qualified(parent.getViewIdResourceName(), target.packageName), 0);
            } finally { if (parent != null) parent.recycle(); }
        }

        private void collect(AccessibilityNodeInfo node, String resource, Rect area, String parent, String parentResource,
                             boolean inKeyboard)
                throws ReflectiveOperationException {
            String id = resource == null ? "" : resource.substring(resource.lastIndexOf('/') + 1);
            CharSequence description = node.getContentDescription();
            if (jdVerification) {
                collectJd(node, area, resource, id, inKeyboard);
                return;
            }
            if (keyboardResource(id)) {
                if (keyboard != null) ambiguous = true;
                keyboard = area;
                keyboardId = sourceId(node);
                keyboardResource = resource;
            }
            boolean unionPayField = unionPay && "edit_pay_pwd".equals(id) && node.isClickable();
            boolean edit = (!unionPay || unionPayField) && node.isEditable() && node.isPassword();
            String inputCount = description == null ? "" : description.toString();
            boolean counter = flybird && inputCount.matches("密码共6位，已输入[0-6]位");
            boolean qqField = qqDigitAnchors != null && qqDigitAnchors.contains(resource) && node.isEditable()
                    && TextUtils.equals("android.widget.EditText", node.getClassName());
            if (edit || counter || qqField || unionPayField) {
                if (inputId != null) ambiguousInput = true;
                inputId = sourceId(node); inputParent = parent; password = edit;
                inputResource = resource == null ? parentResource : resource;
                longForm |= flybird && edit && (node.getInputType() & 15) == 1;
                if (!counter) {
                    inputKind = inputKind(node);
                    length = knownPasswordLength(node);
                } else length = inputCount.charAt(inputCount.length() - 2) - '0';
            }
            if (flybird && node.isClickable() && ("确定".contentEquals(node.getText() == null ? "" : node.getText())
                    || "确定".contentEquals(description == null ? "" : description))) {
                if (confirm != null) ambiguous = true;
                confirm = area; confirmId = sourceId(node); confirmParent = parent;
                confirmationResource = resource == null ? parentResource : resource;
            }
            if (flybird && id.startsWith("key_")) {
                editableKeys.union(area);
                if (parentResource != null) editableResources.add(parentResource);
                if (id.equals("key_enter")) editableControls |= 1;
                if (id.equals("key_123") || id.equals("key_ABC")) editableControls |= 2;
            }
            if (node.isClickable() && (ControlAnchors.backspace(id) || flybird && id.equals("key_del1")
                    || qq && (TextUtils.equals("删除", description) || TextUtils.equals("退格", description)))) {
                ambiguousBackspace |= backspace != null;
                backspace = area;
                backspaceResource = resource;
            }
            if (!node.isClickable() || !digitResource(node, resource, id, inKeyboard)) return;
            char label = digit(node.getText()), desc = digit(description);
            if (label == 0) label = desc;
            if (weChatLite) {
                char resourceDigit = id.charAt(id.length() - 1);
                if (label != 0 && label != resourceDigit || desc != 0 && desc != resourceDigit) {
                    ambiguous = true;
                    return;
                }
                label = resourceDigit;
            }
            if (label == 0 || desc != 0 && label != desc) return;
            int digit = label - '0';
            if (keys[digit] != null) { ambiguous = true; return; }
            for (Rect existing : keys) if (existing != null && Rect.intersects(existing, area)) { ambiguous = true; return; }
            keys[digit] = area;
            keyIds[digit] = sourceId(node);
            keyResources[digit] = resource;
            keyArea.union(area); digits++;
        }

        private boolean digitResource(AccessibilityNodeInfo node, String resource, String id, boolean inKeyboard) {
            switch (target.packageName) {
                case "com.tencent.mm": return id.matches("tenpay_keyboard_[0-9]");
                case "com.tencent.mobileqq":
                    if (!TextUtils.equals("android.widget.Button", node.getClassName())) return false;
                    if (qqDigitAnchors != null) return qqDigitAnchors.contains(resource);
                    return inKeyboard && digit(node.getText()) != 0
                            && TextUtils.equals(node.getText(), node.getContentDescription());
                case "com.eg.android.AlipayGphone":
                case "com.taobao.taobao": return id.matches("au_num_[0-9]");
                case "com.unionpay": return id.equals("digital_item");
                default: return false;
            }
        }

        private void collectJd(AccessibilityNodeInfo node, Rect area, String resource, String id, boolean inKeyboard)
                throws ReflectiveOperationException {
            switch (id) {
                case "jp_verifier_password_title":
                    if (jdTitle) ambiguous = true;
                    jdTitle = TextUtils.equals("请输入支付密码", node.getText());
                    jdTitleResource = resource;
                    break;
                case "jp_verifier_secure_pwd_input":
                    ambiguousInput |= inputId != null;
                    inputId = sourceId(node);
                    inputResource = resource;
                    inputKind = inputKind(node);
                    length = knownPasswordLength(node);
                    break;
                case "keyboard_buttons":
                    if (keyboard != null) ambiguous = true;
                    keyboard = area;
                    keyboardId = sourceId(node);
                    keyboardResource = resource;
                    break;
                case "delete_key":
                    if (inKeyboard && node.isClickable()) {
                        if (jdDelete >= 0) ambiguous = true;
                        jdDelete = jdKeys.size();
                        jdKeys.add(area);
                        jdKeyIds.add(sourceId(node));
                        jdLabels.add("");
                        backspace = area;
                    }
                    break;
                default:
                    if (inKeyboard && node.isClickable() && id.isEmpty() && jdKeys.size() < 12) {
                        char label = digit(node.getText()), description = digit(node.getContentDescription());
                        if (label != 0 && description != 0 && label != description) ambiguous = true;
                        jdKeys.add(area);
                        jdKeyIds.add(sourceId(node));
                        jdLabels.add(label == 0 && description == 0 ? "" : String.valueOf(label == 0 ? description : label));
                    }
            }
        }

        boolean ready() {
            if (ambiguous) return false;
            if (jdVerification) return jdTitle && keyboard != null && jdKeys.size() == (jdDelete < 0 ? 10 : 11);
            if (longForm) return !ambiguousInput && password
                    && confirm != null && inputParent != null && inputParent.equals(confirmParent)
                    && editableControls == 3 && !Rect.intersects(confirm, editableKeys);
            return digits == 10 && (keyboard == null || keyboard.contains(keyArea));
        }

        String incompleteReason() {
            if (ambiguous) return "AMBIGUOUS_CONTROLS";
            if (longForm && inputId == null) return "INPUT_NOT_FOUND";
            if (longForm) return "CONFIRMATION_UNAVAILABLE";
            if (!jdVerification && digits < 10) return "KEYPAD_INCOMPLETE";
            return "KEYPAD_INVALID";
        }

        Bundle result() {
            if (!ready()) return null;
            Bundle result = new Bundle();
            result.putString("inputId", ambiguousInput ? null : inputId);
            result.putString("keyboardId", keyboardId != null ? keyboardId : longForm ? inputId : keyIds[0]);
            result.putInt("length", ambiguousInput ? -1 : length);
            Rect keypad = longForm ? editableKeys : keyboard == null ? new Rect(keyArea) : keyboard;
            if (!longForm && !jdVerification && keyboard == null && !ambiguousBackspace && backspace != null)
                keypad.union(backspace);
            result.putParcelable("keyboard", keypad);
            result.putBoolean("editable", longForm);
            Set<String> anchors = new LinkedHashSet<>();
            if (keyboardResource != null) anchors.add(keyboardResource);
            if (!ambiguousInput && inputResource != null) anchors.add(inputResource);
            if (!ambiguousBackspace && backspace != null) {
                result.putParcelable("keypadDelete", backspace);
                if (backspaceResource != null) anchors.add(backspaceResource);
            }
            if (jdVerification) {
                result.putParcelableArrayList("geometryKeys", jdKeys);
                result.putStringArrayList("geometryKeyIds", jdKeyIds);
                result.putStringArrayList("geometryLabels", jdLabels);
                result.putInt("geometryDelete", jdDelete);
                anchors.add(jdTitleResource);
            } else if (longForm) {
                result.putParcelable("confirmation", confirm); result.putString("confirmationId", confirmId);
                if (confirmationResource != null) anchors.add(confirmationResource);
                anchors.addAll(editableResources);
            } else {
                result.putStringArray("keyIds", keyIds);
                for (int i = 0; i < keys.length; i++) result.putParcelable(Integer.toString(i), keys[i]);
                if (keyboardResource == null) java.util.Collections.addAll(anchors, keyResources);
            }
            result.putStringArray("controlAnchors", anchors.toArray(new String[0]));
            return result;
        }
    }

    private static String sourceId(AccessibilityNodeInfo node) throws ReflectiveOperationException {
        return Long.toString((Long) Reflection.call(node, "getSourceNodeId", new Class<?>[]{}));
    }

    private static boolean samePackage(AccessibilityNodeInfo node, SystemWindowAccess.Window target) {
        return node.getPackageName() != null && target.packageName.contentEquals(node.getPackageName());
    }

    private static AccessibilityNodeInfo rootOf(int connectionId, Object manager,
                                                SystemWindowAccess.Window target, long captureDeadline, long rootWait,
                                                boolean[] registered, boolean prefetch) throws ReflectiveOperationException {
        Object lock = Reflection.field(manager, "mLock");
        long deadline = Math.min(captureDeadline, SystemClock.elapsedRealtime() + rootWait);
        do {
            int windowId;
            synchronized (lock) {
                // The registry ties the exact client token to its current accessibility window ID.
                int user = target.uid / 100000;
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    Object registry = Reflection.field(manager, "mA11yWindowManager");
                    windowId = (Integer) Reflection.call(registry, "findWindowIdLocked",
                            new Class<?>[]{int.class, IBinder.class}, user, target.token);
                } else {
                    if ((Integer) Reflection.field(manager, "mCurrentUserId") != user) return null;
                    windowId = (Integer) Reflection.call(manager, "findWindowIdLocked",
                            new Class<?>[]{IBinder.class}, target.token);
                }
            }
            if (windowId >= 0) {
                registered[0] = true;
                AccessibilityWindowInfo window = AccessibilityWindowInfo.obtain();
                try {
                    Reflection.call(window, "setId", new Class<?>[]{int.class}, windowId);
                    Reflection.call(window, "setConnectionId", new Class<?>[]{int.class}, connectionId);
                    AccessibilityNodeInfo root = prefetch ? window.getRoot(
                            AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_HYBRID
                                    | AccessibilityNodeInfo.FLAG_PREFETCH_UNINTERRUPTIBLE) : window.getRoot();
                    if (root != null && root.getWindowId() == windowId && samePackage(root, target)) return root;
                    if (root != null) root.recycle();
                } finally { window.recycle(); }
            }
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining > 0) SystemClock.sleep(Math.min(16, remaining));
        } while (!Thread.currentThread().isInterrupted() && SystemClock.elapsedRealtime() < deadline);
        return null;
    }

    private static int knownPasswordLength(AccessibilityNodeInfo node) {
        if (!node.isEditable() || !node.isPassword()) return -1;
        if (android.os.Build.VERSION.SDK_INT >= 26 && node.isShowingHintText()) return 0;
        CharSequence text = node.getText();
        if (text != null) return text.length();

        // A framework EditText exposes navigation actions for a nonempty buffer even if text is masked.
        int kind = node.getInputType() & (InputType.TYPE_MASK_CLASS | InputType.TYPE_MASK_VARIATION);
        boolean numeric = kind == (InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        boolean textPassword = kind == (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD)
                && TextUtils.equals("android.widget.EditText", node.getClassName());
        int actions = node.getActions();
        int navigation = AccessibilityNodeInfo.ACTION_SET_SELECTION
                | AccessibilityNodeInfo.ACTION_NEXT_AT_MOVEMENT_GRANULARITY
                | AccessibilityNodeInfo.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY;
        return (numeric || textPassword)
                && (actions & AccessibilityNodeInfo.ACTION_SET_TEXT) != 0 && (actions & navigation) == 0
                && node.getMovementGranularities() == 0 && node.getTextSelectionStart() <= 0
                && node.getTextSelectionEnd() <= 0 ? 0 : -1;
    }

    private static String inputKind(AccessibilityNodeInfo node) {
        return (node.isEditable() ? "editable" : "view") + (node.isPassword() ? "-password" : "")
                + (node.getText() == null ? "-text-absent" : "-text-present")
                + "-type" + node.getInputType() + "-actions" + node.getActions();
    }

    private static char digit(CharSequence label) {
        if (label == null || label.length() != 1) return 0;
        char value = label.charAt(0);
        return value >= '0' && value <= '9' ? value : 0;
    }
}
