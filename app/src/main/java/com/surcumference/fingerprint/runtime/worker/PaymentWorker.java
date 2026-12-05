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
    private WindowIdentity matchedWindow;
    private WindowIdentity observedMethodList;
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
        Episode(WorkerBridge.Target target) { this.target = target; }
    }

    PaymentWorker(Context context, Handler handler, WorkerIdentity owner, WorkerBridge bridge,
                  RuntimeSettings settings, CredentialStore credentials) {
        this.context = context; this.handler = handler; this.owner = owner; this.bridge = bridge;
        this.settings = settings; this.credentials = credentials; snapshots = new PaymentSnapshots(bridge, context);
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
                Episode ended = episodes.remove(window);
                if (ended != null && ended == active) windowChanged(null);
            }
        });
    }

    void windowChanged(WorkerBridge.Target target) {
        if (closed) return;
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
        if (target == null || active == null || !active.target.identity.sameWindow(target.identity)) cancelNotice();
        if (!accepted || enrollment
                || active != null && !active.target.token.equals(target.token)) {
            watchTarget = null; sampling = false; handler.removeCallbacks(watch);
            invalidate(PaymentSessionEngine.Reason.WINDOW_CHANGED);
            episodes.clear(); active = null;
        }
        if (!accepted || enrollment) {
            observedMethodList = null;
            observation.windowChanged(null); return;
        }
        if (watchTarget != null) watchTarget = target;
        if (active != null && active.target.identity.equals(target.identity) && busy(active)) return;
        sampling = true; handler.removeCallbacks(watch);
        observation.windowChanged(target.identity);
    }

    private boolean busy(Episode episode) {
        PaymentSessionEngine.State state = episode.engine.state();
        return state == PaymentSessionEngine.State.AUTHENTICATING || state == PaymentSessionEngine.State.AUTHORIZED
                || state == PaymentSessionEngine.State.INPUTTING || state == PaymentSessionEngine.State.CONFIRMING;
    }

    private void scheduleWatch() {
        handler.removeCallbacks(watch);
        if (closed || enrollment || sampling || watchTarget == null || input != null) return;
        if (active != null) handler.postDelayed(watch, snapshots.watchDelayMillis(!active.ended && active.missingSince >= 0, active.ended));
        else if (watchTarget.identity.equals(observedMethodList)) handler.postDelayed(watch, 750);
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
            if (active == null || ++active.probeFailures >= 3) {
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
        boolean withdrawn = probe.presentation.withdrawn(episode.controls);
        if (withdrawn && episode.missingSince < 0) episode.missingSince = now;
        if (!withdrawn) episode.missingSince = -1;
        if (!episode.ended && (probe.selecting || withdrawn && now - episode.missingSince >= 100)) {
            invalidate(PaymentSessionEngine.Reason.WINDOW_CHANGED);
            bridge.endEpisode(target);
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
        int mask = 0;
        for (int i = 0; i < ConfigContract.PACKAGES.size(); i++) {
            JSONObject state = settings.read(ConfigContract.PACKAGES.get(i));
            JSONObject app = state.getJSONObject("settings");
            if (state.getJSONObject("globals").optBoolean("license_agree") && app.optBoolean("scope")
                    && (!app.optBoolean("hasPassword") || app.optBoolean("switch_on1"))) mask |= 1 << i;
        }
        bridge.enabled(mask);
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
        PaymentSnapshot snapshot = snapshots.read(target, version, credentialVersion, confirming);
        if (!confirming) observePaymentMethodList(target, snapshots.capturedPaymentMethodList());
        return snapshot;
    }

    void observePaymentMethodList(WorkerBridge.Target target, boolean selecting) throws Exception {
        if (!selecting) observedMethodList = null;
        else if (active == null && !authenticationOwned && input == null && !target.identity.equals(observedMethodList)) {
            bridge.endEpisode(target);
            observedMethodList = target.identity;
        }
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
        if (target == null || !target.identity.equals(window) || enrollment) return false;
        Episode episode = episodes.get(target.token);
        if (episode != null && !episode.attempted && !episode.noticeShown && !episode.target.identity.equals(target.identity)) {
            episodes.remove(target.token); episode = null;
        }
        if (snapshot == null) {
            if (episode == null) {
                if (!window.equals(observedMethodList)) return true;
                watchTarget = target;
            }
            sampling = false; scheduleWatch(); return false;
        }
        if ((episode == null || !episode.attempted) && SystemClock.elapsedRealtime() - snapshot.capturedAt > PaymentSessionEngine.MAX_SNAPSHOT_AGE_MS)
            return true;
        if (episode == null) {
            if (episodes.size() >= 16) return false;
            episode = new Episode(target); episodes.put(target.token, episode);
        }
        active = episode; episode.snapshot = snapshot;
        if (episode.controls == null) episode.controls = snapshots.controls(snapshot.container);
        watchTarget = target;
        if (snapshot.credentialVersion > 0 && !bridge.inputAvailable()) {
            Log.w("FingerprintPay", "FP320-INPUT-UNAVAILABLE app=" + target.identity.packageName);
            sampling = false; scheduleWatch(); return false;
        }
        PaymentSessionEngine.Authentication authentication = episode.engine.observe(snapshot, SystemClock.elapsedRealtime());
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


    private void missingCredential(Episode episode, WindowIdentity window) {
        try {
            WorkerBridge.Target target = bridge.target();
            if (closed || enrollment || active != episode || episode.noticeShown || target == null || !target.identity.equals(window)
                    || !settings.enabled(window.packageName) || settings.read(window.packageName).getJSONObject("settings").optBoolean("hasPassword")) return;
            android.hardware.display.DisplayManager displays = (android.hardware.display.DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            android.view.Display display = displays == null ? null : displays.getDisplay(window.displayId);
            if (display == null) return;
            cancelNotice();
            notice = android.widget.Toast.makeText(context.createDisplayContext(display), ConfigContract.PASSWORD_MISSING_NOTICE, android.widget.Toast.LENGTH_LONG);
            notice.show(); episode.noticeShown = true; notices++;
        } catch (Exception unavailable) {
            android.util.Log.w("FingerprintPay", "Payment notice unavailable: " + unavailable.getClass().getSimpleName());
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
            Rect keyboard = new Rect();
            if (episode.snapshot.keyboard != null) {
                PaymentSnapshot.Key area = episode.snapshot.keyboard;
                keyboard.set(area.left, area.top, area.right, area.bottom);
            } else for (PaymentSnapshot.Key key : episode.snapshot.keys.values()) keyboard.union(key.left, key.top, key.right, key.bottom);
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
            bridge.protect(episode.target, keyboard, authentication.deadline, volume, authentication.credentialVersion);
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
                public void success(Cipher cipher) { authenticationOwned = false; authorized(episode, authentication, cipher); }
                public void failed() { authenticationOwned = false; if (active == episode) invalidate(PaymentSessionEngine.Reason.AUTH_FAILED); }
                public void canceled() { authenticationOwned = false; if (active == episode) invalidate(PaymentSessionEngine.Reason.USER_CANCEL); }
            });
            episode.attempted = true;
        } catch (Exception failure) {
            Log.w("FingerprintPay", "FP320-AUTH-START_FAILED stage=" + authorizationStage
                    + " error=" + failure.getClass().getSimpleName());
            invalidate(PaymentSessionEngine.Reason.AUTH_FAILED);
        }
    }

    private void authorized(Episode episode, PaymentSessionEngine.Authentication authentication, Cipher cipher) {
        char[] password = null;
        try {
            if (closed || enrollment || active != episode || cipher != episode.cipher) return;
            authorizationAt = SystemClock.elapsedRealtime();
            authorizationStage = "snapshot";
            PaymentSnapshot current = captureFresh(authentication.window, false);
            if (!episode.engine.authenticated(authentication, current, SystemClock.elapsedRealtime())) { release(); return; }
            authorizationStage = "credential";
            JSONObject latest = credentials.forPayment(context, authentication.window.packageName, authentication.window.uid);
            if (latest.getLong("version") != authentication.credentialVersion) throw new SecurityException("Credential changed");
            JSONObject record = latest.getJSONObject("credential");
            authorizationStage = "decrypt";
            password = (cipher == null ? credentials.softwareCipher().decrypt(record, owner.keyNamespace(), owner.userId, authentication.window.packageName)
                    : TeePasswordCipher.decrypt(cipher, record)).toCharArray();
            authorizationStage = "beginInput";
            PaymentSnapshot.Key confirm = current.confirmation;
            bridge.beginInput(password.length, authentication.credentialVersion, current.cadence == PaymentSnapshot.KeyCadence.EDITABLE,
                    confirm == null ? null : new Rect(confirm.left, confirm.top, confirm.right, confirm.bottom));
            input = new InputController(episode.engine, new InputController.Port() {
                public PaymentSnapshot snapshot() throws Exception {
                    long started = SystemClock.elapsedRealtime();
                    try { return capture(authentication.window); }
                    finally { captureMillis += SystemClock.elapsedRealtime() - started; }
                }
                public long now() { return SystemClock.elapsedRealtime(); }
                public boolean leaseValid() { return bridge.leaseValid(); }
                public boolean dispatch(PaymentSessionEngine.InputPermit permit) throws Exception {
                    long started = SystemClock.elapsedRealtime();
                    try {
                        boolean sent = permit.key.editable() ? bridge.character(permit.key.keyCode, permit.key.metaState)
                                : bridge.tap((permit.key.left + permit.key.right) / 2f, (permit.key.top + permit.key.bottom) / 2f);
                        if (sent) {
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
        finally { if (password != null) Arrays.fill(password, '\0'); episode.cipher = null; episode.record = null; }
    }
    private void inputStep() { if (input != null && input.step()) handler.postDelayed(step, input.delayMillis()); }
    @Override public void invalidated(PaymentSessionEngine.Reason reason) { sampling = false; invalidate(reason); }
    void invalidate(PaymentSessionEngine.Reason reason) {
        WorkerBridge.Target target = bridge.target();
        if (reason != PaymentSessionEngine.Reason.WINDOW_CHANGED || active == null || target == null
                || active.engine.state() != PaymentSessionEngine.State.CREDENTIAL_REQUIRED
                || !active.target.identity.sameWindow(target.identity)) cancelNotice();
        if (active != null) active.engine.invalidate(reason);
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
