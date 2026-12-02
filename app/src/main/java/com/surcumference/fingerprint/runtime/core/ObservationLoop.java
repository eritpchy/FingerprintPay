package com.surcumference.fingerprint.runtime.core;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public final class ObservationLoop implements AutoCloseable {
    // Callbacks run on one worker queue; invalidation can also originate from a Binder death.
    public interface Scheduler {
        long now();
        boolean post(Runnable work, long delayMillis);
        void remove(Runnable work);
    }
    public interface Port {
        PaymentSnapshot capture(WindowIdentity window) throws Exception;
        // Publish only state here; authentication and input work must be queued separately.
        boolean observed(WindowIdentity window, PaymentSnapshot snapshot);
        void invalidated(PaymentSessionEngine.Reason reason);
    }

    private static final int MAX_STABILITY_SAMPLES = 20;
    private static final int MAX_INITIAL_SAMPLES = 32;
    private static final int MAX_CAPTURE_FAILURES = 32;
    private static final long INITIAL_WAIT_MS = 10000;
    private static final long CAPTURE_RECOVERY_WINDOW_MS = 60000;
    // Closing the pipe does not cancel the host's asynchronous view export.
    private static final long CAPTURE_RECOVERY_MS = 750;
    private static final long SLOW_CAPTURE_RECOVERY_MS = 3000;
    private final Scheduler scheduler;
    private final Port port;
    private final AtomicLong revision = new AtomicLong();
    private final AtomicBoolean eventPending = new AtomicBoolean(), closed = new AtomicBoolean();
    private volatile WindowIdentity latest;
    private volatile PaymentSnapshot initial;
    private WindowIdentity current;
    private long lastCapture = -1, initialDeadline, recoveryDeadline;
    private int samples, captureFailures;
    private boolean snapshotPublished;
    private final Runnable event = this::changed;
    private final Runnable sample = this::capture;

    public ObservationLoop(Scheduler scheduler, Port port) {
        if (scheduler == null || port == null) throw new IllegalArgumentException("Observation dependencies required");
        this.scheduler = scheduler; this.port = port;
    }

    // The bridge sends null for locked, disabled, or unrelated foreground windows.
    public synchronized void windowChanged(WindowIdentity window) {
        queue(window, null);
    }

    public synchronized void paymentReturned(PaymentSnapshot snapshot) {
        if (snapshot == null) throw new IllegalArgumentException("Payment snapshot required");
        queue(snapshot.window, snapshot);
    }

    private void queue(WindowIdentity window, PaymentSnapshot snapshot) {
        if (closed.get()) return;
        latest = window;
        initial = snapshot;
        revision.incrementAndGet();
        if (eventPending.compareAndSet(false, true) && !scheduler.post(event, 0)) close();
    }

    private void changed() {
        eventPending.set(false);
        if (closed.get()) return;
        scheduler.remove(sample);
        WindowIdentity target = latest;
        PaymentSnapshot seed = initial; initial = null;
        if (current != null && !current.equals(target)) invalidate(PaymentSessionEngine.Reason.WINDOW_CHANGED);
        current = target;
        samples = 0;
        captureFailures = 0;
        snapshotPublished = false;
        initialDeadline = scheduler.now() + INITIAL_WAIT_MS;
        recoveryDeadline = scheduler.now() + CAPTURE_RECOVERY_WINDOW_MS;
        if (target != null) {
            if (seed != null && target.equals(seed.window) && scheduler.now() >= seed.capturedAt
                    && scheduler.now() - seed.capturedAt <= PaymentSessionEngine.MAX_SNAPSHOT_AGE_MS) {
                lastCapture = seed.capturedAt; samples = 1;
                snapshotPublished = true;
                try { if (port.observed(target, seed)) scheduleSample(); }
                catch (RuntimeException malformed) { invalidate(PaymentSessionEngine.Reason.INVALID_SNAPSHOT); }
            } else scheduleSample();
        }
    }

    private void scheduleSample() { scheduleSample(0); }

    private synchronized void scheduleSample(long minimumDelay) {
        if (closed.get()) return;
        long delay = lastCapture < 0 ? 0 : Math.max(0,
                PaymentSessionEngine.SAMPLE_INTERVAL_MS - (scheduler.now() - lastCapture));
        if (!scheduler.post(sample, Math.max(delay, minimumDelay))) close();
    }

    private void capture() {
        long expected;
        WindowIdentity target;
        synchronized (this) {
            if (closed.get() || current == null || !current.equals(latest)) return;
            expected = revision.get();
            target = current;
        }
        boolean captured = false;
        try {
            lastCapture = scheduler.now();
            PaymentSnapshot snapshot = port.capture(target);
            captured = true;
            synchronized (this) {
                if (closed.get() || expected != revision.get()) return;
                if (snapshot != null && !target.equals(snapshot.window))
                    throw new IllegalStateException("Snapshot belongs to another window");
                captureFailures = 0;
                if (snapshot != null && !snapshotPublished) samples = 0;
                snapshotPublished |= snapshot != null;
                if (port.observed(target, snapshot)) {
                    if (!snapshotPublished && ++samples < MAX_INITIAL_SAMPLES && scheduler.now() < initialDeadline)
                        scheduleSample(samples < 6 ? 0 : 250);
                    else if (snapshotPublished && ++samples < MAX_STABILITY_SAMPLES) scheduleSample();
                    else invalidate(PaymentSessionEngine.Reason.TIMEOUT);
                }
            }
        } catch (Exception error) {
            synchronized (this) {
                if (!closed.get() && expected == revision.get()) {
                    if (!captured && !snapshotPublished && ++captureFailures < MAX_CAPTURE_FAILURES
                            && scheduler.now() < recoveryDeadline)
                        scheduleSample(scheduler.now() < initialDeadline ? CAPTURE_RECOVERY_MS : SLOW_CAPTURE_RECOVERY_MS);
                    else invalidate(PaymentSessionEngine.Reason.INVALID_SNAPSHOT);
                }
            }
        }
    }

    @Override public synchronized void close() {
        if (!closed.compareAndSet(false, true)) return;
        revision.incrementAndGet();
        latest = null;
        initial = null;
        scheduler.remove(event);
        scheduler.remove(sample);
        invalidate(PaymentSessionEngine.Reason.SERVICE_DIED);
    }

    private void invalidate(PaymentSessionEngine.Reason reason) {
        try { port.invalidated(reason); }
        catch (RuntimeException failure) { close(); }
    }
}
