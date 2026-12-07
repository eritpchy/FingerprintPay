package com.surcumference.fingerprint.runtime.core;

import java.util.Arrays;

public final class PaymentSessionEngine {
    // Session timestamps use elapsed realtime so device sleep cannot extend an authorization.
    public enum State { OBSERVING, AUTHENTICATING, AUTHORIZED, INPUTTING, CONFIRMING,
        COMPLETE, CANCELLED, INVALIDATED, FAILED, CREDENTIAL_REQUIRED }
    public enum Reason { NONE, USER_CANCEL, USER_INPUT, WINDOW_CHANGED, LOCKED, USER_CHANGED,
        PAYMENT_METHOD_CHANGED, CREDENTIAL_CHANGED, SERVICE_DIED, CONFLICT, FILTER_CHANGED,
        TIMEOUT, AUTH_FAILED, INVALID_SNAPSHOT, INPUT_FAILED, UNSUPPORTED_PRESENTATION, MISSING_CREDENTIAL }

    public static final long SAMPLE_INTERVAL_MS = 100;
    public static final long MAX_SNAPSHOT_AGE_MS = 500;
    public static final long AUTH_TIMEOUT_MS = 60000;
    public static final long INPUT_TIMEOUT_MS = 15000;

    public static final class Authentication {
        public final WindowIdentity window;
        public final String container;
        public final long credentialVersion, deadline;
        private Authentication(PaymentSnapshot snapshot, long deadline) {
            window = snapshot.window; container = snapshot.container;
            credentialVersion = snapshot.credentialVersion; this.deadline = deadline;
        }
    }

    public static final class InputPermit {
        public final WindowIdentity window;
        public final PaymentSnapshot.Key key;
        public final boolean backspace;
        private InputPermit(WindowIdentity window, PaymentSnapshot.Key key, boolean backspace) {
            this.window = window; this.key = key; this.backspace = backspace;
        }
    }

    public static final class InputPlan {
        public final WindowIdentity window;
        public final PaymentSnapshot.KeyCadence cadence;
        public final int size;
        public final PaymentSnapshot.Key confirmation;
        private final int backspaces;
        private final PaymentSnapshot.Key[] keys;
        private final long capturedAt;
        private InputPlan(PaymentSnapshot snapshot, char[] value) {
            window = snapshot.window; cadence = snapshot.cadence; size = value.length; capturedAt = snapshot.capturedAt;
            confirmation = snapshot.confirmation;
            backspaces = snapshot.backspacePresses(size);
            keys = new PaymentSnapshot.Key[backspaces + size];
            Arrays.fill(keys, 0, backspaces, snapshot.backspace);
            for (int i = 0; i < size; i++) keys[backspaces + i] = snapshot.keys.get(value[i]);
        }
        public PaymentSnapshot.Key key(int index) { return keys[index]; }
        public int actions() { return keys.length; }
        public int backspaces() { return backspaces; }
        private void clear() { Arrays.fill(keys, null); }
    }

    private InputPlan inputPlan;
    private State state = State.OBSERVING;
    private Reason reason = Reason.NONE;
    private PaymentSnapshot stable;
    private Authentication authentication;
    private InputPermit pending;
    private long deadline, lastNow = -1, lastObservation = -1;
    private int remaining;
    private boolean episodeOpen, awaitingDelivery, lengthKnown;
    private char[] password;
    private long lastKeyAt = -1, lastDeliveryAt = -1;

    public synchronized State state() { return state; }
    public synchronized Reason reason() { return reason; }

    public synchronized Authentication observe(PaymentSnapshot snapshot, long now) {
        if (!clock(now) || terminal()) return null;
        if (!fresh(snapshot, now)) { invalidate(Reason.INVALID_SNAPSHOT); return null; }
        if (stable != null && (!stable.samePage(snapshot))) {
            invalidate(Reason.WINDOW_CHANGED); return null;
        }
        if (state == State.AUTHENTICATING || state == State.AUTHORIZED || state == State.INPUTTING || state == State.CONFIRMING) {
            if (now >= deadline) invalidate(Reason.TIMEOUT);
            return null;
        }
        if (snapshot.credentialVersion > 0 && snapshot.keys.isEmpty()) {
            if (stable == null) stable = snapshot;
            invalidate(Reason.INVALID_SNAPSHOT); return null;
        }
        episodeOpen = true;
        stable = snapshot;
        if (snapshot.credentialVersion == 0) {
            state = State.CREDENTIAL_REQUIRED; reason = Reason.MISSING_CREDENTIAL; return null;
        }
        deadline = now + AUTH_TIMEOUT_MS;
        authentication = new Authentication(snapshot, deadline);
        state = State.AUTHENTICATING;
        return authentication;
    }

