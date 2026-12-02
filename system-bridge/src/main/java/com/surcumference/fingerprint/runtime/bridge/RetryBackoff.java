package com.surcumference.fingerprint.runtime.bridge;

public final class RetryBackoff {
    private int failures;
    private long next;
    public long remaining(long now) { return Math.max(0, next - now); }
    public long failed(long now) {
        long delay = Math.min(60000L, 1000L << Math.min(failures, 6));
        failures = Math.min(7, failures + 1);
        next = now + delay;
        return delay;
    }
    public void reset() { failures = 0; next = 0; }
}
