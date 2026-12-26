package com.surcumference.fingerprint.runtime.worker;

import android.content.Context;
import android.graphics.Rect;
import android.os.Handler;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import com.surcumference.fingerprint.runtime.core.*;
import com.surcumference.fingerprint.runtime.storage.*;
import com.surcumference.fingerprint.storage.ConfigContract;
import com.surcumference.fingerprint.storage.TeePasswordCipher;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import javax.crypto.Cipher;
import org.json.JSONObject;

final class PaymentWorker implements ObservationLoop.Port, AutoCloseable {
    private static final long SELECTOR_WATCH_MS = 2000;
    private static final long LEGACY_WECHAT_DELAY_MS = 2_000;
    private final Context context;
    private final Handler handler;
    private final WorkerIdentity owner;
    private final WorkerBridge bridge;
    private final RuntimeSettings settings;
    private final CredentialStore credentials;
    private final PaymentSnapshots snapshots;
    private final ObservationLoop observation;
    private final Map<IBinder, Episode> episodes = new LinkedHashMap<>();
    private Episode active;
    private WorkerBridge.Target watchTarget;
    private boolean sampling;
    private InputController input;
    private boolean closed, enrollment, authenticationOwned, systemPrompt;
    private long captures;
    private int dispatchedKeys;
    private long inputStartedAt = -1, inputMillis;
    private long authorizationAt, preparationMillis, authorizationMillis, captureMillis, dispatchMillis, firstKeyMillis;
    private String authorizationStage = "idle";
    private String lastWindowOutcome;
    private WindowIdentity lastPreAuthLogWindow;
    private String lastPreAuthLogSignature;
    private long lastPreAuthLogAt;
    private WindowIdentity matchedWindow;
    private WindowIdentity observedMethodList;
    private PaymentSnapshot pendingAnchor;
    private long matchedAt;
    private android.widget.Toast notice;
    private int notices;
    private final Runnable step = this::inputStep;
    private final Runnable expiry = () -> invalidate(PaymentSessionEngine.Reason.TIMEOUT);
    private final Runnable watch = this::watchPresentation;

    private static final class Episode {
        final PaymentSessionEngine engine = new PaymentSessionEngine();
        final WorkerBridge.Target target;
        final long firstSnapshotAt = SystemClock.elapsedRealtime();
        PaymentSnapshot snapshot;
        JSONObject record;
        Cipher cipher;
        boolean attempted, noticeShown, authenticationStarted, resultLogged;
        Set<String> controls;
        boolean ended;
        int probeFailures;
        long missingSince = -1;
        long selectorWatchUntil;
        Episode(WorkerBridge.Target target) { this.target = target; }
    }

    PaymentWorker(Context context, Handler handler, WorkerIdentity owner, WorkerBridge bridge,
                  RuntimeSettings settings, CredentialStore credentials, java.io.File directory) {
        this.context = context; this.handler = handler; this.owner = owner; this.bridge = bridge;
        this.settings = settings; this.credentials = credentials;
        snapshots = new PaymentSnapshots(bridge, new PaymentControlCache(directory));
        observation = new ObservationLoop(new ObservationLoop.Scheduler() {
            public long now() { return SystemClock.elapsedRealtime(); }
            public boolean post(Runnable work, long delay) { return handler.postDelayed(work, delay); }
            public void remove(Runnable work) { handler.removeCallbacks(work); }
        }, this);
        bridge.observe(new WorkerBridge.Windows() {
            public void changed(WorkerBridge.Target target) {
                windowChanged(target);
            }
            public void closed(IBinder window) {
                snapshots.endCaptureSession(window);
                Episode ended = episodes.remove(window);
                if (ended != null && ended == active) windowChanged(null);
            }
        });
    }

