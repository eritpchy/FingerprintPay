package com.surcumference.fingerprint.runtime.worker;

import android.os.Handler;
import android.os.SystemClock;
import com.surcumference.fingerprint.runtime.bridge.RetryBackoff;

final class WorkerRegistration implements Runnable {
    private final Handler handler;
    interface Connection { boolean connected(); }
    private final Connection connected;
    private final Runnable check, publish;
    private final RetryBackoff retry = new RetryBackoff();

    WorkerRegistration(Handler handler, Connection connected, Runnable check, Runnable publish) {
        this.handler = handler; this.connected = connected; this.check = check; this.publish = publish;
    }
    void changed() { handler.removeCallbacks(this); handler.post(this); }
    @Override public void run() {
        handler.removeCallbacks(this);
        check.run();
        if (connected.connected()) {
            retry.reset(); handler.postDelayed(this, 30000); return;
        }
        try { publish.run(); }
        catch (RuntimeException unavailable) {
            android.util.Log.w("FingerprintPay", "Worker registration unavailable: " + unavailable.getClass().getSimpleName());
        }
        handler.postDelayed(this, retry.failed(SystemClock.elapsedRealtime()));
    }
}