    public synchronized boolean authenticated(Authentication request, PaymentSnapshot current, long now) {
        return authenticated(request, null, current, now);
    }

    public synchronized boolean authenticated(Authentication request, PaymentSnapshot previous,
                                              PaymentSnapshot current, long now) {
        if (!clock(now) || request == null || request != authentication || state != State.AUTHENTICATING)
            return false;
        if (now >= deadline || !(stable.stableWith(current) || confirmedLayout(previous, current, now))
                || !fresh(current, now)) {
            invalidate(Reason.INVALID_SNAPSHOT); return false;
        }
        authentication = null;
        stable = current;
        deadline = now + INPUT_TIMEOUT_MS;
        state = State.AUTHORIZED;
        return true;
    }

    private boolean confirmedLayout(PaymentSnapshot previous, PaymentSnapshot current, long now) {
        return previous != null && current != null && previous.capturedAt < current.capturedAt
                && stable.canRefreshAfterAuthentication(previous) && previous.stillCoversControlCenters(current)
                && fresh(previous, now);
    }

    public synchronized boolean beginInput(char[] password, PaymentSnapshot current, long now) {
        if (!clock(now) || state != State.AUTHORIZED) return false;
        if (now >= deadline || !fresh(current, now) || !stable.samePage(current)
                || password == null
                || password.length == 0 || password.length > 256) {
            invalidate(Reason.INVALID_SNAPSHOT); return false;
        }
        for (char c : password) if (!current.keys.containsKey(c)) {
            invalidate(Reason.INVALID_SNAPSHOT); return false;
        }
        stable = current;
        remaining = password.length; lengthKnown = current.inputLength == 0;
        this.password = password.clone();
        state = State.INPUTTING;
        return true;
    }

    public synchronized InputPlan prepareInput(char[] value, PaymentSnapshot current, long now) {
        if (!beginInput(value, current, now)) return null;
        inputPlan = new InputPlan(current, value);
        remaining = inputPlan.actions();
        Arrays.fill(password, '\0'); password = null;
        return inputPlan;
    }

    public synchronized InputPermit nextKey(InputPlan plan, long now) {
        if (!clock(now) || state != State.INPUTTING || plan == null || plan != inputPlan
                || pending != null || awaitingDelivery || remaining <= 0) return null;
        if (inputExpired(plan, now)) {
            invalidate(Reason.TIMEOUT); return null;
        }
        if (lastKeyAt >= 0 && now - lastKeyAt < plan.cadence.minimumMillis) return null;
        int index = plan.actions() - remaining;
        return pending = new InputPermit(plan.window, plan.key(index), index < plan.backspaces);
    }

    public synchronized boolean consume(InputPermit permit, InputPlan plan, long now) {
        if (!clock(now) || state != State.INPUTTING || plan == null || plan != inputPlan
                || permit == null || permit != pending) return false;
        if (inputExpired(plan, now)) {
            invalidate(Reason.TIMEOUT); return false;
        }
        pending = null; remaining--; awaitingDelivery = true; lastKeyAt = now;
        return true;
    }

    public synchronized InputPermit nextKey(char character, PaymentSnapshot current, long now) {
        if (!clock(now) || inputPlan != null || state != State.INPUTTING || pending != null || awaitingDelivery || remaining <= 0) return null;
        if (lastKeyAt >= 0 && now - lastKeyAt < stable.cadence.minimumMillis) return null;
        if (now >= deadline || !fresh(current, now) || !stable.samePage(current)
                || !current.keys.containsKey(character) || password[password.length - remaining] != character
                || lengthKnown && current.inputLength != password.length - remaining) {
            invalidate(Reason.INVALID_SNAPSHOT); return null;
        }
        stable = current;
        pending = new InputPermit(current.window, current.keys.get(character), false);
        return pending;
    }

    public synchronized boolean consume(InputPermit permit, PaymentSnapshot current, long now) {
        if (!clock(now) || inputPlan != null || state != State.INPUTTING || permit == null || permit != pending) return false;
        pending = null;
        if (now >= deadline || !fresh(current, now) || !stable.stableWith(current)) {
            invalidate(Reason.INVALID_SNAPSHOT); return false;
        }
        remaining--;
        awaitingDelivery = true;
        lastKeyAt = now;
        return true;
    }

    public synchronized void inputResult(boolean delivered) {
        inputResult(delivered, lastNow);
    }