    void windowChanged(WorkerBridge.Target target) {
        if (closed) return;
        pendingAnchor = null;
        boolean accepted = target != null && NativePaymentAdapter.acceptsWindow(target.identity.packageName, target.activity);
        if (!accepted || enrollment) matchedWindow = null;
        else if (!target.identity.sameWindow(matchedWindow)) {
            matchedWindow = target.identity;
            matchedAt = SystemClock.elapsedRealtime();
        }
        String outcome = target == null ? "NO_TARGET" : enrollment ? "ENROLLING" : accepted ? "MATCH" : "ACTIVITY_UNSUPPORTED";
        String detail = "FP320-WINDOW-" + outcome + (target == null ? "" : " app=" + target.identity.packageName);
        if (!detail.equals(lastWindowOutcome)) {
            lastWindowOutcome = detail;
            Log.i("FingerprintPay", detail);
        }
        if (target != null) logPreAuth(target.identity, "WINDOW", "activity=" + target.activity
                + " supported=" + accepted + " enrolling=" + enrollment);
        if (target == null || active == null || !active.target.identity.sameWindow(target.identity)) cancelNotice();
        if (!accepted || enrollment
                || active != null && !active.target.token.equals(target.token)) {
            watchTarget = null; sampling = false; handler.removeCallbacks(watch);
            invalidate(PaymentSessionEngine.Reason.WINDOW_CHANGED);
            for (java.util.Iterator<Episode> iterator = episodes.values().iterator(); iterator.hasNext();) {
                if (!iterator.next().attempted) iterator.remove();
            }
            active = null;
        }
        if (!accepted || enrollment) {
            observedMethodList = null;
            observation.windowChanged(null); return;
        }
        boolean resumed = watchTarget == null || !watchTarget.identity.equals(target.identity);
        if (watchTarget != null) watchTarget = target;
        if (active != null && active.target.identity.equals(target.identity) && busy(active)) return;
        Episode existing = episodes.get(target.token);
        boolean unionPay = PaymentResourceAnchors.unionPay(target);
        if (existing != null && existing.attempted && (!existing.ended || unionPay)) {
            if (active == existing && busy(existing)) invalidate(PaymentSessionEngine.Reason.WINDOW_CHANGED);
            if (active == null) Log.i("FingerprintPay", "FP320-WINDOW-ATTEMPT_RETAINED app=" + target.identity.packageName);
            boolean resumeWatch = resumed && unionPay;
            if (resumeWatch && sampling) observation.windowChanged(null);
            active = existing;
            watchTarget = target;
            sampling = false;
            if (resumeWatch) startSelectorWatch(existing);
            scheduleWatch(resumeWatch);
            return;
        }
        sampling = true; handler.removeCallbacks(watch);
        observation.windowChanged(target.identity);
    }

    private boolean busy(Episode episode) {
        PaymentSessionEngine.State state = episode.engine.state();
        return state == PaymentSessionEngine.State.AUTHENTICATING || state == PaymentSessionEngine.State.AUTHORIZED
                || state == PaymentSessionEngine.State.INPUTTING || state == PaymentSessionEngine.State.CONFIRMING;
    }

    // Brief foreground dialogs can leave less than one normal watch interval to see the list.
    private void startSelectorWatch(Episode episode) {
        episode.probeFailures = 0;
        episode.missingSince = -1;
        episode.selectorWatchUntil = SystemClock.elapsedRealtime() + SELECTOR_WATCH_MS;
    }

    private void scheduleWatch() { scheduleWatch(false); }

    private void scheduleWatch(boolean immediate) {
        handler.removeCallbacks(watch);
        if (closed || enrollment || sampling || watchTarget == null || input != null) return;
        if (active != null) {
            long delay = snapshots.watchDelayMillis(!active.ended && active.missingSince >= 0, active.ended);
            if (SystemClock.elapsedRealtime() < active.selectorWatchUntil)
                delay = Math.min(delay, PaymentSessionEngine.SAMPLE_INTERVAL_MS);
            handler.postDelayed(watch, immediate ? 0 : delay);
        } else if (watchTarget.identity.equals(observedMethodList)) handler.postDelayed(watch, 750);
    }

    private void watchPresentation() {
        WorkerBridge.Target target = bridge.target();
        if (closed || enrollment || authenticationOwned && systemPrompt || watchTarget == null || target == null
                || !watchTarget.identity.equals(target.identity) || sampling || input != null) return;
        if (active == null) {
            if (target.identity.equals(observedMethodList)) {
                sampling = true;
                observation.windowChanged(target.identity);
            }
            return;
        }
        try {
            captures++;
            presentationObserved(target, snapshots.probe(target, active.snapshot.credentialVersion), SystemClock.elapsedRealtime());
            if (active != null) active.probeFailures = 0;
            scheduleWatch();
        } catch (Exception failure) {
            if (active == null || ++active.probeFailures >= 3
                    && (busy(active) || SystemClock.elapsedRealtime() >= active.selectorWatchUntil)) {
                Log.w("FingerprintPay", "FP320-WATCH-FAILED app=" + target.identity.packageName
                        + " error=" + failure.getClass().getSimpleName());
                invalidate(PaymentSessionEngine.Reason.INVALID_SNAPSHOT);
                watchTarget = null; handler.removeCallbacks(watch);
            } else scheduleWatch();
        }
    }

    void presentationObserved(WorkerBridge.Target target, PaymentSnapshots.Probe probe, long now) throws Exception {
        Episode episode = active;
        if (episode == null || !episode.target.token.equals(target.token)) return;
        // UnionPay providers use different control identities across focus changes.
        boolean withdrawn = !PaymentResourceAnchors.unionPay(target) && probe.presentation.withdrawn(episode.controls);
        if (withdrawn && episode.missingSince < 0) episode.missingSince = now;
        if (!withdrawn) episode.missingSince = -1;
        if (!episode.ended && (probe.selecting || withdrawn && now - episode.missingSince >= 100)) {
            invalidate(PaymentSessionEngine.Reason.WINDOW_CHANGED);
            endPaymentEpisode(target);
            episode.ended = true;
        }
        if (episode.ended && !probe.selecting && probe.payment) {
            episodes.remove(target.token); active = null;
            sampling = true; handler.removeCallbacks(watch);
            if (snapshots.resetParallelPath(target) || probe.snapshot == null) observation.windowChanged(target.identity);
            else observation.paymentReturned(probe.snapshot);
        }
    }

