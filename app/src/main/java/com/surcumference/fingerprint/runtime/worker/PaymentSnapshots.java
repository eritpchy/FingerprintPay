package com.surcumference.fingerprint.runtime.worker;

import android.graphics.Rect;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;
import com.surcumference.fingerprint.runtime.bridge.CapturePolicy;
import com.surcumference.fingerprint.runtime.bridge.ControlAnchors;
import com.surcumference.fingerprint.runtime.bridge.RuntimeProtocol;
import com.surcumference.fingerprint.runtime.core.*;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

final class PaymentSnapshots implements AutoCloseable {
    private static final CaptureProvider NATIVE = new NativeCapture();
    private static final CaptureProvider AUTOFILL = new AutofillCapture();
    private static final CaptureProvider ACCESSIBILITY = new AccessibilityCapture();
    private static final CaptureProvider CACHED = new CachedCapture();
    private static final CaptureProvider[] PROVIDERS = {CACHED, NATIVE, AUTOFILL, ACCESSIBILITY};
    private static final int FAST_RETRY_LIMIT = 6;
    private static final long FAST_RETRY_INTERVAL_MS = 200;
    private static final long FAST_RETRY_WINDOW_MS = 3500;
    private final Map<IBinder, FastRetries> fastRetries = new HashMap<>();
    private final WindowCapture capture;
    private final WorkerBridge bridge;
    private final PaymentControlCache cache;

    private static final class FastRetries {
        final long deadline = SystemClock.elapsedRealtime() + FAST_RETRY_WINDOW_MS;
        private int cached, autofill;

        synchronized boolean available(CaptureProvider provider) {
            return (provider == CACHED ? cached : autofill) < FAST_RETRY_LIMIT;
        }

        synchronized boolean take(CaptureProvider provider) {
            if (SystemClock.elapsedRealtime() >= deadline || !available(provider)) return false;
            if (provider == CACHED) cached++;
            else autofill++;
            return true;
        }
    }

    void endCaptureSession(IBinder window) {
        fastRetries.remove(window);
    }
    private String[] learnedAnchors;
    private boolean cachedAutofill;
    private boolean builtInAnchors;
    private String stage = "idle", inputState = "UNKNOWN";
    private String failure = "none";
    private volatile org.json.JSONObject lastWeChatAutofill;
    private volatile org.json.JSONObject weChatAutofillTree;
    private long lastAutofillAttempt;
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
    private WindowIdentity parallelWindow;
    private WindowIdentity reportedRouteWindow;
    private String reportedRouteReason;
    private CaptureProvider parallelPath;
    private ThreadPoolExecutor parallelPool;
    private long captureAttempt;
    private PaymentPresentation presentation, paymentPresentation;
    private Set<String> inputs = Collections.emptySet(), selectors = Collections.emptySet();
    org.json.JSONObject status() throws org.json.JSONException {
        return new org.json.JSONObject().put("stage", stage).put("input", inputState).put("keys", keyCount)
                .put("failure", failure).put("durationMs", duration).put("captureMs", captureMillis).put("captureBytes", captureBytes)
                .put("parseMs", parseMillis).put("watchProbeMs", probeMillis)
                .put("watchBinaryMs", binaryMillis).put("selectorReadMs", selectorMillis)
                .put("capturePaths", CapturePolicy.buildMode())
                .put("lastWeChatAutofill", lastWeChatAutofill).put("weChatAutofillTree", weChatAutofillTree);
    }
    private final NativePaymentAdapter adapter = new NativePaymentAdapter();
    PaymentSnapshots(WorkerBridge bridge) {
        this(bridge, null);
    }

    PaymentSnapshots(WorkerBridge bridge, PaymentControlCache cache) {
        this(bridge, new WindowCapture(bridge), cache);
    }