    synchronized boolean inputResult(boolean delivered, long now) {
        if (state != State.INPUTTING || !awaitingDelivery || !clock(now)) return false;
        awaitingDelivery = false;
        if (!delivered) { invalidate(Reason.INPUT_FAILED); return false; }
        if (now >= deadline) { invalidate(Reason.TIMEOUT); return false; }
        lastDeliveryAt = now;
        if (remaining == 0 && pending == null) {
            if (inputPlan != null && inputPlan.confirmation != null) state = State.CONFIRMING;
            else { state = State.COMPLETE; clearAuthorization(); }
        }
        return true;
    }

    public synchronized InputPermit confirmation(InputPlan plan, PaymentSnapshot current, long now) {
        if (!clock(now) || state != State.CONFIRMING || plan == null || plan != inputPlan
                || plan.confirmation == null || pending != null || awaitingDelivery) return null;
        if (now >= deadline || !fresh(current, now) || !stable.samePage(current)
                || current.input != PaymentSnapshot.InputState.NONEMPTY || current.inputLength != plan.size
                || !plan.confirmation.equals(current.confirmation)) {
            invalidate(Reason.INVALID_SNAPSHOT); return null;
        }
        return pending = new InputPermit(current.window, current.confirmation, false);
    }

    public synchronized boolean consumeConfirmation(InputPermit permit, InputPlan plan, long now) {
        if (!clock(now) || state != State.CONFIRMING || plan != inputPlan || permit == null || permit != pending
                || awaitingDelivery || now >= deadline) return false;
        pending = null; awaitingDelivery = true;
        return true;
    }

    public synchronized void confirmationResult(boolean delivered) {
        if (state != State.CONFIRMING || !awaitingDelivery) return;
        awaitingDelivery = false;
        if (!delivered) { invalidate(Reason.INPUT_FAILED); return; }
        state = State.COMPLETE; clearAuthorization();
    }

    public synchronized void invalidate(Reason value) {
        if (value == Reason.NONE) throw new IllegalArgumentException("Invalid reason");
        if (terminal()) return;
        reason = value;
        state = value == Reason.USER_CANCEL ? State.CANCELLED
                : value == Reason.AUTH_FAILED || value == Reason.INPUT_FAILED ? State.FAILED : State.INVALIDATED;
        episodeOpen = true;
        clearAuthorization();
    }

    public synchronized void tick(long now) {
        if (!clock(now)) return;
        if ((state == State.AUTHENTICATING || state == State.AUTHORIZED || state == State.INPUTTING || state == State.CONFIRMING)
                && now >= deadline) invalidate(Reason.TIMEOUT);
    }

    // Only a confirmed removal of the payment container closes an episode. Missing trees do not.
    public synchronized void containerRemoved(WindowIdentity window, String container) {
        if (stable == null || window == null || !stable.window.sameWindow(window)
                || !stable.container.equals(container)) return;
        clearAuthorization();
        stable = null; episodeOpen = false; state = State.OBSERVING; reason = Reason.NONE;
        lastObservation = -1;
    }

    public synchronized boolean suppressed() { return episodeOpen && terminal(); }

    private boolean fresh(PaymentSnapshot snapshot, long now) {
        if (snapshot == null || snapshot.capturedAt > now || now - snapshot.capturedAt > MAX_SNAPSHOT_AGE_MS
                || snapshot.capturedAt < lastObservation) return false;
        lastObservation = snapshot.capturedAt;
        return true;
    }

    private boolean inputExpired(InputPlan plan, long now) {
        long validatedAt = lastDeliveryAt < 0 ? plan.capturedAt : lastDeliveryAt;
        return now >= deadline || now - validatedAt > MAX_SNAPSHOT_AGE_MS;
    }

    private boolean clock(long now) {
        if (now < 0 || now < lastNow) { invalidate(Reason.INVALID_SNAPSHOT); return false; }
        lastNow = now;
        return true;
    }

    private boolean terminal() {
        return state == State.CREDENTIAL_REQUIRED || state == State.COMPLETE || state == State.CANCELLED || state == State.INVALIDATED || state == State.FAILED;
    }

    private void clearAuthorization() {
        if (inputPlan != null) inputPlan.clear();
        inputPlan = null;
        authentication = null; pending = null; remaining = 0; deadline = 0;
        awaitingDelivery = false; lengthKnown = false; lastKeyAt = -1; lastDeliveryAt = -1;
        if (password != null) Arrays.fill(password, '\0');
        password = null;
    }
}
