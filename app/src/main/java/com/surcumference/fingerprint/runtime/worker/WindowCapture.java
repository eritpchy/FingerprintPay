package com.surcumference.fingerprint.runtime.worker;

import android.os.ParcelFileDescriptor;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Arrays;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ArrayBlockingQueue;

final class WindowCapture implements AutoCloseable {
    private final WorkerBridge bridge;
    private final ThreadPoolExecutor reader = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), work -> {
                Thread thread = new Thread(work, "FingerprintPay-capture"); thread.setDaemon(true); return thread;
            });
    WindowCapture(WorkerBridge bridge) { this.bridge = bridge; }
    byte[] read(WorkerBridge.Target target, int format) throws Exception {
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        Future<byte[]> pending = null;
        try {
            pending = reader.submit(() -> {
                byte[] block = new byte[16384];
                class Buffer extends ByteArrayOutputStream {
                    void wipe() { Arrays.fill(buf, (byte) 0); reset(); }
                }
                Buffer bytes = new Buffer();
                try (InputStream input = new ParcelFileDescriptor.AutoCloseInputStream(pipe[0])) {
                    int count;
                    while ((count = input.read(block)) != -1) {
                        if (Thread.currentThread().isInterrupted() || bytes.size() + count > 4194304)
                            throw new java.io.IOException("Capture exceeds limit");
                        bytes.write(block, 0, count);
                    }
                    return bytes.toByteArray();
                } finally { Arrays.fill(block, (byte) 0); bytes.wipe(); }
            });
            bridge.capture(target, format, pipe[1]);
            pipe[1].close();
            return pending.get(1, TimeUnit.SECONDS);
        } finally {
            for (ParcelFileDescriptor fd : pipe) try { fd.close(); } catch (java.io.IOException ignored) { }
            if (pending != null && !pending.isDone()) pending.cancel(true);
        }
    }
    @Override public void close() { reader.shutdownNow(); }
}
