package com.surcumference.fingerprint.runtime.worker;

import android.content.Context;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;
import com.surcumference.fingerprint.runtime.bridge.WeChatParallelCapture;
import com.surcumference.fingerprint.runtime.core.*;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class PaymentSnapshots implements AutoCloseable {
    private final WindowCapture capture;
    private final WorkerBridge bridge;
    private final Context context;
    private String stage = "idle", inputState = "UNKNOWN";
    private String failure = "none";
    private long duration, captureMillis, parseMillis;
    private long probeMillis, binaryMillis, selectorMillis;
    private int keyCount, captureBytes;
    private IBinder reportedWindow;
    private String reportedCode;
    private long reportedAt;
    private String lastInput;
    private long inputRevision;
    private long appVersion;
    private WindowIdentity textWindow;
    private WindowIdentity accessibilityWindow;
    private WindowIdentity parallelWindow;
    private WindowIdentity reportedRouteWindow;
    private String reportedRouteReason;
    private CapturePath parallelPath;
    private ThreadPoolExecutor parallelPool;
    private long captureAttempt;
    private PaymentPresentation presentation, paymentPresentation;
    private Set<String> inputs = Collections.emptySet(), selectors = Collections.emptySet();
    org.json.JSONObject status() throws org.json.JSONException {
        return new org.json.JSONObject().put("stage", stage).put("input", inputState).put("keys", keyCount)
                .put("failure", failure).put("durationMs", duration).put("captureMs", captureMillis).put("captureBytes", captureBytes)
                .put("parseMs", parseMillis).put("watchProbeMs", probeMillis)
                .put("watchBinaryMs", binaryMillis).put("selectorReadMs", selectorMillis);
    }
    private final NativePaymentAdapter adapter = new NativePaymentAdapter();
    PaymentSnapshots(WorkerBridge bridge, Context context) {
        this(bridge, context, new WindowCapture(bridge));
    }

    private PaymentSnapshots(WorkerBridge bridge, Context context, WindowCapture capture) {
        this.bridge = bridge; this.context = context; this.capture = capture;
    }

    long watchDelayMillis(boolean confirmingWithdrawal, boolean returning) {
        return confirmingWithdrawal ? Math.max(0, 100 - binaryMillis)
                : returning ? Math.max(100, binaryMillis * 2)
                : Math.max(250, Math.min(750, binaryMillis * 5));
    }

    void confirmPresentation() { paymentPresentation = presentation; }

    boolean capturedPaymentMethodList() { return "payment-methods".equals(stage); }

    Set<String> controls(String container) {
        Set<String> result = new HashSet<>(inputs);
        result.addAll(Arrays.asList(container.split(":")));
        return java.util.Collections.unmodifiableSet(result);
    }

    static final class Probe {
        final PaymentPresentation presentation;
        final boolean selecting, payment;
        final PaymentSnapshot snapshot;
        Probe(PaymentPresentation presentation, boolean selecting, boolean payment) {
            this(presentation, selecting, payment, null);
        }
        Probe(PaymentPresentation presentation, boolean selecting, boolean payment, PaymentSnapshot snapshot) {
            this.presentation = presentation; this.selecting = selecting; this.payment = payment; this.snapshot = snapshot;
        }
    }

    Probe probe(WorkerBridge.Target target, long credentialVersion) throws Exception {
        if (!WeChatParallelCapture.supports(target.identity.packageName)) return probeNative(target, credentialVersion, false);
        long started = SystemClock.elapsedRealtime();
        long attempt = ++captureAttempt;
        PaymentSnapshots nativeCapture = fork();
        nativeCapture.appVersion = appVersion;
        nativeCapture.presentation = presentation;
        nativeCapture.paymentPresentation = paymentPresentation;
        nativeCapture.selectors = selectors;
        PaymentSnapshots fast = fork();
        long version = appVersion;
        Future<Probe> original = parallelPool().submit(() -> {
            long began = SystemClock.elapsedRealtime();
            logPathStart(attempt, CapturePath.NATIVE, began);
            Probe result = null;
            try { return result = nativeCapture.probeNative(target, credentialVersion, true); }
            finally { logPathEnd(attempt, CapturePath.NATIVE, began, result != null && result.payment); }
        });
        Future<CaptureResult> af = parallelPool().submit(() ->
                captureCandidate(fast, target, version, credentialVersion, false, CapturePath.AUTOFILL, attempt));
        boolean autofillPresentation = parallelPath == CapturePath.AUTOFILL && target.identity.equals(parallelWindow);
        if (autofillPresentation) {
            CaptureResult result = af.get();
            if (result != null && isCurrent(target, result.snapshot)) {
                binaryMillis = probeMillis = SystemClock.elapsedRealtime() - started;
                selectorMillis = 0;
                return new Probe(fast.presentation, false, true, result.snapshot);
            }
        }
        Probe result = original.get();
        probeMillis = nativeCapture.probeMillis;
        binaryMillis = nativeCapture.binaryMillis;
        selectorMillis = nativeCapture.selectorMillis;
        selectors = nativeCapture.selectors;
        if (autofillPresentation && result.payment && !result.selecting)
            return new Probe(paymentPresentation, false, true);
        presentation = result.presentation;
        return result;
    }

    private Probe probeNative(WorkerBridge.Target target, long credentialVersion, boolean parallel) throws Exception {
        long started = SystemClock.elapsedRealtime(); selectorMillis = 0;
        byte[] encoded = null, text = null;
        try {
            int format = jdTextSnapshot(target) ? 1 : target.format;
            encoded = capture.read(target, format, parallel);
            long snapshotAt = captureTimestamp(format, started);
            ViewTree tree;
            try {
                tree = format == 0 ? EncodedViewDecoder.decode(encoded)
                        : TextViewDecoder.decode(encoded, target.frame.left, target.frame.top);
            } catch (IOException error) {
                if (format == 1) Log.w("FingerprintPay", "FP320-WATCH-" + textFailure(encoded)
                        + " app=" + target.identity.packageName + " captureBytes=" + encoded.length
                        + " elapsedMs=" + (SystemClock.elapsedRealtime() - started));
                throw error;
            }
            PaymentPresentation current = new PaymentPresentation(tree);
            binaryMillis = SystemClock.elapsedRealtime() - started;
            PaymentAdapter.Candidate candidate = adapter.recognize(target.identity.packageName, appVersion,
                    target.activity, tree, Collections.emptyMap());
            boolean selectingMethod = NativePaymentAdapter.selectingPaymentMethod(target.identity.packageName, appVersion,
                    target.activity, tree);
            if (selectingMethod || current.sameStructure(paymentPresentation) || accessibilityWindow != null
                    && accessibilityWindow.sameWindow(target.identity)) selectors = Collections.emptySet();
            else if (candidate != null && !current.sameStructure(presentation)) {
                long labelsStarted = SystemClock.elapsedRealtime();
                text = format == 1 ? encoded : capture.read(target, 1, parallel);
                selectors = current.selectors(text);
                selectorMillis = SystemClock.elapsedRealtime() - labelsStarted;
            }
            presentation = current;
            boolean selecting = selectingMethod || current.showsAny(selectors);
            return new Probe(current, selecting, candidate != null && !selecting,
                    selecting || candidate == null ? null : credentialVersion == 0 ? missing(target, candidate, snapshotAt)
                    : candidate.stableIds ? snapshot(target, candidate, tree, text, snapshotAt, credentialVersion) : null);
        } finally {
            probeMillis = SystemClock.elapsedRealtime() - started;
            if (encoded != null) Arrays.fill(encoded, (byte) 0);
            if (text != null && text != encoded) Arrays.fill(text, (byte) 0);
        }
    }

    private static long captureTimestamp(int format, long started) {
        // A streamed text snapshot is available only after the complete export arrives.
        return format == 1 ? SystemClock.elapsedRealtime() : started;
    }

    private boolean jdTextSnapshot(WorkerBridge.Target target) {
        String pkg = target.identity.packageName;
        return JdPaymentAdapter.textSnapshot(pkg, target.activity) || JdPaymentAdapter.embeddedCashier(pkg, appVersion, target.activity);
    }

    PaymentSnapshot read(WorkerBridge.Target target, long appVersion, long credentialVersion) throws Exception {
        return read(target, appVersion, credentialVersion, false);
    }

    PaymentSnapshot read(WorkerBridge.Target target, long appVersion, long credentialVersion, boolean confirming) throws Exception {
        if ("com.tencent.mm".equals(target.identity.packageName)) {
            boolean parallel = WeChatParallelCapture.supports(target.identity.packageName);
            String reason = parallel ? "PLATFORM_AVAILABLE" : "SDK";
            if (!target.identity.sameWindow(reportedRouteWindow) || !reason.equals(reportedRouteReason)) {
                reportedRouteWindow = target.identity;
                reportedRouteReason = reason;
                Log.i("FingerprintPay", "FP320-CAPTURE-ROUTE app=com.tencent.mm versionCode=" + appVersion
                        + " sdk=" + android.os.Build.VERSION.SDK_INT + " path="
                        + (parallel ? "PARALLEL" : "NATIVE") + " reason=" + reason);
            }
            if (parallel) return readParallel(target, appVersion, credentialVersion, confirming);
        }
        return readNative(target, appVersion, credentialVersion, confirming, false);
    }

    boolean resetParallelPath(WorkerBridge.Target target) {
        if (!WeChatParallelCapture.supports(target.identity.packageName)) return false;
        parallelWindow = null;
        parallelPath = null;
        return true;
    }

    private PaymentSnapshot readNative(WorkerBridge.Target target, long appVersion, long credentialVersion,
                                       boolean confirming, boolean parallel) throws Exception {
        this.appVersion = appVersion;
        long started = SystemClock.elapsedRealtime(); stage = "capture"; keyCount = 0; inputState = "UNKNOWN";
        failure = "none"; captureMillis = parseMillis = 0; captureBytes = 0;
        long snapshotAt = started;
        byte[] encoded = null, text = null;
        try {
            if (accessibilityWindow != null && !accessibilityWindow.sameWindow(target.identity)) accessibilityWindow = null;
            boolean accessibility = accessibilityWindow != null && accessibilityWindow.sameWindow(target.identity);
            int format = !accessibility && (jdTextSnapshot(target)
                    || credentialVersion != 0 && textWindow != null && textWindow.sameWindow(target.identity)) ? 1 : target.format;
            encoded = captureTimed(target, format, parallel);
            snapshotAt = captureTimestamp(format, started);
            if (format == 1) text = encoded;
            stage = "decode";
            TextViewDecoder.Snapshot exported = format == 1 ? TextViewDecoder.inspect(encoded, target.frame.left, target.frame.top) : null;
            ViewTree tree = exported == null ? EncodedViewDecoder.decode(encoded) : exported.tree;
            presentation = new PaymentPresentation(tree);
            if (NativePaymentAdapter.selectingPaymentMethod(target.identity.packageName, appVersion, target.activity, tree)) {
                stage = "payment-methods";
                report(target, "SELECTING", started, null);
                return null;
            }
            stage = "recognize";
            PaymentAdapter.Candidate candidate = adapter.recognize(target.identity.packageName, appVersion, target.activity,
                    tree, exported != null && jdTextSnapshot(target)
                            ? exported.labels : Collections.emptyMap());
            if (candidate == null) {
                report(target, "NO_MATCH", started, null);
                return null;
            }
            if (credentialVersion == 0) {
                report(target, "NO_CREDENTIAL", started, null);
                return missing(target, candidate, snapshotAt);
            }
            if ((!candidate.stableIds || candidate.editable != null) && text == null) {
                if (accessibility) {
                    stage = "accessibility";
                    candidate = adapter.recognize(target.identity.packageName, appVersion, target.activity,
                            tree, accessibilityLabels(target, tree));
                    snapshotAt = SystemClock.elapsedRealtime();
                } else {
                    stage = "text-capture";
                    textWindow = target.identity;
                    snapshotAt = SystemClock.elapsedRealtime();
                    text = captureTimed(target, 1, parallel);
                    snapshotAt = captureTimestamp(1, snapshotAt);
                    stage = "text-decode";
                    try {
                        exported = TextViewDecoder.inspect(text, target.frame.left, target.frame.top);
                        tree = exported.tree;
                        presentation = new PaymentPresentation(tree);
                        candidate = adapter.recognize(target.identity.packageName, appVersion, target.activity, tree, Collections.emptyMap());
                        if (candidate == null) {
                            report(target, "NO_MATCH", started, null);
                            return null;
                        }
                    } catch (IOException incomplete) {
                        if (!"com.unionpay".equals(target.identity.packageName) || target.identity.userId != 0
                                || format != 0 || !"Invalid exported view snapshot".equals(incomplete.getMessage())) throw incomplete;
                        report(target, textFailure(text), started, incomplete);
                        Arrays.fill(text, (byte) 0); text = null; textWindow = null;
                        accessibilityWindow = target.identity;
                        stage = "accessibility";
                        candidate = adapter.recognize(target.identity.packageName, appVersion, target.activity,
                                tree, accessibilityLabels(target, tree));
                        snapshotAt = SystemClock.elapsedRealtime();
                    }
                }
            }
            if (candidate != null && !candidate.stableIds && candidate.editable == null && exported != null) {
                stage = "labels";
                candidate = adapter.recognize(target.identity.packageName, appVersion, target.activity, tree,
                        exported.labels);
            }
            if (candidate == null || !candidate.mapped()) {
                report(target, "INPUT_UNMAPPED", started, null);
                return null;
            }
            keyCount = candidate.keys.size(); stage = "input-state";
            PaymentSnapshot snapshot = snapshot(target, candidate, tree, text, snapshotAt, credentialVersion, confirming, exported);
            report(target, snapshot == null || snapshot.input == PaymentSnapshot.InputState.UNKNOWN
                    ? "INPUT_UNKNOWN" : "READY", started, null);
            return snapshot;
        } catch (Exception error) {
            boolean decodingText = text != null && ("decode".equals(stage) || "text-decode".equals(stage));
            report(target, decodingText ? textFailure(text) : "ERROR", started, error);
            StackTraceElement[] trace = error.getStackTrace();
            failure = error.getClass().getSimpleName();
            for (int i = 0; i < Math.min(2, trace.length); i++)
                failure += ":" + trace[i].getClassName() + "." + trace[i].getMethodName() + ":" + trace[i].getLineNumber();
            throw error;
        } finally {
            duration = SystemClock.elapsedRealtime() - started;
            parseMillis = duration - captureMillis;
            if (encoded != null) Arrays.fill(encoded, (byte) 0);
            if (text != null && text != encoded) Arrays.fill(text, (byte) 0);
        }
    }

    private enum CapturePath { NATIVE, AUTOFILL }

    private static final class CaptureResult {
        final PaymentSnapshots branch;
        final PaymentSnapshot snapshot;
        final CapturePath path;

        CaptureResult(PaymentSnapshots branch, PaymentSnapshot snapshot, CapturePath path) {
            this.branch = branch;
            this.snapshot = snapshot;
            this.path = path;
        }
    }

    private PaymentSnapshots fork() {
        PaymentSnapshots branch = new PaymentSnapshots(bridge, context, capture);
        branch.lastInput = lastInput;
        branch.inputRevision = inputRevision;
        branch.textWindow = textWindow;
        branch.accessibilityWindow = accessibilityWindow;
        return branch;
    }

    private CaptureResult captureCandidate(PaymentSnapshots branch, WorkerBridge.Target target, long version,
                                           long credentialVersion, boolean confirming, CapturePath path, long attempt) throws Exception {
        long started = SystemClock.elapsedRealtime();
        logPathStart(attempt, path, started);
        boolean valid = false;
        try {
            PaymentSnapshot snapshot;
            if (path == CapturePath.NATIVE) {
                snapshot = branch.readNative(target, version, credentialVersion, confirming, true);
            } else {
                snapshot = branch.autofill(target, credentialVersion);
                branch.captureMillis = SystemClock.elapsedRealtime() - started;
            }
            valid = snapshot != null && (credentialVersion == 0 || snapshot.keys.size() == 10)
                    && snapshot.credentialVersion == credentialVersion && snapshot.window.equals(target.identity)
                    && isCurrent(target, snapshot);
            return valid ? new CaptureResult(branch, snapshot, path) : null;
        } finally {
            logPathEnd(attempt, path, started, valid);
        }
    }

    private static void logPathStart(long attempt, CapturePath path, long started) {
        Log.i("FingerprintPay", "FP320-PARALLEL-START attempt=" + attempt + " path=" + path
                + " elapsedRealtimeMs=" + started);
    }

    private static void logPathEnd(long attempt, CapturePath path, long started, boolean valid) {
        Log.i("FingerprintPay", "FP320-PARALLEL-END attempt=" + attempt + " path=" + path
                + " elapsedMs=" + (SystemClock.elapsedRealtime() - started) + " valid=" + valid);
    }

    private boolean isCurrent(WorkerBridge.Target target, PaymentSnapshot snapshot) {
        WorkerBridge.Target current = bridge.target();
        return current != null && target.identity.equals(current.identity)
                && SystemClock.elapsedRealtime() - snapshot.capturedAt <= PaymentSessionEngine.MAX_SNAPSHOT_AGE_MS;
    }

    private PaymentSnapshot readParallel(WorkerBridge.Target target, long version, long credentialVersion,
                                         boolean confirming) throws Exception {
        long started = SystemClock.elapsedRealtime();
        boolean pinned = target.identity.equals(parallelWindow);
        // Before password delivery, validate the same provider's control identities.
        CaptureResult result = race(target, version, credentialVersion, confirming, pinned ? parallelPath : null);
        if (result == null || !isCurrent(target, result.snapshot)) return null;

        parallelWindow = target.identity;
        parallelPath = result.path;
        appVersion = version;
        PaymentSnapshots branch = result.branch;
        lastInput = branch.lastInput;
        inputRevision = branch.inputRevision;
        textWindow = branch.textWindow;
        accessibilityWindow = branch.accessibilityWindow;
        inputs = branch.inputs;
        presentation = branch.presentation;
        stage = branch.stage;
        inputState = branch.inputState;
        failure = branch.failure;
        captureMillis = branch.captureMillis;
        captureBytes = branch.captureBytes;
        keyCount = branch.keyCount;
        duration = SystemClock.elapsedRealtime() - started;
        parseMillis = Math.max(0, duration - captureMillis);
        if (!pinned) Log.i("FingerprintPay", "FP320-PARALLEL-READY path=" + result.path + " elapsedMs=" + duration);
        return result.snapshot;
    }

    private ThreadPoolExecutor parallelPool() {
        if (parallelPool == null) parallelPool = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
                new SynchronousQueue<>(), work -> {
                    Thread thread = new Thread(work, "FingerprintPay-parallel-capture");
                    thread.setDaemon(true);
                    return thread;
                });
        return parallelPool;
    }

    private CaptureResult race(WorkerBridge.Target target, long version, long credentialVersion, boolean confirming,
                               CapturePath required) throws Exception {
        long attempt = ++captureAttempt;
        ExecutorCompletionService<CaptureResult> completion = new ExecutorCompletionService<>(parallelPool());
        PaymentSnapshots fast = fork(), nativeCapture = fork();
        // Let a started export drain within its bridge deadline so a fast result cannot truncate it.
        Future<CaptureResult> original = completion.submit(() ->
                captureCandidate(nativeCapture, target, version, credentialVersion, confirming, CapturePath.NATIVE, attempt));
        Future<CaptureResult> af = completion.submit(() ->
                captureCandidate(fast, target, version, credentialVersion, confirming, CapturePath.AUTOFILL, attempt));
        Future<CaptureResult> expected = required == CapturePath.AUTOFILL ? af : original;
        ExecutionException nativeFailure = null;
        for (int i = 0; i < 2; i++) {
            Future<CaptureResult> finished = completion.take();
            if (required != null && finished != expected) continue;
            try {
                CaptureResult candidate = finished.get();
                if (candidate != null && isCurrent(target, candidate.snapshot)) return candidate;
            } catch (ExecutionException unavailable) {
                if (finished == original) nativeFailure = unavailable;
            }
            if (required != null) break;
        }
        if (nativeFailure != null) throw nativeFailure;
        return null;
    }

    private PaymentSnapshot autofill(WorkerBridge.Target target, long credentialVersion) {
        try {
            Bundle snapshot = bridge.weChatAutofill(target);
            if (snapshot == null) return null;
            Rect keyboard = snapshot.getParcelable("keyboard");
            String input = "autofill-input-" + snapshot.getString("inputId").replace(':', '-');
            String container = "autofill-keyboard-" + snapshot.getString("keyboardId").replace(':', '-');
            int length = snapshot.getInt("length", -1);
            if (keyboard == null || length < 0 || length > 6) return null;
            Map<Character, PaymentSnapshot.Key> keys = new java.util.HashMap<>();
            for (char digit = '0'; digit <= '9'; digit++) {
                Rect key = snapshot.getParcelable(Character.toString(digit));
                if (key == null) return null;
                keys.put(digit, new PaymentSnapshot.Key(container + "-" + digit, key.left, key.top, key.right, key.bottom));
            }
            String identity = target.identity.windowId + ":" + input;
            long revision = identity.equals(lastInput) ? inputRevision : inputRevision + 1;
            PaymentSnapshot.InputState state = length == 0 ? PaymentSnapshot.InputState.EMPTY : PaymentSnapshot.InputState.NONEMPTY;
            PaymentSnapshot result = new PaymentSnapshot(target.identity, container, SystemClock.elapsedRealtime(), revision,
                    credentialVersion, state, keys, true, false, length, PaymentSnapshot.KeyCadence.VERIFIED_NATIVE,
                    new PaymentSnapshot.Key(container, keyboard.left, keyboard.top, keyboard.right, keyboard.bottom));
            lastInput = identity;
            inputRevision = revision;
            inputs = Collections.singleton(input);
            Set<String> controls = new HashSet<>(inputs);
            controls.add(container);
            presentation = new PaymentPresentation(controls);
            stage = "autofill-ready";
            inputState = state.name();
            keyCount = keys.size();
            return result;
        } catch (Exception unavailable) {
            return null;
        }
    }

    private byte[] captureTimed(WorkerBridge.Target target, int format, boolean parallel) throws Exception {
        long since = SystemClock.elapsedRealtime();
        try {
            byte[] bytes = capture.read(target, format, parallel);
            captureBytes += bytes.length;
            return bytes;
        }
        finally { captureMillis += SystemClock.elapsedRealtime() - since; }
    }

    private static String textFailure(byte[] text) {
        int lineEnd = text.length - 1;
        if (lineEnd < 5 || text[lineEnd] != '\n') return "TEXT_INCOMPLETE";
        if (text[lineEnd - 1] == '\r') lineEnd--;
        return lineEnd >= 5 && text[lineEnd - 5] == 'D' && text[lineEnd - 4] == 'O'
                && text[lineEnd - 3] == 'N' && text[lineEnd - 2] == 'E' && text[lineEnd - 1] == '.'
                && (lineEnd == 5 || text[lineEnd - 6] == '\n') ? "TEXT_INVALID" : "TEXT_INCOMPLETE";
    }

    private void report(WorkerBridge.Target target, String code, long started, Exception error) {
        long now = SystemClock.elapsedRealtime();
        String outcome = code + ":" + stage;
        if (target.token.equals(reportedWindow) && outcome.equals(reportedCode)
                && (error == null || now - reportedAt < 5000)) return;
        reportedWindow = target.token;
        reportedCode = outcome;
        reportedAt = now;
        String detail = "FP320-SNAP-" + code + " app=" + target.identity.packageName + " stage=" + stage
                + " elapsedMs=" + (now - started) + " captureMs=" + captureMillis + " captureBytes=" + captureBytes;
        if (error == null) Log.i("FingerprintPay", detail);
        else Log.w("FingerprintPay", detail + " error=" + error.getClass().getSimpleName());
    }
    private Map<String, Character> accessibilityLabels(WorkerBridge.Target target, ViewTree tree) throws IOException {
        Map<String, Character> labels = UnionPayAccessibility.labels(context, tree);
        WorkerBridge.Target current = bridge.target();
        if (current == null || !target.identity.equals(current.identity)) throw new IOException("UnionPay window changed during accessibility read");
        return labels;
    }
    private PaymentSnapshot missing(WorkerBridge.Target target, PaymentAdapter.Candidate candidate, long started) {
        inputs = candidate.editable == null ? Collections.emptySet() : Collections.singleton(candidate.editable);
        stage = "missing-credential"; keyCount = candidate.keys.size(); inputState = "UNKNOWN";
        return new PaymentSnapshot(target.identity, candidate.container + ":" + candidate.keyboard, started, 0, 0,
                PaymentSnapshot.InputState.UNKNOWN, Collections.emptyMap(), target.frame.height() > target.frame.width(), false);
    }

    private PaymentSnapshot snapshot(WorkerBridge.Target target, PaymentAdapter.Candidate candidate, ViewTree tree,
                                     byte[] text, long started, long credentialVersion) throws Exception {
        return snapshot(target, candidate, tree, text, started, credentialVersion, false, null);
    }

    private PaymentSnapshot snapshot(WorkerBridge.Target target, PaymentAdapter.Candidate candidate, ViewTree tree,
                                     byte[] text, long started, long credentialVersion, boolean confirming, TextViewDecoder.Snapshot exported) throws Exception {
        Set<String> inputs = new HashSet<>();
        for (int i = 0; i < tree.nodes.size(); i++) {
            ViewTree.Node node = tree.nodes.get(i);
            boolean visible = true, flybird = false;
            for (int at = i; at >= 0; at = tree.nodes.get(at).parent) {
                ViewTree.Node ancestor = tree.nodes.get(at);
                visible &= ancestor.number("misc:visibility", -1) == 0;
                flybird |= ancestor.type.endsWith(".FBBorderInput");
            }
            String id = node.resource.substring(node.resource.lastIndexOf('/') + 1);
            if (visible && (node.type.endsWith(".TenpaySecureEditText")
                || node.type.endsWith(".PasswordEditText") || node.type.endsWith(".UPPasswordView")
                || JdPaymentAdapter.password(node.type)
                || flybird && (node.type.endsWith("EditText") || node.type.endsWith(".FBBorderInput")) || "input_et_password".equals(id))) inputs.add(node.address);
        }
        if (JdPaymentAdapter.embeddedCashier(target.identity.packageName, appVersion, target.activity)
                && exported != null && exported.inputLengths.containsKey(candidate.container)) {
            inputs.clear();
            inputs.add(candidate.container);
        }
        if (candidate.editable != null) {
            inputs.clear(); inputs.add(candidate.editable);
        }
        Integer observedLength = exported != null && inputs.size() == 1 ? exported.inputLengths.get(inputs.iterator().next()) : null;
        int length = exported != null ? observedLength == null ? -1 : observedLength
                : text == null ? -1 : ExportedInputState.inspect(text, inputs).length;
        PaymentSnapshot.InputState input = length < 0 ? PaymentSnapshot.InputState.UNKNOWN
                : length == 0 ? PaymentSnapshot.InputState.EMPTY : PaymentSnapshot.InputState.NONEMPTY;
        if (candidate.editable != null && (confirming ? input != PaymentSnapshot.InputState.NONEMPTY : input != PaymentSnapshot.InputState.EMPTY)) return null;
        if (JdPaymentAdapter.accepts(target.identity.packageName, target.activity) && input != PaymentSnapshot.InputState.EMPTY) return null;
        PaymentSnapshot.Key confirmation = candidate.editable == null ? null
                : exported != null ? AlipayConfirmation.resolve(tree, candidate.editable, candidate.keyboard, exported.confirmations, confirming)
                : AlipayConfirmation.resolve(tree, candidate.editable, candidate.keyboard, text, confirming);
        java.util.Map<Character, PaymentSnapshot.Key> keys = candidate.editable == null ? candidate.keys : EditableKeys.mapping(candidate.editable);
        inputState = input.name(); keyCount = keys.size(); stage = "ready";
        this.inputs = inputs;
        String inputIdentity = target.identity.windowId + ":" + new java.util.TreeSet<>(inputs);
        if (!inputIdentity.equals(lastInput)) { lastInput = inputIdentity; inputRevision++; }
        return new PaymentSnapshot(target.identity, candidate.container + ":" + candidate.keyboard, started, inputRevision,
                credentialVersion, input, keys, target.frame.height() > target.frame.width(), false, length, candidate.keyCadence(), candidate.keyboardBounds, confirmation);
    }
    @Override public void close() {
        if (parallelPool != null) parallelPool.shutdownNow();
        capture.close();
    }
}
