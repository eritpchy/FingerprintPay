package com.surcumference.fingerprint.runtime.bridge;

import android.app.ActivityManager;
import android.app.assist.AssistStructure;
import android.content.ComponentName;
import android.graphics.Rect;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.service.autofill.FillRequest;
import android.text.InputType;
import android.util.Log;
import android.view.View;
import android.view.autofill.AutofillValue;
import com.surcumference.fingerprint.bridge.BuildConfig;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.json.JSONObject;

public final class WeChatAutofill {
    private static final String PACKAGE = WeChatParallelCapture.PACKAGE;
    private static final String PAYMENT_ACTIVITY = "com.tencent.mm.framework.app.UIPageFragmentActivity";
    private static final String KEY_PREFIX = "tenpay_keyboard_";
    private static final int MAX_CAPTURE_MILLIS = 2500;
    private static final AtomicInteger BEST_TREE_KEYS = new AtomicInteger(-1);
    private static final ThreadPoolExecutor CAPTURE = new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> new Thread(task, "FingerprintPay-autofill"));

    private WeChatAutofill() { }

    static boolean hasLiteKeyAnchors(String[] anchors) {
        if (anchors == null || anchors.length < 10) return false;
        List<String> names = Arrays.asList(anchors);
        for (int digit = 0; digit < 10; digit++)
            if (!names.contains(PACKAGE + ":id/" + KEY_PREFIX + digit)) return false;
        return true;
    }

    static Bundle cachedControls(Bundle result) {
        if (result != null && result.getBoolean("validatedAnchors")) return result;
        if (result == null || !result.getBoolean(RuntimeProtocol.CONTROLS_WITHDRAWN))
            return RuntimeProtocol.capturePending("INCOMPLETE_CONTROLS");
        // A withdrawn keypad carries no controls that could authorize input.
        Bundle observation = new Bundle();
        observation.putBoolean(RuntimeProtocol.CONTROLS_WITHDRAWN, true);
        return observation;
    }

    static final class Capture {
        final SystemWindowAccess.Window target;
        final long generation;
        private final long started = SystemClock.elapsedRealtime();
        private final CaptureProgress progress = new CaptureProgress();
        private final FutureTask<Bundle> task;

        Capture(SystemWindowAccess windows, SystemWindowAccess.Window target, long generation, String[] anchors) {
            this.target = target;
            this.generation = generation;
            task = new FutureTask<>(() -> capture(windows, target, progress, started, anchors));
        }

        Bundle await() throws InterruptedException {
            try {
                if (task.isCancelled()) throw new CancellationException();
                CAPTURE.execute(task);
                long remaining = MAX_CAPTURE_MILLIS - (SystemClock.elapsedRealtime() - started);
                if (remaining <= 0) throw new TimeoutException();
                Bundle result = task.get(remaining, TimeUnit.MILLISECONDS);
                if (SystemClock.elapsedRealtime() - started >= MAX_CAPTURE_MILLIS) throw new TimeoutException();
                return result;
            } catch (RejectedExecutionException busy) {
                logUnavailable("busy", progress, started);
                return RuntimeProtocol.capturePending("AUTOFILL_BUSY");
            } catch (CancellationException canceled) {
                logUnavailable("canceled", progress, started);
            } catch (TimeoutException deadline) {
                logUnavailable("deadline", progress, started);
                return RuntimeProtocol.capturePending("AUTOFILL_TIMEOUT");
            } catch (ExecutionException failed) {
                logUnavailable(failed.getCause().getClass().getSimpleName(), progress, started);
            } finally {
                cancel();
            }
            return null;
        }

        void cancel() { task.cancel(true); }
    }

    private static Bundle capture(SystemWindowAccess windows, SystemWindowAccess.Window target,
                                  CaptureProgress progress, long started, String[] anchors) throws Exception {
        CompletableFuture<Bundle> data = new CompletableFuture<>();
        try {
            IBinder token = windows.activityToken(target);
            if (token == null) {
                logUnavailable("missing-token", progress, started);
                return null;
            }
            progress.step = "request";
            if (!request(token, data)) {
                logUnavailable("rejected", progress, started);
                return RuntimeProtocol.capturePending("AUTOFILL_REQUEST_REJECTED");
            }
            progress.step = "callback";
            Bundle extras = data.get();
            boolean hasStructure = extras != null && extras.containsKey("structure");
            Log.d("FingerprintPay", "FP320-AUTOFILL-CALLBACK structure=" + hasStructure
                    + " elapsedMs=" + (SystemClock.elapsedRealtime() - started));
            if (!hasStructure) {
                logUnavailable("no-structure", progress, started);
                return null;
            }
            progress.step = "structure";
            Bundle result = decode(windows, target, token, extras, progress, anchors);
            if (result == null || result.getBoolean("incomplete")) logUnavailable("incomplete", progress, started);
            return result;
        } finally {
            data.cancel(false);
        }
    }

    private static final class CaptureProgress {
        volatile String step = "activity-token";
    }

    private static void logUnavailable(String result, CaptureProgress progress, long started) {
        Log.i("FingerprintPay", "FP320-AUTOFILL-UNAVAILABLE result=" + result + " step=" + progress.step
                + " elapsedMs=" + (SystemClock.elapsedRealtime() - started));
    }

    private static boolean request(IBinder token, CompletableFuture<Bundle> data) throws ReflectiveOperationException {
        boolean oreo = Build.VERSION.SDK_INT < 28;
        boolean legacyManager = Build.VERSION.SDK_INT < 29;
        Class<?> receiverType = Class.forName(oreo ? "com.android.internal.os.IResultReceiver" : "android.app.IAssistDataReceiver");
        Class<?> contract = Class.forName(legacyManager ? "android.app.IActivityManager" : "android.app.IActivityTaskManager");
        Class<?> manager = legacyManager ? ActivityManager.class : Class.forName("android.app.ActivityTaskManager");
        Object service = manager.getMethod("getService").invoke(null);
        Object callback = oreo ? resultReceiver(receiverType, data) : receiver(receiverType, data);
        return Boolean.TRUE.equals(contract.getMethod("requestAutofillData", receiverType, Bundle.class, IBinder.class, int.class)
                .invoke(service, callback, Bundle.EMPTY, token, FillRequest.FLAG_MANUAL_REQUEST));
    }

    private static Object resultReceiver(Class<?> type, CompletableFuture<Bundle> data) throws ReflectiveOperationException {
        ResultReceiver receiver = new ResultReceiver(null) {
            @Override protected void onReceiveResult(int resultCode, Bundle extras) { data.complete(extras); }
        };
        Parcel parcel = Parcel.obtain();
        try {
            receiver.writeToParcel(parcel, 0);
            parcel.setDataPosition(0);
            return Class.forName(type.getName() + "$Stub").getMethod("asInterface", IBinder.class)
                    .invoke(null, parcel.readStrongBinder());
        } finally {
            parcel.recycle();
        }
    }

    private static Bundle decode(SystemWindowAccess windows, SystemWindowAccess.Window target, IBinder token,
                                 Bundle extras, CaptureProgress progress, String[] anchors) throws ReflectiveOperationException {
        AssistStructure structure = extras == null ? null : extras.getParcelable("structure");
        ComponentName activity = target.activity.contains("/") ? ComponentName.unflattenFromString(target.activity)
                : new ComponentName(PACKAGE, target.activity);
        if (structure == null || activity == null || !activity.equals(structure.getActivityComponent())) return null;
        boolean compatibleActivity = PAYMENT_ACTIVITY.equals(activity.getClassName());
        boolean litePayment = WeChatParallelCapture.litePayment(activity.getClassName());
        int windowsCount = structure.getWindowNodeCount();
        if (windowsCount > 16) return null;
        progress.step = "controls";
        Summary summary = null;
        Bundle result = null;
        if (anchors != null && !litePayment) {
            try {
                summary = AnchorSearch.find(structure, target, compatibleActivity, anchors);
                if (summary != null) result = summary.result();
            } catch (ArithmeticException | IllegalArgumentException invalidAnchor) {
                summary = null;
            }
        }
        if (result != null) {
            result.putBoolean("validatedAnchors", true);
        } else {
            summary = new Summary(target.frame(), compatibleActivity, litePayment);
            for (int i = 0; i < windowsCount; i++) {
                AssistStructure.WindowNode window = structure.getWindowNodeAt(i);
                if (window.getDisplayId() == target.displayId)
                    summary.visit(window.getRootViewNode(), window.getLeft(), window.getTop(), false, false, true, 0);
            }
            result = summary.result();
            if (result == null) result = summary.incomplete();
            else if (litePayment && anchors != null && Arrays.asList(anchors)
                    .containsAll(Arrays.asList(summary.liteResources))) result.putBoolean("validatedAnchors", true);
        }
        if (BuildConfig.WECHAT_AUTOFILL_TREE) result.putBundle("paymentGeometry", summary.geometry());
        if (BuildConfig.WECHAT_AUTOFILL_TREE && target.uid / 100000 == 0 && compatibleActivity
                && BEST_TREE_KEYS.get() < 10 && summary.mappedKeys() > BEST_TREE_KEYS.get()) {
            progress.step = "tree";
            NodeTree tree = new NodeTree();
            for (int i = 0; i < windowsCount && !tree.truncated; i++) {
                AssistStructure.WindowNode window = structure.getWindowNodeAt(i);
                if (window.getDisplayId() == target.displayId) tree.visitWindow(window, i);
            }
            if (tree.count > 0) {
                result.putString("autofillTree", tree.rows.toString());
                result.putString("treeColumns", NodeTree.COLUMNS);
                result.putString("treeWindowColumns", NodeTree.WINDOW_COLUMNS);
                result.putString("treeWindows", tree.windows.toString());
                result.putString("treeFlagBits", NodeTree.FLAG_BITS);
                result.putString("treeInputMatch", summary.inputMatch);
                result.putBoolean("treeTruncated", tree.truncated);
                result.putLong("treeTimeMs", System.currentTimeMillis());
                result.putInt("treeMappedKeys", summary.mappedKeys());
            }
        }
        progress.step = "activity-after";
        if (!token.equals(windows.activityToken(target))) return null;
        if (result.getBoolean("incomplete")) {
            progress.step = "controls";
            Log.i("FingerprintPay", "FP320-AUTOFILL-CONTROLS passwordFound=" + result.getBoolean("inputIdentified")
                    + " passwordCandidates=" + summary.candidates.size()
                    + " visitedNodes=" + summary.visited + " windows=" + summary.window
                    + " blocked=" + summary.assistBlocked + " liteContent=" + summary.liteContent
                    + " liteKeyPresent=" + summary.liteKeyPresent
                    + " keyboardFound=" + result.getBoolean("keyboardIdentified")
                    + " mappedKeys=" + result.getInt("mappedKeys") + " missingKeys=" + (10 - result.getInt("mappedKeys"))
                    + " ambiguous=" + result.getBoolean("ambiguous"));
        }
        return result;
    }

    private static final class AnchorSearch {
        private final AssistStructure.ViewNode[] lineage = new AssistStructure.ViewNode[65];
        private final Located[] inputs;
        private final boolean compatible;
        private Located keyboard;
        private int visited;
        private boolean invalid;

        private AnchorSearch(int windows, boolean compatible) {
            inputs = new Located[windows];
            this.compatible = compatible;
        }

        static Summary find(AssistStructure structure, SystemWindowAccess.Window target, boolean compatible,
                            String[] names) {
            java.util.List<String> anchors = java.util.Arrays.asList(names);
            AnchorSearch search = new AnchorSearch(structure.getWindowNodeCount(), compatible);
            for (int i = 0; i < search.inputs.length; i++) {
                AssistStructure.WindowNode window = structure.getWindowNodeAt(i);
                if (window.getDisplayId() == target.displayId)
                    search.visit(window.getRootViewNode(), window, i, false, 0);
            }
            Located keys = search.keyboard;
            if (search.invalid || keys == null || keys.depth == 0 || !anchors.contains(anchorResource(keys.node))) return null;
            Located input = search.inputs[keys.window];
            if (input == null || !anchors.contains(anchorResource(input.node))) return null;
            Summary result = new Summary(target.frame(), compatible);
            result.window = keys.window + 1;
            result.visit(keys.node, keys.left, keys.top, false, false, keys.untransformed, keys.depth);
            if (result.visited + search.visited - 1 > 8192) return null;
            result.recordPasswordCandidate(input.node, input.node.getClassName(),
                    Math.addExact(input.left, input.node.getLeft()), Math.addExact(input.top, input.node.getTop()),
                    input.inForm, input.untransformed);
            return result;
        }

        private void visit(AssistStructure.ViewNode node, AssistStructure.WindowNode origin,
                           int window, boolean form, int depth) {
            if (invalid) return;
            if (node == null || depth == lineage.length || ++visited > 2048) {
                invalid = true;
                return;
            }
            if (node.getVisibility() != View.VISIBLE) return;
            if ("tenpay_num_keyboard".equals(node.getIdEntry())) {
                if (keyboard != null) invalid = true;
                else keyboard = locate(node, origin, window, form, depth);
                return;
            }
            if (inputs[window] == null) {
                String type = node.getClassName();
                form |= type != null && type.endsWith(".EditHintPasswdView");
                if (Summary.matchesPassword(node, type, form, compatible) && node.isEnabled()
                        && !node.isAssistBlocked() && node.getAutofillId() != null)
                    inputs[window] = locate(node, origin, window, form, depth);
            }
            lineage[depth] = node;
            for (int i = 0; i < node.getChildCount() && !invalid; i++)
                visit(node.getChildAt(i), origin, window, form, depth + 1);
        }

        private Located locate(AssistStructure.ViewNode node, AssistStructure.WindowNode origin,
                               int window, boolean form, int depth) {
            int x = origin.getLeft(), y = origin.getTop();
            boolean untransformed = true;
            for (int i = 0; i < depth; i++) {
                AssistStructure.ViewNode parent = lineage[i];
                x = Math.subtractExact(Math.addExact(x, parent.getLeft()), parent.getScrollX());
                y = Math.subtractExact(Math.addExact(y, parent.getTop()), parent.getScrollY());
                untransformed &= identityTransform(parent);
            }
            return new Located(node, x, y, window, depth, form, !compatible || untransformed && identityTransform(node));
        }
    }

    private static final class Located {
        final AssistStructure.ViewNode node;
        final int left, top, window, depth;
        final boolean inForm, untransformed;

        Located(AssistStructure.ViewNode node, int left, int top, int window, int depth, boolean inForm,
                boolean untransformed) {
            this.node = node; this.left = left; this.top = top; this.window = window;
            this.depth = depth; this.inForm = inForm; this.untransformed = untransformed;
        }
    }

    private static boolean identityTransform(AssistStructure.ViewNode node) {
        android.graphics.Matrix transform = node.getTransformation();
        return transform == null || transform.isIdentity();
    }

    private static String anchorResource(AssistStructure.ViewNode node) {
        return ControlAnchors.qualified(NodeTree.resourceName(node), PACKAGE);
    }

    private static IInterface receiver(Class<?> type, CompletableFuture<Bundle> data) {
        String descriptor = type.getName();
        Binder endpoint = new Binder() {
            @Override protected boolean onTransact(int code, Parcel parcel, Parcel reply, int flags)
                    throws android.os.RemoteException {
                if (code != IBinder.FIRST_CALL_TRANSACTION) return super.onTransact(code, parcel, reply, flags);
                parcel.enforceInterface(descriptor);
                if (!data.isDone()) data.complete(parcel.readInt() == 0 ? null : Bundle.CREATOR.createFromParcel(parcel));
                return true;
            }
        };
        IInterface callback = (IInterface) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "asBinder": return endpoint;
                        case "onHandleAssistData": data.complete((Bundle) args[0]); return null;
                        case "onHandleAssistScreenshot": return null;
                        case "equals": return proxy == args[0];
                        case "hashCode": return System.identityHashCode(proxy);
                        case "toString": return descriptor;
                        default: throw new UnsupportedOperationException(method.getName());
                    }
                });
        endpoint.attachInterface(callback, descriptor);
        return callback;
    }

    static void claimTree(Bundle result) {
        if (!BuildConfig.WECHAT_AUTOFILL_TREE || result == null || !result.containsKey("autofillTree")) return;
        int mappedKeys = result.getInt("treeMappedKeys");
        if (mappedKeys <= BEST_TREE_KEYS.getAndAccumulate(mappedKeys, Math::max)) {
            result.remove("autofillTree");
            return;
        }
        long time = result.getLong("treeTimeMs");
        String[] rows = result.getString("autofillTree").split("\n");
        Log.i("FingerprintPay", "WECHAT-AUTOFILL-TREE time=" + time + " nodes=" + rows.length
                + " keys=" + mappedKeys + " truncated=" + result.getBoolean("treeTruncated"));
        Log.i("FingerprintPay", "WECHAT-AUTOFILL-COLUMNS time=" + time + " " + result.getString("treeColumns")
                + " flags=" + result.getString("treeFlagBits"));
        for (String window : result.getString("treeWindows").split("\n"))
            Log.i("FingerprintPay", "WECHAT-AUTOFILL-WINDOW time=" + time + " " + window);
        for (int i = 0; i < rows.length; i++)
            Log.i("FingerprintPay", "WECHAT-AUTOFILL-NODE time=" + time + " node=" + (i + 1) + " " + rows[i]);
    }

    static final class NodeTree {
        static final String COLUMNS = "parent,className,resourceId,autofillType,window,resourceInt,inputType,visibility,"
                + "flags,left,top,width,height,scrollX,scrollY,screenLeft,screenTop,importantForAutofill,hintCount";
        static final String WINDOW_COLUMNS = "window,displayId,left,top,width,height";
        static final String FLAG_BITS = "enabled,focusable,focused,clickable,autofillIdPresent,textValuePresent,assistBlocked,"
                + "transformationPresent,nonIdentityTransformation";
        private static final Pattern NAME = Pattern.compile("[\\w.$:/-]+");
        final StringBuilder rows = new StringBuilder();
        final StringBuilder windows = new StringBuilder();
        int count;
        boolean truncated;

        void visitWindow(AssistStructure.WindowNode window, int index) {
            windows.append('[').append(index).append(',').append(window.getDisplayId()).append(',')
                    .append(window.getLeft()).append(',').append(window.getTop()).append(',')
                    .append(window.getWidth()).append(',').append(window.getHeight()).append("]\n");
            visit(window.getRootViewNode(), 0, 0, index, window.getLeft(), window.getTop());
        }

        void visit(AssistStructure.ViewNode node, int parent, int depth, int window, long left, long top) {
            if (node == null || truncated) return;
            if (depth > 64) { truncated = true; return; }
            long x = left + node.getLeft(), y = top + node.getTop();
            if (node.isAssistBlocked()) {
                add(parent, null, null, 0, window, -1, 0, node.getVisibility(), 64,
                        node.getLeft(), node.getTop(), node.getWidth(), node.getHeight(), node.getScrollX(), node.getScrollY(),
                        x, y, -1, 0);
                return;
            }
            String[] hints = node.getAutofillHints();
            int important = Build.VERSION.SDK_INT >= 28 ? node.getImportantForAutofill() : -1;
            int index = add(parent, node.getClassName(), resourceName(node), node.getAutofillType(),
                    window, node.getId(), node.getInputType(), node.getVisibility(), flags(node), node.getLeft(), node.getTop(),
                    node.getWidth(), node.getHeight(), node.getScrollX(), node.getScrollY(), x, y, important,
                    hints == null ? 0 : hints.length);
            if (index == 0) return;
            for (int i = 0; i < node.getChildCount() && !truncated; i++)
                visit(node.getChildAt(i), index, depth + 1, window, x - node.getScrollX(), y - node.getScrollY());
        }

        private static int flags(AssistStructure.ViewNode node) {
            AutofillValue value = node.getAutofillValue();
            android.graphics.Matrix matrix = node.getTransformation();
            return (node.isEnabled() ? 1 : 0)
                    | (node.isFocusable() ? 2 : 0)
                    | (node.isFocused() ? 4 : 0)
                    | (node.isClickable() ? 8 : 0)
                    | (node.getAutofillId() != null ? 16 : 0)
                    | (value != null && value.isText() ? 32 : 0)
                    | (matrix != null ? 128 : 0)
                    | (matrix != null && !matrix.isIdentity() ? 256 : 0);
        }

        private static String resourceName(AssistStructure.ViewNode node) {
            String entry = node.getIdEntry(), type = node.getIdType(), pkg = node.getIdPackage();
            if (entry == null || type == null || pkg == null) return entry;
            return pkg + ":" + type + "/" + entry;
        }

        int add(int parent, String type, String resource, int autofillType, long... properties) {
            if (count >= 512) { truncated = true; return 0; }
            StringBuilder row = new StringBuilder().append('[').append(parent).append(',')
                    .append(name(type)).append(',').append(name(resource)).append(',').append(autofillType);
            for (long property : properties) row.append(',').append(property);
            row.append(']');
            if (rows.length() + row.length() + 1 > 32000) { truncated = true; return 0; }
            rows.append(row).append('\n');
            return ++count;
        }

        private static String name(String value) {
            if (value == null || value.length() > 256 || !NAME.matcher(value).matches()) return "null";
            return JSONObject.quote(value);
        }
    }

    private static final class PasswordCandidate {
        final AssistStructure.ViewNode node;
        final Rect bounds;
        final boolean nativeForm;
        final int window;

        PasswordCandidate(AssistStructure.ViewNode node, Rect bounds, boolean nativeForm, int window) {
            this.node = node;
            this.bounds = bounds;
            this.nativeForm = nativeForm;
            this.window = window;
        }

    }

    private static final class Summary {
        private final Rect frame;
        private final boolean compatibleActivity;
        private final String[] liteResources;
        private final Rect[] digits = new Rect[10];
        private final boolean[] resources = new boolean[10];
        private final ArrayList<PasswordCandidate> candidates = new ArrayList<>();
        private Rect keyboard, backspace;
        private String keyboardId, inputId, keyboardResource;
        private String liteKeyId;
        private PasswordCandidate selected;
        private int window, keyboardWindow;
        private int liteKeyWindow, backspaceWindow;
        private boolean keyboardUntransformed, keysUntransformed = true;
        private String inputMatch = "none";
        private int inputLength = -1, visited;
        private boolean ambiguous, ambiguousBackspace;
        private boolean liteContent, liteKeyPresent, assistBlocked;

        Summary(Rect frame, boolean compatibleActivity) {
            this(frame, compatibleActivity, false);
        }

        Summary(Rect frame, boolean compatibleActivity, boolean litePayment) {
            this.frame = frame;
            this.compatibleActivity = compatibleActivity;
            this.liteResources = litePayment ? new String[10] : null;
        }

        void visit(AssistStructure.ViewNode node, int left, int top, boolean insideKeyboard,
                   boolean insidePasswordForm, boolean untransformed, int depth) {
            if (node == null || depth > 64 || ++visited > 8192) throw new IllegalArgumentException("Invalid Autofill tree");
            if (node.getVisibility() != View.VISIBLE) return;
            if (depth == 0) window++;
            if ((compatibleActivity || liteResources != null) && untransformed) untransformed = identityTransform(node);
            int x = Math.addExact(left, node.getLeft()), y = Math.addExact(top, node.getTop());
            String id = node.getIdEntry();
            String type = node.getClassName();
            if (liteResources != null) {
                assistBlocked |= node.isAssistBlocked();
                liteKeyPresent |= id != null && id.startsWith(KEY_PREFIX);
                liteContent |= depth > 0 && node.getWidth() > 0 && node.getHeight() > 0
                        && Rect.intersects(frame, bounds(node, x, y));
            }
            insidePasswordForm |= type != null && type.endsWith(".EditHintPasswdView");
            if ("tenpay_num_keyboard".equals(id)) {
                if (keyboard != null) ambiguous = true;
                keyboard = bounds(node, x, y);
                keyboardId = identity(node);
                keyboardResource = anchorResource(node);
                keyboardWindow = window;
                keyboardUntransformed = untransformed;
                insideKeyboard = true;
            } else if ((insideKeyboard || liteResources != null) && id != null && id.startsWith(KEY_PREFIX)
                    && id.length() == KEY_PREFIX.length() + 1 && node.isEnabled() && node.isClickable()) {
                int resourceDigit = id.charAt(KEY_PREFIX.length()) - '0';
                if (ControlAnchors.backspace(id) && untransformed) {
                    ambiguousBackspace |= backspace != null;
                    backspace = bounds(node, x, y);
                    backspaceWindow = window;
                }
                if (resourceDigit >= 0 && resourceDigit < 10) {
                    int label = digitLabel(node, 0);
                    if (liteResources != null) {
                        String resource = anchorResource(node);
                        if (!(PACKAGE + ":id/" + id).equals(resource) || label == -2 || label >= 0 && label != resourceDigit
                                || liteKeyWindow != 0 && window != liteKeyWindow) {
                            ambiguous = true;
                            return;
                        }
                        label = resourceDigit;
                        liteResources[resourceDigit] = resource;
                        liteKeyWindow = window;
                        if (liteKeyId == null) liteKeyId = identity(node);
                    }
                    if (label < 0 || resources[resourceDigit] || digits[label] != null) ambiguous = true;
                    else {
                        resources[resourceDigit] = true;
                        digits[label] = bounds(node, x, y);
                        keysUntransformed &= untransformed;
                    }
                }
            } else if (!insideKeyboard && node.isEnabled() && !node.isAssistBlocked()) {
                recordPasswordCandidate(node, type, x, y, insidePasswordForm, untransformed);
            }
            int childLeft = Math.subtractExact(x, node.getScrollX()), childTop = Math.subtractExact(y, node.getScrollY());
            for (int i = 0; i < node.getChildCount(); i++)
                visit(node.getChildAt(i), childLeft, childTop, insideKeyboard, insidePasswordForm, untransformed, depth + 1);
        }

        private void recordPasswordCandidate(AssistStructure.ViewNode node, String type, int x, int y,
                                             boolean insidePasswordForm, boolean untransformed) {
            boolean editText = passwordEditText(node, type);
            boolean nativeForm = nativePasswordForm(type, insidePasswordForm, editText);
            if (nativeForm || autofillPasswordField(node, compatibleActivity, editText))
                candidates.add(new PasswordCandidate(node, untransformed ? bounds(node, x, y) : null, nativeForm, window));
        }

        private static boolean matchesPassword(AssistStructure.ViewNode node, String type, boolean inForm, boolean compatible) {
            boolean editText = passwordEditText(node, type);
            return nativePasswordForm(type, inForm, editText) || autofillPasswordField(node, compatible, editText);
        }

        private static boolean passwordEditText(AssistStructure.ViewNode node, String type) {
            return "android.widget.EditText".equals(type) && passwordType(node.getInputType());
        }

        private static boolean nativePasswordForm(String type, boolean inForm, boolean editText) {
            return inForm && (editText || type != null && type.endsWith(".TenpaySecureEditText"));
        }

        private static boolean autofillPasswordField(AssistStructure.ViewNode node, boolean compatible, boolean editText) {
            return compatible && editText && node.getAutofillType() == View.AUTOFILL_TYPE_TEXT;
        }

        private PasswordCandidate selectPasswordCandidate() {
            for (PasswordCandidate candidate : candidates) {
                if (candidate.window == keyboardWindow && candidate.node.getAutofillId() != null) return candidate;
            }
            return null;
        }

        int mappedKeys() {
            int mappedKeys = 0;
            for (Rect digit : digits) if (digit != null) mappedKeys++;
            return mappedKeys;
        }

        Bundle incomplete() {
            boolean passwordFound = selectPasswordCandidate() != null;
            int keys = mappedKeys();
            Bundle details = new Bundle();
            details.putBoolean("incomplete", true);
            details.putInt("visitedNodes", visited);
            details.putInt("mappedKeys", keys);
            details.putBoolean("keyboardIdentified", keyboardId != null);
            details.putBoolean("inputIdentified", passwordFound);
            details.putBoolean("inputLengthKnown", inputLength >= 0 && inputLength <= 6);
            details.putBoolean("ambiguous", ambiguous);
            // Autofill may report framework classes for Flutter content. A bare root is inconclusive.
            if (window == 1 && liteContent && !assistBlocked && !liteKeyPresent && keyboard == null && !ambiguous)
                details.putBoolean(RuntimeProtocol.CONTROLS_WITHDRAWN, true);
            if (!ambiguous && (keyboardId == null || keys < 10))
                details.putString(RuntimeProtocol.CAPTURE_RETRY, "INCOMPLETE_CONTROLS");
            return details;
        }

        Bundle result() {
            if (liteResources != null) {
                if (backspace != null) {
                    ambiguousBackspace |= backspaceWindow != liteKeyWindow || !frame.contains(backspace);
                    for (Rect digit : digits) ambiguousBackspace |= digit != null && Rect.intersects(digit, backspace);
                }
                if (keyboard == null && liteKeyId != null && mappedKeys() == 10) {
                    keyboard = new Rect();
                    for (Rect digit : digits) keyboard.union(digit);
                    if (!ambiguousBackspace && backspace != null) keyboard.union(backspace);
                    keyboardId = liteKeyId;
                    keyboardWindow = liteKeyWindow;
                    keyboardUntransformed = true;
                }
                if (keyboardWindow != liteKeyWindow) return null;
            }
            if (ambiguous || keyboard == null || keyboard.isEmpty() || !frame.contains(keyboard) || keyboardId == null)
                return null;
            Bundle result = new Bundle();
            for (int i = 0; i < digits.length; i++) {
                Rect digit = digits[i];
                if (digit == null || digit.isEmpty() || !keyboard.contains(digit)) return null;
                for (int j = 0; j < i; j++) if (Rect.intersects(digit, digits[j])) return null;
                result.putParcelable(Integer.toString(i), digit);
            }
            if (!keyboardUntransformed || !keysUntransformed) return null;
            selected = selectPasswordCandidate();
            if (selected != null) {
                inputId = identity(selected.node);
                inputLength = textLength(selected.node);
                if (inputId != null) inputMatch = selected.nativeForm ? "native-form" : "autofill-edit-text";
            }
            result.putString("keyboardId", keyboardId);
            result.putParcelable("keyboard", keyboard);
            result.putString("inputId", inputId);
            result.putInt("length", inputLength);
            if (!ambiguousBackspace && backspace != null && backspaceWindow == keyboardWindow && keyboard.contains(backspace))
                result.putParcelable("keypadDelete", backspace);
            result.putBoolean("inputIdentified", inputId != null);
            result.putBoolean("inputLengthKnown", inputLength >= 0 && inputLength <= 6);
            result.putStringArray("controlAnchors", liteResources == null
                    ? new String[]{selected == null ? null : anchorResource(selected.node), keyboardResource} : liteResources);
            return result;
        }

        Bundle geometry() {
            Bundle result = new Bundle();
            result.putString("inputMatch", inputMatch);
            result.putInt("passwordCandidates", candidates.size());
            result.putBoolean("candidateAutofillIdPresent", inputId != null);
            result.putBoolean("candidateFocused", selected != null && selected.node.isFocused());
            result.putInt("candidateInputType", selected == null ? 0 : selected.node.getInputType());
            result.putBoolean("candidateTextValuePresent", inputLength >= 0);
            result.putBoolean("keyboardUntransformed", keyboardUntransformed && keysUntransformed);
            if (selected != null && selected.bounds != null) result.putString("inputBounds", selected.bounds.toShortString());
            if (keyboard != null) result.putString("keyboardBounds", keyboard.toShortString());
            result.putString("windowBounds", frame.toShortString());
            return result;
        }

        private static int textLength(AssistStructure.ViewNode node) {
            AutofillValue value = node.getAutofillValue();
            if (value != null && value.isText()) return value.getTextValue().length();
            CharSequence text = node.getText();
            return text == null || text.length() == 0 ? -1 : text.length();
        }

        private static int digitLabel(AssistStructure.ViewNode node, int depth) {
            if (node == null || node.getVisibility() != View.VISIBLE) return -1;
            if (depth > 8) return -2;
            int found = digit(node.getText());
            int description = digit(node.getContentDescription());
            if (found >= 0 && description >= 0 && found != description) return -2;
            if (found < 0) found = description;
            for (int i = 0; i < node.getChildCount(); i++) {
                int child = digitLabel(node.getChildAt(i), depth + 1);
                if (child == -2 || child >= 0 && found >= 0 && child != found) return -2;
                if (child >= 0) found = child;
            }
            return found;
        }

        private static int digit(CharSequence label) {
            if (label == null || label.length() != 1) return -1;
            int value = label.charAt(0) - '0';
            return value >= 0 && value < 10 ? value : -1;
        }

        private static boolean passwordType(int inputType) {
            int type = inputType & (InputType.TYPE_MASK_CLASS | InputType.TYPE_MASK_VARIATION);
            return type == (InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD)
                    || type == (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD)
                    || type == InputType.TYPE_TEXT_VARIATION_PASSWORD;
        }

        private static Rect bounds(AssistStructure.ViewNode node, int x, int y) {
            return new Rect(x, y, Math.addExact(x, node.getWidth()), Math.addExact(y, node.getHeight()));
        }

        private static String identity(AssistStructure.ViewNode node) {
            return node.getAutofillId() == null ? null : node.getAutofillId().toString();
        }
    }
}