    void configurationChanged() throws Exception {
        watchTarget = null; sampling = false; handler.removeCallbacks(watch);
        invalidate(PaymentSessionEngine.Reason.CREDENTIAL_CHANGED);
        bridge.enabled(settings.enabledPaymentMask());
    }
    void enrolling(boolean value) {
        enrollment = value;
        if (value) windowChanged(null);
        else windowChanged(bridge.target());
    }
    JSONObject status() throws Exception {
        return new JSONObject().put("captures", captures).put("state", active == null ? "OBSERVING" : active.engine.state().name())
                .put("reason", active == null ? "NONE" : active.engine.reason().name())
                .put("authorizationStage", authorizationStage).put("dispatchedKeys", dispatchedKeys)
                .put("inputDurationMs", inputStartedAt < 0 ? inputMillis : SystemClock.elapsedRealtime() - inputStartedAt)
                .put("promptPreparationMs", preparationMillis).put("authorizationToInputMs", authorizationMillis)
                .put("probeFailures", active == null ? 0 : active.probeFailures).put("notices", notices)
                .put("inputCaptureMs", captureMillis).put("inputDispatchMs", dispatchMillis).put("firstKeyMs", firstKeyMillis)
                .put("observation", snapshots.status());
    }

    @Override public PaymentSnapshot capture(WindowIdentity window) throws Exception {
        return capture(window, false);
    }

    private PaymentSnapshot capture(WindowIdentity window, boolean confirming) throws Exception {
        WorkerBridge.Target target = bridge.target();
        if (closed || enrollment || target == null || !target.identity.equals(window)
                || !NativePaymentAdapter.acceptsWindow(window.packageName, target.activity)) throw new IllegalStateException("Window changed");
        JSONObject state = settings.read(window.packageName), app = state.getJSONObject("settings");
        if (!settings.enabled(window.packageName) || app.optBoolean("hasPassword") && !app.optBoolean("switch_on1"))
            throw new IllegalStateException("Payment disabled");
        long credentialVersion = app.optBoolean("hasPassword") ? credentials.forPayment(context, window.packageName, window.uid).getLong("version") : 0;
        android.content.pm.PackageInfo info = context.getPackageManager().getPackageInfo(window.packageName, 0);
        long version = android.os.Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
        captures++;
        PaymentSnapshot snapshot;
        try {
            snapshot = snapshots.read(target, version, credentialVersion, confirming);
        } catch (Exception failure) {
            logPreAuth(window, "CAPTURE_EXCEPTION", "confirming=" + confirming + " type="
                    + failure.getClass().getSimpleName() + " " + snapshotFailureDetail());
            throw failure;
        }
        logPreAuth(window, snapshot == null ? "CAPTURE_EMPTY" : "CAPTURE_READY", "confirming=" + confirming
                + " " + (snapshot == null ? snapshotFailureDetail() : snapshotDetail(snapshot)));
        if (!confirming) observePaymentMethodList(target, snapshots.capturedPaymentMethodList());
        return snapshot;
    }

    void observePaymentMethodList(WorkerBridge.Target target, boolean selecting) throws Exception {
        if (!selecting) observedMethodList = null;
        else if (active == null && !authenticationOwned && input == null && !target.identity.equals(observedMethodList)) {
            endPaymentEpisode(target);
            observedMethodList = target.identity;
        }
    }

    private void endPaymentEpisode(WorkerBridge.Target target) throws Exception {
        bridge.endEpisode(target);
        snapshots.endCaptureSession(target.token);
    }

    private PaymentSnapshot captureFresh(WindowIdentity window, boolean confirming) throws Exception {
        PaymentSnapshot result = capture(window, confirming);
        if (result != null && result.window.equals(window)
                && SystemClock.elapsedRealtime() - result.capturedAt > PaymentSessionEngine.MAX_SNAPSHOT_AGE_MS)
            return capture(window, confirming);
        return result;
    }