    private PaymentSnapshots(WorkerBridge bridge, WindowCapture capture, PaymentControlCache cache) {
        this.bridge = bridge; this.capture = capture; this.cache = cache;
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
        if (!NATIVE.supports(target)) {
            long started = SystemClock.elapsedRealtime();
            PaymentSnapshot snapshot = read(target, appVersion, credentialVersion);
            binaryMillis = probeMillis = SystemClock.elapsedRealtime() - started;
            selectorMillis = 0;
            if (snapshot == null) throw new IOException("Enabled capture paths returned no snapshot");
            return new Probe(presentation, false, true, snapshot);
        }
        CaptureProvider selected = target.identity.equals(parallelWindow) ? parallelPath : null;
        if (selected == ACCESSIBILITY || selected == CACHED) {
            long started = SystemClock.elapsedRealtime();
            PaymentSnapshots branch = fork();
            CaptureResult current = captureCandidate(branch, target, appVersion, credentialVersion, false,
                    selected, ++captureAttempt);
            if (current != null) {
                binaryMillis = probeMillis = SystemClock.elapsedRealtime() - started;
                selectorMillis = 0;
                return new Probe(branch.presentation, false, true, current.snapshot);
            }
            Probe original = probeNative(target, credentialVersion, true);
            return original.payment && !original.selecting ? new Probe(paymentPresentation, false, true) : original;
        }
        if (!AUTOFILL.supports(target)) return probeNative(target, credentialVersion, false);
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
            String reason = "NO_MATCH";
            try { return result = nativeCapture.probeNative(target, credentialVersion, true); }
            catch (Exception error) { reason = error.getClass().getSimpleName(); throw error; }
            finally {
                boolean valid = result != null && result.payment;
                logPathEnd(attempt, CapturePath.NATIVE, began, valid, valid ? "" : " app=" + target.identity.packageName
                        + " stage=probe reason=" + (result != null && result.selecting ? "SELECTING" : reason));
            }
        });
        Future<CaptureResult> af = parallelPool().submit(() ->
                captureCandidate(fast, target, version, credentialVersion, false, AUTOFILL, attempt));
        boolean autofillPresentation = parallelPath == AUTOFILL && target.identity.equals(parallelWindow);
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
            boolean unionPayNative = "com.unionpay".equals(target.identity.packageName)
                    && candidate != null && candidate.stableIds;
            if (current.sameStructure(paymentPresentation) || unionPayNative || selectingMethod) selectors = Collections.emptySet();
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
        return JdPaymentAdapter.prefersTextSnapshot(pkg, target.activity);
    }

    PaymentSnapshot read(WorkerBridge.Target target, long appVersion, long credentialVersion) throws Exception {
        return read(target, appVersion, credentialVersion, false);
    }

    PaymentSnapshot read(WorkerBridge.Target target, long appVersion, long credentialVersion, boolean confirming) throws Exception {
        boolean nativeAvailable = NATIVE.supports(target);
        boolean autofillAvailable = AUTOFILL.supports(target);
        boolean accessibilityAvailable = ACCESSIBILITY.supports(target);
        boolean cacheAvailable = hasControlAnchors(target, appVersion);
        int enabled = (nativeAvailable ? 1 : 0) + (autofillAvailable ? 1 : 0) + (accessibilityAvailable ? 1 : 0)
                + (cacheAvailable ? 1 : 0);
        if (autofillAvailable || accessibilityAvailable || cacheAvailable || "com.tencent.mm".equals(target.identity.packageName)) {
            String reason = enabled > 0 ? "PLATFORM_AVAILABLE" : "UNAVAILABLE";
            if (!target.identity.sameWindow(reportedRouteWindow) || !reason.equals(reportedRouteReason)) {
                reportedRouteWindow = target.identity;
                reportedRouteReason = reason;
                String path = enabled > 1 ? "PARALLEL" : autofillAvailable ? "AUTOFILL_ONLY"
                        : accessibilityAvailable ? "ACCESSIBILITY_ONLY" : nativeAvailable ? "NATIVE"
                        : cacheAvailable ? "CACHED" : "NONE";
                Log.i("FingerprintPay", "FP320-CAPTURE-ROUTE app=" + target.identity.packageName + " versionCode=" + appVersion
                        + " sdk=" + android.os.Build.VERSION.SDK_INT + " path="
                        + path + " reason=" + reason);
            }
        }
        if (autofillAvailable || accessibilityAvailable || cacheAvailable)
            return readParallel(target, appVersion, credentialVersion, confirming);
        if (!nativeAvailable) return null;
        PaymentSnapshot result = NATIVE.read(this, target, appVersion, credentialVersion, confirming, false);
        if (result != null && currentWindow(target) && fresh(result)) learn(target, appVersion, learnedAnchors);
        return result;
    }

    boolean resetParallelPath(WorkerBridge.Target target) {
        if (!AUTOFILL.supports(target) && !ACCESSIBILITY.supports(target) && parallelPath != CACHED) return false;
        parallelWindow = null;
        parallelPath = null;
        return true;
    }

    boolean usesDirectAnchors(WindowIdentity window) {
        return window.equals(parallelWindow) && parallelPath == CACHED;
    }

    private PaymentSnapshot readNative(WorkerBridge.Target target, long appVersion, long credentialVersion,
                                       boolean confirming, boolean parallel) throws Exception {
        this.appVersion = appVersion;
        learnedAnchors = null;
        long started = SystemClock.elapsedRealtime(); stage = "capture"; keyCount = 0; inputState = "UNKNOWN";
        failure = "none"; captureMillis = parseMillis = 0; captureBytes = 0;
        long snapshotAt = started;
        byte[] encoded = null, text = null;
        try {
            int format = jdTextSnapshot(target) || credentialVersion != 0 && textWindow != null
                    && textWindow.sameWindow(target.identity) ? 1 : target.format;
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
                stage = "text-capture";
                textWindow = target.identity;
                snapshotAt = SystemClock.elapsedRealtime();
                text = captureTimed(target, 1, parallel);
                snapshotAt = captureTimestamp(1, snapshotAt);
                stage = "text-decode";
                exported = TextViewDecoder.inspect(text, target.frame.left, target.frame.top);
                tree = exported.tree;
                presentation = new PaymentPresentation(tree);
                candidate = adapter.recognize(target.identity.packageName, appVersion, target.activity, tree, Collections.emptyMap());
                if (candidate == null) {
                    report(target, "NO_MATCH", started, null);
                    return null;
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
            if (snapshot != null && !snapshot.keys.isEmpty() && CACHED.supports(target))
                learnedAnchors = nativeAnchors(target, tree, candidate, snapshot);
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

    private enum CapturePath { NATIVE, AUTOFILL, ACCESSIBILITY, CACHED }

    private interface CaptureProvider {
        CapturePath path();
        boolean supports(WorkerBridge.Target target);
        PaymentSnapshot read(PaymentSnapshots state, WorkerBridge.Target target, long version, long credentialVersion,
                             boolean confirming, boolean parallel) throws Exception;
    }

    private static final class NativeCapture implements CaptureProvider {
        public CapturePath path() { return CapturePath.NATIVE; }
        public boolean supports(WorkerBridge.Target target) { return CapturePolicy.nativeEnabled(target.identity.packageName); }
        public PaymentSnapshot read(PaymentSnapshots state, WorkerBridge.Target target, long version, long credentialVersion,
                                    boolean confirming, boolean parallel) throws Exception {
            return state.readNative(target, version, credentialVersion, confirming, parallel);
        }
    }

    private static final class AutofillCapture implements CaptureProvider {
        public CapturePath path() { return CapturePath.AUTOFILL; }
        public boolean supports(WorkerBridge.Target target) { return CapturePolicy.autofillEnabled(target.identity.packageName); }
        public PaymentSnapshot read(PaymentSnapshots state, WorkerBridge.Target target, long version, long credentialVersion,
                                    boolean confirming, boolean parallel) {
            return state.autofill(target, version, credentialVersion);
        }
    }

    private static final class AccessibilityCapture implements CaptureProvider {
        public CapturePath path() { return CapturePath.ACCESSIBILITY; }
        public boolean supports(WorkerBridge.Target target) {
            return CapturePolicy.accessibilityEnabled(target.identity.packageName, target.identity.displayId);
        }
        public PaymentSnapshot read(PaymentSnapshots state, WorkerBridge.Target target, long version, long credentialVersion,
                                    boolean confirming, boolean parallel) throws Exception {
            return state.structuredSnapshot(target, credentialVersion, state.bridge.accessibility(target), path(), confirming);
        }
    }

    private static final class CachedCapture implements CaptureProvider {
        public CapturePath path() { return CapturePath.CACHED; }
        public boolean supports(WorkerBridge.Target target) {
            return CapturePolicy.cachedEnabled(target.identity.packageName, target.identity.displayId);
        }
        public PaymentSnapshot read(PaymentSnapshots state, WorkerBridge.Target target, long version,
                                    long credentialVersion, boolean confirming, boolean parallel) throws Exception {
            String[] builtIn = PaymentResourceAnchors.forTarget(target);
            if (state.cache != null) {
                for (String[] anchors : state.cache.lookup(target, version)) {
                    PaymentSnapshot snapshot = state.readAnchored(target, version, credentialVersion, confirming, anchors);
                    if (snapshot != null) return snapshot;
                    if ("ANCHOR_ROOT_PENDING".equals(state.failure)) return null;
                }
            }
            if (builtIn.length != 0) return state.readBuiltIn(target, version, credentialVersion, confirming, builtIn);
            state.stage = "cache-validation";
            state.failure = "CACHE_MISS";
            return null;
        }
    }

    private boolean hasControlAnchors(WorkerBridge.Target target, long version) {
        return CACHED.supports(target) && (PaymentResourceAnchors.forTarget(target).length != 0
                || cache != null && cache.lookup(target, version).length != 0);
    }

    private PaymentSnapshot readBuiltIn(WorkerBridge.Target target, long version, long credentialVersion,
                                        boolean confirming, String[] anchors) throws Exception {
        PaymentSnapshot snapshot = readAnchored(target, version, credentialVersion, confirming, anchors);
        builtInAnchors = snapshot != null;
        return snapshot;
    }

    private PaymentSnapshot readAnchored(WorkerBridge.Target target, long version, long credentialVersion,
                                         boolean confirming, String[] anchors) throws Exception {
        if (!currentWindow(target)) return null;
        appVersion = version;
        Bundle result = bridge.cachedControls(target, anchors);
        if (result != null && result.containsKey(RuntimeProtocol.CAPTURE_RETRY)) {
            stage = "accessibility-window";
            failure = result.getString(RuntimeProtocol.CAPTURE_RETRY);
            return null;
        }
        return structuredSnapshot(target, credentialVersion, result, CapturePath.CACHED, confirming);
    }

    private void learn(WorkerBridge.Target target, long version, String[] anchors) {
        if (cache != null && CACHED.supports(target)) cache.remember(target, version, anchors);
    }

    private String[] nativeAnchors(WorkerBridge.Target target, ViewTree tree, PaymentAdapter.Candidate candidate,
                                   PaymentSnapshot snapshot) {
        Set<String> addresses = new HashSet<>(inputs);
        addresses.add(candidate.container);
        addresses.add(candidate.keyboard);
        for (PaymentSnapshot.Key key : snapshot.keys.values()) addresses.add(key.view);
        if (snapshot.confirmation != null) addresses.add(snapshot.confirmation.view);
        Set<String> resources = new LinkedHashSet<>();
        for (int i = 0; i < tree.nodes.size(); i++) {
            if (!addresses.contains(tree.nodes.get(i).address)) continue;
            int node = i;
            while (node >= 0) {
                ViewTree.Node current = tree.nodes.get(node);
                String resource = ControlAnchors.qualified(current.resource, target.identity.packageName);
                if (resource != null && !resource.startsWith("android:id/")) {
                    resources.add(resource);
                    break;
                }
                node = current.parent;
            }
        }
        return resources.toArray(new String[0]);
    }

    private static final class CaptureResult {
        final PaymentSnapshots branch;
        final PaymentSnapshot snapshot;
        final CaptureProvider provider;

        CaptureResult(PaymentSnapshots branch, PaymentSnapshot snapshot, CaptureProvider provider) {
            this.branch = branch;
            this.snapshot = snapshot;
            this.provider = provider;
        }
    }

    private PaymentSnapshots fork() {
        PaymentSnapshots branch = new PaymentSnapshots(bridge, capture, cache);
        branch.lastInput = lastInput;
        branch.inputRevision = inputRevision;
        branch.textWindow = textWindow;
        return branch;
    }

    private CaptureResult captureCandidate(PaymentSnapshots branch, WorkerBridge.Target target, long version,
                                           long credentialVersion, boolean confirming, CaptureProvider provider, long attempt) throws Exception {
        if (!provider.supports(target)) return null;
        CapturePath path = provider.path();
        long started = SystemClock.elapsedRealtime();
        logPathStart(attempt, path, started);
        boolean valid = false;
        String reason = "NO_SNAPSHOT";
        branch.stage = "capture";
        try {
            PaymentSnapshot snapshot = provider.read(branch, target, version, credentialVersion, confirming, true);
            if (provider != NATIVE) branch.captureMillis = SystemClock.elapsedRealtime() - started;
            if (snapshot == null) reason = "none".equals(branch.failure) ? reason : branch.failure;
            else if (path == CapturePath.AUTOFILL && credentialVersion != 0 && snapshot.keys.size() != 10) reason = "KEYPAD_UNMAPPED";
            else if (snapshot.credentialVersion != credentialVersion) reason = "CREDENTIAL_CHANGED";
            else if (!snapshot.window.equals(target.identity) || !currentWindow(target)) reason = "WINDOW_CHANGED";
            else if (!fresh(snapshot)) reason = "STALE_SNAPSHOT";
            else valid = true;
            if (valid && (path != CapturePath.CACHED || branch.builtInAnchors)) learn(target, version, branch.learnedAnchors);
            return valid ? new CaptureResult(branch, snapshot, provider) : null;
        } catch (Exception error) {
            reason = error.getClass().getSimpleName();
            throw error;
        } finally {
            if (path == CapturePath.AUTOFILL) publishAutofill(branch, attempt, valid);
            logPathEnd(attempt, path, started, valid, valid ? branch.anchorSource(path)
                    : " app=" + target.identity.packageName + " stage=" + branch.stage + " reason=" + reason);
        }
    }

    private synchronized void publishAutofill(PaymentSnapshots branch, long attempt, boolean valid) {
        if (branch.weChatAutofillTree != null && (weChatAutofillTree == null
                || branch.weChatAutofillTree.optLong("sampledAtMs") >= weChatAutofillTree.optLong("sampledAtMs"))) {
            weChatAutofillTree = branch.weChatAutofillTree;
        }
        if (attempt < lastAutofillAttempt) return;
        org.json.JSONObject sample = branch.lastWeChatAutofill;
        if (sample == null) sample = new org.json.JSONObject();
        try {
            String outcome = "none".equals(branch.failure) ? valid ? "READY" : "WINDOW_CHANGED" : branch.failure;
            lastWeChatAutofill = sample.put("sampledAtMs", System.currentTimeMillis()).put("outcome", outcome);
            lastAutofillAttempt = attempt;
        } catch (org.json.JSONException ignored) { }
    }

    private static void logPathStart(long attempt, CapturePath path, long started) {
        Log.i("FingerprintPay", "FP320-PARALLEL-START attempt=" + attempt + " path=" + path
                + " elapsedRealtimeMs=" + started);
    }

    private static void logPathEnd(long attempt, CapturePath path, long started, boolean valid, String detail) {
        Log.i("FingerprintPay", "FP320-PARALLEL-END attempt=" + attempt + " path=" + path
                + " elapsedMs=" + (SystemClock.elapsedRealtime() - started) + " valid=" + valid + detail);
    }

    private boolean isCurrent(WorkerBridge.Target target, PaymentSnapshot snapshot) {
        return currentWindow(target) && fresh(snapshot);
    }

    private boolean currentWindow(WorkerBridge.Target target) {
        WorkerBridge.Target current = bridge.target();
        return current != null && target.identity.equals(current.identity);
    }

    private static boolean fresh(PaymentSnapshot snapshot) {
        return SystemClock.elapsedRealtime() - snapshot.capturedAt <= PaymentSessionEngine.MAX_SNAPSHOT_AGE_MS;
    }
    private PaymentSnapshot readParallel(WorkerBridge.Target target, long version, long credentialVersion,
                                         boolean confirming) throws Exception {
        long started = SystemClock.elapsedRealtime();
        boolean pinned = target.identity.equals(parallelWindow);
        // Before password delivery, validate the same provider's control identities.
        CaptureResult result;
        if (AUTOFILL.supports(target) && !NATIVE.supports(target) && !ACCESSIBILITY.supports(target)
                && !hasControlAnchors(target, version)) {
            PaymentSnapshots branch = fork();
            result = captureCandidate(branch, target, version, credentialVersion, confirming, AUTOFILL, ++captureAttempt);
            boolean current = result != null && isCurrent(target, result.snapshot);
            String outcome = branch.failure;
            if ("none".equals(outcome)) outcome = current ? "READY" : "WINDOW_CHANGED";
            if (!current) {
                stage = "autofill-unavailable";
                failure = outcome;
                inputState = "UNKNOWN";
                keyCount = captureBytes = 0;
                duration = captureMillis = SystemClock.elapsedRealtime() - started;
                parseMillis = 0;
                return null;
            }
        } else {
            result = race(target, version, credentialVersion, confirming, pinned ? parallelPath : null);
            if (result == null || !isCurrent(target, result.snapshot)) return null;
        }

        parallelWindow = target.identity;
        parallelPath = result.provider;
        appVersion = version;
        PaymentSnapshots branch = result.branch;
        lastInput = branch.lastInput;
        inputRevision = branch.inputRevision;
        textWindow = branch.textWindow;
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
        if (!pinned) Log.i("FingerprintPay", "FP320-PARALLEL-READY path="
                + (branch.cachedAutofill ? "CACHED transport=AUTOFILL" : result.provider.path()) + " elapsedMs=" + duration
                + branch.anchorSource(result.provider.path()));
        return result.snapshot;
    }

    private String anchorSource(CapturePath path) {
        if (cachedAutofill) return " cacheAnchors=true anchors=learned";
        if (path == CapturePath.CACHED) return builtInAnchors ? " anchors=builtin" : " anchors=learned";
        return "";
    }

    private ThreadPoolExecutor parallelPool() {
        if (parallelPool == null) parallelPool = new ThreadPoolExecutor(0, 8, 30, TimeUnit.SECONDS,
                new SynchronousQueue<>(), work -> {
                    Thread thread = new Thread(work, "FingerprintPay-parallel-capture");
                    thread.setDaemon(true);
                    return thread;
                });
        return parallelPool;
    }

    private CaptureResult race(WorkerBridge.Target target, long version, long credentialVersion, boolean confirming,
                               CaptureProvider required) throws Exception {
        long attempt = ++captureAttempt;
        if (required != null && required != CACHED)
            return captureCandidate(fork(), target, version, credentialVersion, confirming, required, attempt);
        boolean retryFast = required == null && !confirming && target.format == 1
                && ("com.tencent.mm".equals(target.identity.packageName) || PaymentResourceAnchors.unionPay(target));
        boolean preferAnchors = PaymentResourceAnchors.preferForTarget(target);
        boolean triedAnchors = required == CACHED || preferAnchors && hasControlAnchors(target, version);
        String cachedFailure = null;
        if (triedAnchors && preferAnchors) {
            for (int i = 0; i < (retryFast ? 1 : 2); i++) {
                if (!currentWindow(target)) return null;
                if (i > 0) attempt = ++captureAttempt;
                PaymentSnapshots branch = fork();
                try {
                    CaptureResult current = captureCandidate(branch, target, version, credentialVersion, confirming, CACHED, attempt);
                    if (current != null) return current;
                } catch (InterruptedException interrupted) {
                    throw interrupted;
                } catch (Exception unavailable) {
                    break;
                }
                cachedFailure = branch.failure;
                if (!"ANCHOR_ROOT_PENDING".equals(branch.failure)) break;
            }
            if (!currentWindow(target)) return null;
            attempt = ++captureAttempt;
        } else if (required == CACHED) {
            CaptureResult current = captureCandidate(fork(), target, version, credentialVersion, confirming, CACHED, attempt);
            if (current != null) return current;
            attempt = ++captureAttempt;
        }
        ExecutorCompletionService<CaptureResult> completion = new ExecutorCompletionService<>(parallelPool());
        // Let a started export drain within its bridge deadline so a fast result cannot truncate it.
        Future<CaptureResult> original = NATIVE.supports(target)
                ? submit(completion, target, version, credentialVersion, confirming, NATIVE, attempt) : null;
        FastRetries budget = null;
        if (retryFast && original != null) {
            budget = fastRetries.get(target.token);
            if (budget == null) {
                budget = new FastRetries();
                fastRetries.put(target.token, budget);
            }
        }
        AtomicBoolean racing = new AtomicBoolean(true);
        int submitted = original == null ? 0 : 1;
        for (CaptureProvider provider : PROVIDERS) {
            if (provider == NATIVE || !provider.supports(target)) continue;
            boolean retries = budget != null && (provider == CACHED || provider == AUTOFILL)
                    && budget.available(provider) && SystemClock.elapsedRealtime() < budget.deadline;
            if (provider == CACHED && (!hasControlAnchors(target, version) || triedAnchors && !retries)) continue;
            if (provider == CACHED && triedAnchors && !retryable(cachedFailure)) continue;
            Future<CaptureResult> job = retries
                    ? submitFast(completion, target, version, credentialVersion, provider, attempt,
                    provider == CACHED && triedAnchors ? cachedFailure : null, original, racing, budget)
                    : submit(completion, target, version, credentialVersion, confirming, provider, attempt);
            if (job != null) submitted++;
        }
        ExecutionException nativeFailure = null;
        try {
            for (int i = 0; i < submitted; i++) {
                Future<CaptureResult> finished = completion.take();
                try {
                    CaptureResult candidate = finished.get();
                    if (candidate != null && isCurrent(target, candidate.snapshot)) return candidate;
                } catch (ExecutionException unavailable) {
                    if (finished == original) nativeFailure = unavailable;
                }
            }
        } finally {
            racing.set(false);
        }
        if (nativeFailure != null) throw nativeFailure;
        return null;
    }

    private Future<CaptureResult> submitFast(ExecutorCompletionService<CaptureResult> completion,
                                             WorkerBridge.Target target, long version, long credentialVersion,
                                             CaptureProvider provider, long firstAttempt, String initialFailure,
                                             Future<CaptureResult> original, AtomicBoolean racing, FastRetries budget) {
        PaymentSnapshots baseline = fork();
        long firstRetry = captureAttempt + 1;
        captureAttempt += FAST_RETRY_LIMIT;
        return submit(completion, () -> {
            PaymentSnapshots branch = baseline.fork();
            CaptureResult result = initialFailure == null
                    ? captureCandidate(branch, target, version, credentialVersion, false, provider, firstAttempt) : null;
            String reason = initialFailure == null ? branch.failure : initialFailure;
            for (int i = 0; result == null && retryable(reason) && budget.available(provider)
                    && racing.get() && currentWindow(target); i++) {
                long wait = Math.min(FAST_RETRY_INTERVAL_MS, budget.deadline - SystemClock.elapsedRealtime());
                if (wait <= 0) break;
                try {
                    original.get(wait, TimeUnit.MILLISECONDS);
                    break;
                } catch (ExecutionException | CancellationException ended) {
                    break;
                } catch (TimeoutException pending) {
                    if (original.isDone() || !racing.get() || !currentWindow(target) || !budget.take(provider)) break;
                }
                long attempt = firstRetry + i;
                Log.i("FingerprintPay", "FP320-FAST-RETRY app=" + target.identity.packageName + " path=" + provider.path()
                        + " attempt=" + attempt + " reason=" + reason);
                branch = baseline.fork();
                result = captureCandidate(branch, target, version, credentialVersion, false, provider, attempt);
                reason = branch.failure;
            }
            return result;
        });
    }

    private static boolean retryable(String reason) {
        return "ANCHOR_ROOT_PENDING".equals(reason) || "NO_VISIBLE_ANCHOR".equals(reason)
                || "INPUT_NOT_FOUND".equals(reason) || "KEYPAD_INCOMPLETE".equals(reason) || "READER_BUSY".equals(reason)
                || "AUTOFILL_BUSY".equals(reason) || "AUTOFILL_REQUEST_REJECTED".equals(reason)
                || "INCOMPLETE_CONTROLS".equals(reason);
    }

    private Future<CaptureResult> submit(ExecutorCompletionService<CaptureResult> completion,
                                         WorkerBridge.Target target, long version, long credentialVersion,
                                         boolean confirming, CaptureProvider provider, long attempt) {
        PaymentSnapshots branch = fork();
        return submit(completion, () -> captureCandidate(branch, target, version, credentialVersion, confirming, provider, attempt));
    }

    private Future<CaptureResult> submit(ExecutorCompletionService<CaptureResult> completion,
                                         java.util.concurrent.Callable<CaptureResult> job) {
        try {
            return completion.submit(job);
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            return null;
        }
    }

    private PaymentSnapshot autofill(WorkerBridge.Target target, long version, long credentialVersion) {
        stage = "autofill-callback";
        failure = "NO_SNAPSHOT";
        try {
            String[] anchors = autofillAnchors(target, version);
            Bundle snapshot;
            try {
                snapshot = anchors == null ? bridge.weChatAutofill(target) : bridge.weChatAutofill(target, anchors);
            } catch (IllegalStateException unavailable) {
                if (anchors == null || !currentWindow(target)) throw unavailable;
                snapshot = bridge.weChatAutofill(target);
            }
            if (snapshot == null) return null;
            String pending = snapshot.getString(RuntimeProtocol.CAPTURE_RETRY);
            if (pending != null && !snapshot.getBoolean("incomplete")) {
                failure = pending;
                return null;
            }
            cachedAutofill = snapshot.getBoolean("validatedAnchors");
            stage = "autofill-controls";
            Bundle geometry = snapshot.getBundle("paymentGeometry");
            if (geometry != null) {
                lastWeChatAutofill = new org.json.JSONObject()
                        .put("inputMatch", geometry.getString("inputMatch"))
                        .put("passwordCandidates", geometry.getInt("passwordCandidates"))
                        .put("candidateAutofillIdPresent", geometry.getBoolean("candidateAutofillIdPresent"))
                        .put("candidateFocused", geometry.getBoolean("candidateFocused"))
                        .put("candidateInputType", geometry.getInt("candidateInputType"))
                        .put("candidateTextValuePresent", geometry.getBoolean("candidateTextValuePresent"))
                        .put("keyboardUntransformed", geometry.getBoolean("keyboardUntransformed"))
                        .put("inputBounds", geometry.getString("inputBounds"))
                        .put("keyboardBounds", geometry.getString("keyboardBounds"))
                        .put("windowBounds", geometry.getString("windowBounds"));
            }
            if (snapshot.containsKey("autofillTree")) {
                weChatAutofillTree = new org.json.JSONObject()
                        .put("sampledAtMs", snapshot.getLong("treeTimeMs"))
                        .put("truncated", snapshot.getBoolean("treeTruncated"))
                        .put("mappedKeys", snapshot.getInt("treeMappedKeys"))
                        .put("inputMatch", snapshot.getString("treeInputMatch"))
                        .put("columns", snapshot.getString("treeColumns", "parent,className,resourceId,autofillType"))
                        .put("windowColumns", snapshot.getString("treeWindowColumns"))
                        .put("windows", snapshot.getString("treeWindows"))
                        .put("flagBits", snapshot.getString("treeFlagBits"))
                        .put("rows", snapshot.getString("autofillTree"));
            }
            if (snapshot.getBoolean("incomplete")) {
                failure = pending != null ? pending : "INVALID_CONTROLS";
                if (lastWeChatAutofill == null) lastWeChatAutofill = new org.json.JSONObject();
                lastWeChatAutofill.put("visitedNodes", snapshot.getInt("visitedNodes"))
                        .put("mappedKeys", snapshot.getInt("mappedKeys"))
                        .put("keyboardIdentified", snapshot.getBoolean("keyboardIdentified"))
                        .put("inputIdentified", snapshot.getBoolean("inputIdentified"))
                        .put("inputLengthKnown", snapshot.getBoolean("inputLengthKnown"))
                        .put("ambiguous", snapshot.getBoolean("ambiguous"));
                return null;
            }
            return structuredSnapshot(target, credentialVersion, snapshot, CapturePath.AUTOFILL, false);
        } catch (Exception unavailable) {
            failure = unavailable.getClass().getSimpleName();
            return null;
        }
    }

    private String[] autofillAnchors(WorkerBridge.Target target, long version) {
        if (cache == null || !CACHED.supports(target)) return null;
        Set<String> names = new LinkedHashSet<>();
        for (String[] variant : cache.lookup(target, version)) {
            for (String name : variant) if (names.size() < ControlAnchors.MAX_ANCHORS) names.add(name);
        }
        return names.size() < 2 ? null : names.toArray(new String[0]);
    }

    private PaymentSnapshot structuredSnapshot(WorkerBridge.Target target, long credentialVersion, Bundle snapshot,
                                                CapturePath path, boolean confirming) {
        failure = snapshot == null ? "NO_SNAPSHOT" : "INVALID_SNAPSHOT";
        if (snapshot == null) return null;
        stage = "snapshot-controls";
        String provider = path == CapturePath.AUTOFILL ? "autofill" : "accessibility";
        String inputId = snapshot.getString("inputId"), keyboardId = snapshot.getString("keyboardId");
        Rect keyboard = snapshot.getParcelable("keyboard");
        int length = snapshot.getInt("length", -1);
        boolean editable = path != CapturePath.AUTOFILL && snapshot.getBoolean("editable");
        boolean opaqueUnionPay = length == -1 && path == CapturePath.CACHED && appVersion == 3721
                && PaymentResourceAnchors.unionPay(target) && snapshot.getBoolean("verifiedOpaquePin");
        if (inputId == null || keyboardId == null || keyboard == null || keyboard.isEmpty()
                || !target.frame.contains(keyboard) || length < 0 && !opaqueUnionPay || (!editable && length > 6)
                || editable && (confirming ? length == 0 : length != 0)) return null;
        String input = provider + "-input-" + inputId.replace(':', '-');
        String container = provider + "-keyboard-" + keyboardId.replace(':', '-');
        Map<Character, PaymentSnapshot.Key> keys;
        PaymentSnapshot.Key confirmation = null;
        if (editable) {
            Rect button = snapshot.getParcelable("confirmation");
            String id = snapshot.getString("confirmationId");
            if (id == null || button == null || button.isEmpty() || !target.frame.contains(button)
                    || Rect.intersects(button, keyboard)) return null;
            confirmation = bounds(provider + "-confirm-" + id, button);
            keys = EditableKeys.mapping(input);
        } else if (snapshot.containsKey("geometryKeys")) {
            if (!JdPaymentAdapter.textSnapshot(target.identity.packageName, target.activity)) return null;
            keys = geometricKeys(snapshot, container, keyboard);
            if (keys == null) return null;
        } else {
            keys = new java.util.HashMap<>();
            String[] ids = snapshot.getStringArray("keyIds");
            if (path != CapturePath.AUTOFILL && (ids == null || ids.length != 10)) return null;
            for (char digit = '0'; digit <= '9'; digit++) {
                Rect key = snapshot.getParcelable(Character.toString(digit));
                if (key == null || key.isEmpty() || !keyboard.contains(key)) return null;
                String id = ids == null ? Character.toString(digit) : ids[digit - '0'];
                if (id == null) return null;
                keys.put(digit, bounds(container + "-" + id, key));
            }
            if ("com.unionpay".equals(target.identity.packageName)) {
                Rect delete = snapshot.getParcelable("keypadDelete");
                if (delete == null || delete.isEmpty() || !keyboard.contains(delete)) return null;
                PaymentSnapshot.Key backspace = bounds(container + "-delete", delete);
                java.util.ArrayList<PaymentSnapshot.Key> all = new java.util.ArrayList<>(keys.values());
                all.add(backspace);
                if (NumericKeypadLayout.map(all, bounds(container, keyboard), backspace) == null) return null;
            }
        }
        String identity = target.identity.windowId + ":" + input;
        long revision = identity.equals(lastInput) ? inputRevision : inputRevision + 1;
        PaymentSnapshot.InputState state = opaqueUnionPay ? PaymentSnapshot.InputState.UNKNOWN
                : length == 0 ? PaymentSnapshot.InputState.EMPTY : PaymentSnapshot.InputState.NONEMPTY;
        PaymentSnapshot result = new PaymentSnapshot(target.identity, container, SystemClock.elapsedRealtime(), revision,
                credentialVersion, state, keys, target.frame.height() > target.frame.width(), false, length,
                editable ? PaymentSnapshot.KeyCadence.EDITABLE
                        : opaqueUnionPay ? PaymentSnapshot.KeyCadence.CONSERVATIVE : PaymentSnapshot.KeyCadence.VERIFIED_NATIVE,
                bounds(container, keyboard), confirmation);
        lastInput = identity;
        inputRevision = revision;
        inputs = Collections.singleton(input);
        Set<String> controls = new HashSet<>(inputs);
        controls.add(container);
        presentation = new PaymentPresentation(controls);
        stage = provider + "-ready";
        failure = "none";
        inputState = state.name();
        keyCount = keys.size();
        learnedAnchors = snapshot.getStringArray("controlAnchors");
        return result;
    }

    private static PaymentSnapshot.Key bounds(String id, Rect area) {
        return new PaymentSnapshot.Key(id, area.left, area.top, area.right, area.bottom);
    }

    private static Map<Character, PaymentSnapshot.Key> geometricKeys(Bundle snapshot, String container, Rect keyboard) {
        java.util.ArrayList<Rect> areas = snapshot.getParcelableArrayList("geometryKeys");
        java.util.ArrayList<String> ids = snapshot.getStringArrayList("geometryKeyIds");
        java.util.ArrayList<String> labels = snapshot.getStringArrayList("geometryLabels");
        int delete = snapshot.getInt("geometryDelete", -1);
        if (areas == null || ids == null || labels == null || areas.size() != 11
                || ids.size() != areas.size() || labels.size() != areas.size() || delete < 0 || delete >= areas.size())
            return null;
        java.util.ArrayList<PaymentSnapshot.Key> keys = new java.util.ArrayList<>();
        Map<String, String> observed = new java.util.HashMap<>();
        for (int i = 0; i < areas.size(); i++) {
            Rect area = areas.get(i);
            if (area == null || area.isEmpty() || !keyboard.contains(area) || ids.get(i) == null || labels.get(i) == null)
                return null;
            PaymentSnapshot.Key key = bounds(container + "-" + ids.get(i), area);
            if (observed.put(key.view, labels.get(i)) != null) return null;
            keys.add(key);
        }
        Map<Character, PaymentSnapshot.Key> digits = NumericKeypadLayout.map(keys, bounds(container, keyboard), keys.get(delete));
        if (digits == null) return null;
        for (Map.Entry<Character, PaymentSnapshot.Key> digit : digits.entrySet()) {
            String label = observed.get(digit.getValue().view);
            if (!label.isEmpty() && !label.equals(digit.getKey().toString())) return null;
        }
        return digits;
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
        if (error == null && !"READY".equals(code)) failure = code;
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
        if (JdPaymentAdapter.embeddedCashier(target.identity.packageName, target.activity)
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
