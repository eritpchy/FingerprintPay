package com.surcumference.fingerprint.runtime.core;

import java.util.Random;
import java.util.HashMap;
import java.util.Map;

public final class InputController implements AutoCloseable {
    public interface Port {
        PaymentSnapshot snapshot() throws Exception;
        long now();
        boolean leaseValid();
        default void begin(PaymentSessionEngine.InputPlan plan, PaymentSnapshot snapshot) throws Exception { }
        // The system bridge must revalidate the live lease and window before dispatching.
        boolean dispatch(PaymentSessionEngine.InputPermit permit) throws Exception;
        default PaymentSnapshot confirmationSnapshot() throws Exception { return null; }
        default boolean confirm(PaymentSessionEngine.InputPermit permit) throws Exception { return false; }
        void release();
    }

    private final PaymentSessionEngine engine;
    private final Port port;
    private final Random random;
    private final Map<String, Long> keyReadyAt = new HashMap<>();
    private PaymentSessionEngine.InputPlan plan;
    private int index;
    private long due;
    private boolean released;

    public InputController(PaymentSessionEngine engine, Port port) {
        this(engine, port, new Random());
    }

    InputController(PaymentSessionEngine engine, Port port, Random random) {
        if (engine == null || port == null || random == null) throw new IllegalArgumentException("Input session required");
        this.engine = engine; this.port = port; this.random = random;
    }

    public synchronized boolean start(char[] value) {
        return start(value, null);
    }

    public synchronized boolean start(char[] value, PaymentSnapshot initial) {
        if (plan != null || released) return false;
        try {
            if (!port.leaseValid()) { fail(PaymentSessionEngine.Reason.FILTER_CHANGED); return false; }
            PaymentSnapshot current = fresh(initial) ? initial : port.snapshot();
            if (!port.leaseValid()) { fail(PaymentSessionEngine.Reason.FILTER_CHANGED); return false; }
            plan = engine.prepareInput(value, current, port.now());
            if (plan == null) { close(); return false; }
            port.begin(plan, current);
            due = port.now();
            return true;
        } catch (Exception error) { fail(PaymentSessionEngine.Reason.INPUT_FAILED); return false; }
    }

    public synchronized boolean step() {
        if (released || plan == null) return false;
        engine.tick(port.now());
        if (engine.state() == PaymentSessionEngine.State.CONFIRMING) {
            try {
                if (!port.leaseValid()) { fail(PaymentSessionEngine.Reason.FILTER_CHANGED); return false; }
                PaymentSessionEngine.InputPermit permit = engine.confirmation(plan, port.confirmationSnapshot(), port.now());
                if (permit == null || !port.leaseValid() || !engine.consumeConfirmation(permit, plan, port.now())) {
                    fail(PaymentSessionEngine.Reason.INVALID_SNAPSHOT); return false;
                }
                engine.confirmationResult(port.confirm(permit));
            } catch (Exception failure) { engine.invalidate(PaymentSessionEngine.Reason.INPUT_FAILED); }
            close(); return false;
        }
        if (engine.state() != PaymentSessionEngine.State.INPUTTING) { close(); return false; }
        if (port.now() < due) return true;
        try {
            if (!port.leaseValid()) { fail(PaymentSessionEngine.Reason.FILTER_CHANGED); return false; }
            PaymentSnapshot.Key key = plan.key(index);
            PaymentSessionEngine.InputPermit permit = engine.nextKey(plan, port.now());
            if (permit == null) { fail(PaymentSessionEngine.Reason.INVALID_SNAPSHOT); return false; }
            if (!port.leaseValid() || !engine.consume(permit, plan, port.now())) {
                fail(PaymentSessionEngine.Reason.INVALID_SNAPSHOT); return false;
            }
            long dispatchedAt = port.now();
            boolean delivered = port.dispatch(permit);
            if (!engine.inputResult(delivered, port.now())) { close(); return false; }
            // View can defer clearing pressed state after UP; reusing that key too soon can lose its next click.
            if (!key.editable()) keyReadyAt.put(key.view, port.now() + 65 + random.nextInt(6));
            index++;
            if (index == plan.actions()) {
                if (engine.state() == PaymentSessionEngine.State.CONFIRMING) { due = port.now(); return true; }
                close(); return false;
            }
            int intervalMillis = plan.cadence.minimumMillis + random.nextInt(plan.cadence.maximumMillis - plan.cadence.minimumMillis + 1);
            PaymentSnapshot.Key next = plan.key(index);
            Long nextReady = next == null || next.editable() ? null : keyReadyAt.get(next.view);
            due = Math.max((key.editable() ? port.now() : dispatchedAt) + intervalMillis, nextReady == null ? 0 : nextReady);
            return true;
        } catch (Exception error) { fail(PaymentSessionEngine.Reason.INPUT_FAILED); return false; }
    }

    public synchronized long delayMillis() { return Math.max(0, due - port.now()); }

    private boolean fresh(PaymentSnapshot snapshot) {
        return snapshot != null && port.now() >= snapshot.capturedAt
                && port.now() - snapshot.capturedAt <= PaymentSessionEngine.MAX_SNAPSHOT_AGE_MS;
    }

    private void fail(PaymentSessionEngine.Reason reason) { engine.invalidate(reason); close(); }

    @Override public synchronized void close() {
        if (released) return;
        released = true;
        plan = null;
        keyReadyAt.clear();
        if (engine.state() == PaymentSessionEngine.State.INPUTTING || engine.state() == PaymentSessionEngine.State.AUTHORIZED
                || engine.state() == PaymentSessionEngine.State.CONFIRMING)
            engine.invalidate(PaymentSessionEngine.Reason.SERVICE_DIED);
        port.release();
    }
}