    @Override public boolean observed(WindowIdentity window, PaymentSnapshot snapshot) {
        WorkerBridge.Target target = bridge.target();
        if (target == null || !target.identity.equals(window) || enrollment) {
            logPreAuth(window, enrollment ? "ENROLLING" : target == null ? "NO_TARGET" : "WINDOW_CHANGED", "snapshot=discarded");
            return false;
        }
        Episode episode = episodes.get(target.token);
        if (episode != null && !episode.attempted && !episode.noticeShown && !episode.target.identity.equals(target.identity)) {
            episodes.remove(target.token); episode = null;
        }
        if (snapshot == null) {
            pendingAnchor = null;
            logPreAuth(window, "SNAPSHOT_MISSING", snapshotFailureDetail());
            if (episode == null) {
                if (!window.equals(observedMethodList)) return true;
                watchTarget = target;
            }
            sampling = false; scheduleWatch(); return false;
        }
        if ((episode == null || !episode.attempted) && SystemClock.elapsedRealtime() - snapshot.capturedAt > PaymentSessionEngine.MAX_SNAPSHOT_AGE_MS) {
            logPreAuth(window, "SNAPSHOT_STALE", "ageMs=" + (SystemClock.elapsedRealtime() - snapshot.capturedAt));
            return true;
        }
        boolean flybird = android13FlybirdKeypad(snapshot);
        if ((episode == null || !episode.attempted) && snapshot.credentialVersion > 0
                && (flybird || PaymentResourceAnchors.preferForTarget(target) && snapshots.usesDirectAnchors(window))) {
            if (pendingAnchor == null || !pendingAnchor.stableWith(snapshot)) {
                String anchorReason = pendingAnchor == null ? "first-snapshot" : "layout-changed";
                if (flybird && pendingAnchor != null && pendingAnchor.samePage(snapshot))
                    logSnapshotDifference("FP320-CAP-PREAUTH", "geometry-changed", pendingAnchor, snapshot);
                pendingAnchor = snapshot;
                logPreAuth(window, "ANCHOR_WAIT", snapshotDetail(snapshot) + " reason=" + anchorReason);
                return true;
            }
            if (snapshot.capturedAt - pendingAnchor.capturedAt < PaymentSessionEngine.SAMPLE_INTERVAL_MS) {
                logPreAuth(window, "ANCHOR_WAIT", snapshotDetail(snapshot) + " reason=sample-interval");
                return true;
            }
        }
        pendingAnchor = null;
        if (episode == null) {
            if (episodes.size() >= 16) {
                logPreAuth(window, "EPISODE_LIMIT", "activeEpisodes=" + episodes.size());
                return false;
            }
            episode = new Episode(target); episodes.put(target.token, episode);
        }
        active = episode; episode.snapshot = snapshot;
        if (episode.controls == null) episode.controls = snapshots.controls(snapshot);
        watchTarget = target;
        if (snapshot.credentialVersion > 0 && !bridge.inputAvailable()) {
            Log.w("FingerprintPay", "FP320-INPUT-UNAVAILABLE app=" + target.identity.packageName);
            logPreAuth(window, "INPUT_UNAVAILABLE", snapshotDetail(snapshot));
            sampling = false; scheduleWatch(); return false;
        }
        PaymentSessionEngine.Authentication authentication = episode.engine.observe(snapshot, SystemClock.elapsedRealtime());
        logPreAuth(window, authentication == null ? "ENGINE_WAIT" : "AUTH_READY", snapshotDetail(snapshot)
                + " engineState=" + episode.engine.state() + " engineReason=" + episode.engine.reason());
        if (episode.engine.state() == PaymentSessionEngine.State.CREDENTIAL_REQUIRED && !episode.noticeShown) {
            snapshots.confirmPresentation();
            Episode missing = episode;
            handler.post(() -> missingCredential(missing, snapshot.window));
        }
        if (authentication != null) {
            snapshots.confirmPresentation();
            sampling = false;
            Episode next = episode;
            handler.post(() -> authenticate(next, authentication));
            scheduleWatch();
            return false;
        }
        sampling = false;
        scheduleWatch();
        return false;
    }

    private String snapshotFailureDetail() {
        try {
            JSONObject status = snapshots.status();
            return "captureStage=" + status.optString("stage", "unknown")
                    + " captureReason=" + status.optString("failure", "unknown")
                    + " mappedKeys=" + status.optInt("keys", 0)
                    + " inputState=" + status.optString("input", "UNKNOWN");
        } catch (org.json.JSONException unavailable) {
            return "captureStage=unknown captureReason=STATUS_UNAVAILABLE";
        }
    }

    private static String snapshotDetail(PaymentSnapshot snapshot) {
        return "mappedKeys=" + snapshot.keys.size() + " inputIdentified=" + snapshot.inputIdentified
                + " inputState=" + snapshot.input + " lengthKnown=" + (snapshot.inputLength >= 0);
    }

    private void logPreAuth(WindowIdentity window, String outcome, String detail) {
        if (window == null || !"com.tencent.mm".equals(window.packageName)) return;
        String signature = outcome + " " + detail;
        long now = SystemClock.elapsedRealtime();
        if (window.equals(lastPreAuthLogWindow) && signature.equals(lastPreAuthLogSignature)
                && now - lastPreAuthLogAt < 2000) return;
        lastPreAuthLogWindow = window;
        lastPreAuthLogSignature = signature;
        lastPreAuthLogAt = now;
        Log.i("FingerprintPay", "FP320-PREAUTH app=com.tencent.mm outcome=" + outcome + " " + detail);
    }


    private void missingCredential(Episode episode, WindowIdentity window) {
        try {
            WorkerBridge.Target target = bridge.target();
            if (closed || enrollment || active != episode || episode.noticeShown || target == null || !target.identity.equals(window)
                    || !settings.enabled(window.packageName) || settings.read(window.packageName).getJSONObject("settings").optBoolean("hasPassword")) return;
            episode.noticeShown = showPaymentNotice(window, ConfigContract.PASSWORD_MISSING_NOTICE);
        } catch (Exception unavailable) {
            Log.w("FingerprintPay", "Payment notice unavailable: " + unavailable.getClass().getSimpleName());
        }
    }

    private boolean showPaymentNotice(WindowIdentity window, String message) {
        try {
            android.hardware.display.DisplayManager displays = (android.hardware.display.DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            android.view.Display display = displays == null ? null : displays.getDisplay(window.displayId);
            if (display == null) return false;
            cancelNotice();
            notice = android.widget.Toast.makeText(context.createDisplayContext(display), message, android.widget.Toast.LENGTH_LONG);
            notice.show();
            notices++;
            return true;
        } catch (RuntimeException unavailable) {
            Log.w("FingerprintPay", "Payment notice unavailable: " + unavailable.getClass().getSimpleName());
            return false;
        }
    }

    private void cancelNotice() {
        if (notice != null) { notice.cancel(); notice = null; }
    }

    private void authenticate(Episode episode, PaymentSessionEngine.Authentication authentication) {
        if (closed || enrollment || active != episode || episode.engine.state() != PaymentSessionEngine.State.AUTHENTICATING) return;
        authorizationStage = "prepare";
        episode.authenticationStarted = true;
        episode.resultLogged = false;
        dispatchedKeys = 0;
        inputStartedAt = -1; inputMillis = 0;
        authorizationMillis = captureMillis = dispatchMillis = firstKeyMillis = 0;
        try {
            JSONObject options = settings.read(authentication.window.packageName).getJSONObject("settings");
            episode.record = credentials.forPayment(context, authentication.window.packageName, authentication.window.uid);
            if (episode.record.getLong("version") != authentication.credentialVersion) throw new SecurityException("Credential changed");
            CredentialStore.Protection protection = CredentialStore.Protection.valueOf(episode.record.getString("protection"));
            episode.cipher = protection == CredentialStore.Protection.SOFTWARE ? null
                    : TeePasswordCipher.decryption(episode.record.getJSONObject("credential"), owner.keyNamespace(), owner.userId, authentication.window.packageName);
            boolean underDisplay = !options.optBoolean("fingerprint_icon");
            boolean platformPromptAvailable = com.surcumference.fingerprint.runtime.bridge.RuntimeProtocol.supportsSystemFingerprintPrompt();
            boolean biometricApi = options.optBoolean("biometric_api");
            boolean platformPromptRequired = platformPromptAvailable && !biometricApi
                    && com.surcumference.fingerprint.sensor.SensorLocation.requiresPlatformPrompt(context, underDisplay)
                    && !bridge.supportsLegacyPrompt(episode.target);
            int presentation = platformPromptAvailable && biometricApi || platformPromptRequired
                    ? com.surcumference.fingerprint.runtime.bridge.RuntimeProtocol.PROMPT_SYSTEM
                    : biometricApi ? com.surcumference.fingerprint.runtime.bridge.RuntimeProtocol.PROMPT_DIALOG
                    : underDisplay && options.optBoolean("hide_fingerprint_dialog")
                    ? com.surcumference.fingerprint.runtime.bridge.RuntimeProtocol.PROMPT_HIDDEN
                    : underDisplay ? com.surcumference.fingerprint.runtime.bridge.RuntimeProtocol.PROMPT_UNDER_DISPLAY
                    : com.surcumference.fingerprint.runtime.bridge.RuntimeProtocol.PROMPT_DIALOG;
            systemPrompt = presentation == com.surcumference.fingerprint.runtime.bridge.RuntimeProtocol.PROMPT_SYSTEM;
            int volume = options.optBoolean("volume_down_monitor_enabled") && !systemPrompt ? KeyEvent.KEYCODE_VOLUME_DOWN : 0;
            bridge.protect(episode.target, keyboardBounds(episode.snapshot), authentication.deadline, volume, authentication.credentialVersion);
            handler.postDelayed(expiry, Math.max(0, authentication.deadline - SystemClock.elapsedRealtime()));
            authenticationOwned = true;
            long requestedAt = SystemClock.elapsedRealtime();
            preparationMillis = requestedAt - (authentication.deadline - PaymentSessionEngine.AUTH_TIMEOUT_MS);
            authorizationStage = "authenticating";
            Log.i("FingerprintPay", "FP320-AUTH-REQUEST app=" + authentication.window.packageName
                    + " presentation=" + presentation + " prepareMs=" + preparationMillis
                    + " matchToRequestMs=" + (authentication.window.sameWindow(matchedWindow) ? requestedAt - matchedAt : -1)
                    + " firstSnapshotToRequestMs=" + (requestedAt - episode.firstSnapshotAt));
            bridge.authenticate(episode.cipher, protection, "验证支付密码", presentation, new EnrollmentSession.Authentication.Callback() {
                public void success(Cipher cipher) { authenticationOwned = false; authorized(episode, authentication, cipher, 0); }
                public void failed() { authenticationOwned = false; if (active == episode) invalidate(PaymentSessionEngine.Reason.AUTH_FAILED); }
                public void canceled() { authenticationOwned = false; if (active == episode) invalidate(PaymentSessionEngine.Reason.USER_CANCEL); }
                public void inputNotReady() {
                    authenticationOwned = false;
                    if (active != episode) return;
                    authorizationStage = "input-restoration";
                    invalidate(PaymentSessionEngine.Reason.TIMEOUT);
                    WorkerBridge.Target target = bridge.target();
                    if (target != null && target.identity.equals(authentication.window)) {
                        showPaymentNotice(authentication.window, "暂时无法自动输入，请手动输入支付密码");
                    }
                }
            });
            episode.attempted = true;
        } catch (Exception failure) {
            Log.w("FingerprintPay", "FP320-AUTH-START_FAILED stage=" + authorizationStage
                    + " error=" + failure.getClass().getSimpleName());
            invalidate(PaymentSessionEngine.Reason.AUTH_FAILED);
        }
    }

    private void authorized(Episode episode, PaymentSessionEngine.Authentication authentication, Cipher cipher, int attempt) {
        if (attempt == 0) {
            if (closed || enrollment || active != episode || cipher != episode.cipher
                    || episode.engine.state() != PaymentSessionEngine.State.AUTHENTICATING) return;
            authorizationAt = SystemClock.elapsedRealtime();
            if (PaymentSnapshots.legacyWeChat(authentication.window)) {
                // Capture after the diagnostic delay to keep both samples fresh.
                authorizationStage = "keyboard-delay";
                if (!handler.postDelayed(() -> authorized(episode, authentication, cipher, 0, null),
                        LEGACY_WECHAT_DELAY_MS)) invalidate(PaymentSessionEngine.Reason.TIMEOUT);
                return;
            }
        }
        authorized(episode, authentication, cipher, attempt, null);
    }

    private void authorized(Episode episode, PaymentSessionEngine.Authentication authentication, Cipher cipher,
                            int attempt, PaymentSnapshot first) {
        if (closed || enrollment || active != episode || cipher != episode.cipher
                || episode.engine.state() != PaymentSessionEngine.State.AUTHENTICATING) return;
        char[] password = null;
        boolean deferred = false;
        try {
            if ((attempt > 0 || PaymentSnapshots.legacyWeChat(authentication.window))
                    && (!bridge.leaseValid() || SystemClock.elapsedRealtime() >= authentication.deadline)) {
                invalidate(bridge.leaseValid() ? PaymentSessionEngine.Reason.TIMEOUT : PaymentSessionEngine.Reason.WINDOW_CHANGED);
                return;
            }
            authorizationStage = "snapshot";
            PaymentSnapshot original = episode.snapshot;
            PaymentSnapshot current = captureFresh(authentication.window, false);
            PaymentSnapshot previous = first;
            for (int retry = attempt; ; retry++) {
                if (current != null && (!authentication.window.equals(current.window)
                        || authentication.credentialVersion != current.credentialVersion)) break;
                // Android 8 can expose all ten keys before the WeChat input field is available.
                if (first != null || needsKeyboardCheck(original) || needsKeyboardCheck(current)) {
                    if (current != null && (current.input == PaymentSnapshot.InputState.NONEMPTY
                            || !original.canRefreshAfterAuthentication(current))) {
                        invalidate(PaymentSessionEngine.Reason.INVALID_SNAPSHOT);
                        return;
                    }
                    if (first != null && first.stillCoversControlCenters(current)
                            && current.capturedAt - first.capturedAt >= PaymentSessionEngine.SAMPLE_INTERVAL_MS
                            && SystemClock.elapsedRealtime() - first.capturedAt <= PaymentSessionEngine.MAX_SNAPSHOT_AGE_MS) {
                        Log.i("FingerprintPay", "FP320-CAP-POSTAUTH app=com.tencent.mm keyboardStable=true"
                                + " inputIdentified=" + current.inputIdentified + " cadence=" + current.cadence);
                        break;
                    }
                    if (retry < 2) {
                        int next = retry + 1;
                        PaymentSnapshot sample = current;
                        deferred = handler.postDelayed(() -> authorized(episode, authentication, cipher, next, sample),
                                PaymentSessionEngine.SAMPLE_INTERVAL_MS);
                    }
                    if (!deferred) invalidate(PaymentSessionEngine.Reason.INVALID_SNAPSHOT);
                    return;
                }
                if (retry >= 2 || original.stableWith(current) || previous != null
                        && previous.stillCoversControlCenters(current) && previous.capturedAt < current.capturedAt) break;
                previous = original.canRefreshAfterAuthentication(current) ? current : null;
                logSnapshotDifference("FP320-CAP-POSTAUTH", "resample", original, current);
                // QQ can expose only the closing prompt for several frames after success.
                if (current == null && snapshots.waitForQqKeyboard(authentication.window)) {
                    int next = retry + 1;
                    deferred = handler.postDelayed(() -> authorized(episode, authentication, cipher, next),
                            PaymentSnapshots.CAPTURE_RETRY_INTERVAL_MS);
                    if (deferred) return;
                    break;
                }
                current = captureFresh(authentication.window, false);
            }
            if (!episode.engine.authenticated(authentication, previous, current, SystemClock.elapsedRealtime())) {
                logSnapshotDifference("FP320-CAP-POSTAUTH", "rejected", original, current);
                release();
                return;
            }
            boolean layoutRefreshed = !original.stableWith(current);
            if (layoutRefreshed)
                logSnapshotDifference("FP320-CAP-POSTAUTH", "relative-layout-confirmed", original, current);
            authorizationStage = "credential";
            JSONObject latest = credentials.forPayment(context, authentication.window.packageName, authentication.window.uid);
            if (latest.getLong("version") != authentication.credentialVersion) throw new SecurityException("Credential changed");
            JSONObject record = latest.getJSONObject("credential");
            authorizationStage = "decrypt";
            password = (cipher == null ? credentials.softwareCipher().decrypt(record, owner.keyNamespace(), owner.userId, authentication.window.packageName)
                    : TeePasswordCipher.decrypt(cipher, record)).toCharArray();
            authorizationStage = "beginInput";
            input = new InputController(episode.engine, new InputController.Port() {
                public PaymentSnapshot snapshot() throws Exception {
                    long started = SystemClock.elapsedRealtime();
                    try { return capture(authentication.window); }
                    finally { captureMillis += SystemClock.elapsedRealtime() - started; }
                }
                public long now() { return SystemClock.elapsedRealtime(); }
                public boolean leaseValid() { return bridge.leaseValid(); }
                public void begin(PaymentSessionEngine.InputPlan plan, PaymentSnapshot snapshot) throws Exception {
                    boolean editable = snapshot.cadence == PaymentSnapshot.KeyCadence.EDITABLE;
                    int editableBackspaces = editable ? plan.backspaces() : 0;
                    bridge.beginInput(plan.actions(), authentication.credentialVersion, editable, rect(snapshot.confirmation),
                            !original.stableWith(snapshot) || editableBackspaces > 0 ? keyboardBounds(snapshot) : null,
                            editableBackspaces, editableBackspaces > 0 ? rect(snapshot.backspace) : null);
                    Log.i("FingerprintPay", "FP320-INPUT-PLAN app=" + authentication.window.packageName
                            + " state=" + snapshot.input + " inputFound=" + snapshot.inputIdentified
                            + " backspaceFound=" + (snapshot.backspace != null)
                            + " clearCount=" + plan.backspaces());
                }
                public boolean dispatch(PaymentSessionEngine.InputPermit permit) throws Exception {
                    long started = SystemClock.elapsedRealtime();
                    try {
                        boolean sent = permit.key.editable() ? bridge.character(permit.key.keyCode, permit.key.metaState)
                                : bridge.tap((permit.key.left + permit.key.right) / 2f, (permit.key.top + permit.key.bottom) / 2f);
                        if (sent && !permit.backspace) {
                            if (dispatchedKeys++ == 0) firstKeyMillis = SystemClock.elapsedRealtime() - authorizationAt;
                        }
                        return sent;
                    } catch (Exception failure) {
                        android.util.Log.w("FingerprintPay", "Payment input dispatch unavailable: " + failure.getClass().getSimpleName());
                        throw failure;
                    } finally { dispatchMillis += SystemClock.elapsedRealtime() - started; }
                }
                public void release() { PaymentWorker.this.release(); }
                public PaymentSnapshot confirmationSnapshot() throws Exception { return captureFresh(authentication.window, true); }
                public boolean confirm(PaymentSessionEngine.InputPermit permit) throws Exception { return bridge.confirm(); }
            });
            handler.removeCallbacks(expiry);
            handler.postDelayed(expiry, PaymentSessionEngine.INPUT_TIMEOUT_MS);
            inputStartedAt = SystemClock.elapsedRealtime();
            if (input.start(password, current)) {
                authorizationMillis = SystemClock.elapsedRealtime() - authorizationAt;
                authorizationStage = "input"; handler.post(step);
            } else release();
        } catch (Exception failure) {
            Log.w("FingerprintPay", "FP320-POSTAUTH-FAILED stage=" + authorizationStage
                    + " error=" + failure.getClass().getSimpleName());
            invalidate(PaymentSessionEngine.Reason.INPUT_FAILED);
        }
        finally {
            if (password != null) Arrays.fill(password, '\0');
            if (!deferred) { episode.cipher = null; episode.record = null; }
        }
    }

    private static boolean needsKeyboardCheck(PaymentSnapshot snapshot) {
        return snapshot != null && PaymentSnapshots.legacyWeChat(snapshot.window)
                && snapshot.cadence == PaymentSnapshot.KeyCadence.CONSERVATIVE
                && snapshot.input == PaymentSnapshot.InputState.UNKNOWN && snapshot.keys.size() == 10;
    }

    private static boolean android13FlybirdKeypad(PaymentSnapshot snapshot) {
        String pkg = snapshot.window.packageName;
        return android.os.Build.VERSION.SDK_INT == 33
                && ("com.eg.android.AlipayGphone".equals(pkg) || "com.taobao.taobao".equals(pkg))
                && snapshot.keys.size() == 10
                && snapshot.container.startsWith("accessibility-keyboard-");
    }

    private static boolean sameKeyNodes(PaymentSnapshot previous, PaymentSnapshot current) {
        if (previous.keys.size() != current.keys.size()) return false;
        for (Map.Entry<Character, PaymentSnapshot.Key> entry : previous.keys.entrySet()) {
            PaymentSnapshot.Key key = current.keys.get(entry.getKey());
            if (key == null || !key.view.equals(entry.getValue().view)) return false;
        }
        return true;
    }

    private static void logSnapshotDifference(String phase, String result, PaymentSnapshot previous, PaymentSnapshot current) {
        Log.i("FingerprintPay", phase + " outcome=" + result
                + " app=" + previous.window.packageName + " snapshotAvailable=" + (current != null)
                + (current == null ? "" : " sameWindow=" + previous.window.equals(current.window)
                + " samePage=" + previous.samePage(current) + " sameKeyboard=" + java.util.Objects.equals(previous.keyboard, current.keyboard)
                + " sameKeys=" + previous.keys.equals(current.keys) + " empty=" + (current.input == PaymentSnapshot.InputState.EMPTY)
                + " sameKeyNodes=" + sameKeyNodes(previous, current)
                + " originalBounds=" + keyBounds(previous.keyboard) + " currentBounds=" + keyBounds(current.keyboard)
                + " ageMs=" + (SystemClock.elapsedRealtime() - current.capturedAt)));
    }

    private static String keyBounds(PaymentSnapshot.Key key) {
        return key == null ? "none" : key.left + "," + key.top + "," + key.right + "," + key.bottom;
    }

    private static Rect keyboardBounds(PaymentSnapshot snapshot) {
        PaymentSnapshot.Key keyboard = snapshot.keyboard;
        if (keyboard != null) return rect(keyboard);
        Rect bounds = new Rect();
        for (PaymentSnapshot.Key key : snapshot.keys.values()) bounds.union(key.left, key.top, key.right, key.bottom);
        return bounds;
    }
    private static Rect rect(PaymentSnapshot.Key key) {
        return key == null ? null : new Rect(key.left, key.top, key.right, key.bottom);
    }
    private void inputStep() { if (input != null && input.step()) handler.postDelayed(step, input.delayMillis()); }
    @Override public void invalidated(PaymentSessionEngine.Reason reason) {
        if (sampling && active == null && (reason == PaymentSessionEngine.Reason.TIMEOUT
                || reason == PaymentSessionEngine.Reason.INVALID_SNAPSHOT)) {
            WorkerBridge.Target target = bridge.target();
            if (target != null && target.identity.sameWindow(matchedWindow))
                Log.i("FingerprintPay", "FP320-OBSERVATION-STOP app=" + target.identity.packageName
                        + " stage=before-auth reason=" + reason + " elapsedMs=" + (SystemClock.elapsedRealtime() - matchedAt));
        }
        sampling = false;
        invalidate(reason);
    }
    void invalidate(PaymentSessionEngine.Reason reason) {
        WorkerBridge.Target target = bridge.target();
        if (reason != PaymentSessionEngine.Reason.WINDOW_CHANGED || active == null || target == null
                || active.engine.state() != PaymentSessionEngine.State.CREDENTIAL_REQUIRED
                || !active.target.identity.sameWindow(target.identity)) cancelNotice();
        if (active != null) {
            active.engine.invalidate(reason);
            if (reason == PaymentSessionEngine.Reason.USER_CANCEL && PaymentResourceAnchors.unionPay(active.target))
                startSelectorWatch(active);
        }
        InputController previous = input; input = null;
        if (previous != null) previous.close();
        if (authenticationOwned) { authenticationOwned = false; bridge.cancel(); }
        release();
    }
    private void release() {
        input = null;
        if (inputStartedAt >= 0) { inputMillis = SystemClock.elapsedRealtime() - inputStartedAt; inputStartedAt = -1; }
        if (active != null && active.authenticationStarted && !active.resultLogged) {
            PaymentSessionEngine.State state = active.engine.state();
            if (state == PaymentSessionEngine.State.COMPLETE || state == PaymentSessionEngine.State.INVALIDATED
                    || state == PaymentSessionEngine.State.CANCELLED || state == PaymentSessionEngine.State.FAILED) {
                active.resultLogged = true;
                Log.i("FingerprintPay", "FP320-SESSION-" + state + " app=" + active.target.identity.packageName
                        + " stage=" + authorizationStage + " reason=" + active.engine.reason()
                        + " inputStarted=" + (dispatchedKeys > 0) + " inputMs=" + inputMillis
                        + " authToInputMs=" + authorizationMillis + " firstKeyMs=" + firstKeyMillis
                        + " dispatchMs=" + dispatchMillis + " recaptureMs=" + captureMillis);
            }
        }
        handler.removeCallbacks(step); handler.removeCallbacks(expiry); bridge.release();
        if (active != null) { active.cipher = null; active.record = null; }
        scheduleWatch();
    }
    @Override public void close() { closed = true; handler.removeCallbacks(watch); observation.close(); invalidate(PaymentSessionEngine.Reason.SERVICE_DIED); snapshots.close(); episodes.clear(); }
}
