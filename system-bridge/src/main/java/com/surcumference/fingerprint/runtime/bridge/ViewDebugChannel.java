package com.surcumference.fingerprint.runtime.bridge;

import android.os.CancellationSignal;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Log;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.Semaphore;

public final class ViewDebugChannel {
    public enum Format { ENCODED, TEXT }
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final int FAST_TIMEOUT_MS = 750;
    private static final int TEXT_TOTAL_TIMEOUT_MS = 5000;
    private static final int LEGACY_TEXT_IDLE_TIMEOUT_MS = 2500;
    private static final int LEGACY_TEXT_TOTAL_TIMEOUT_MS = 20000;
    private final Semaphore active = new Semaphore(1);
    private final byte[] buffer = new byte[16384];

    private static final class Transfer {
        final long started = SystemClock.elapsedRealtime();
        final boolean text;
        final long hardDeadline;
        final int idleTimeout;
        final CancellationSignal signal;
        long idleDeadline, lastProgress = started, commandMs = -1;
        long firstRead = -1, lastRead = -1, maxReadGapMs;
        int readBytes, sentBytes;
        String phase = "COMMAND", failureCode;

        Transfer(Format format, CancellationSignal signal) {
            text = format == Format.TEXT;
            this.signal = signal;
            boolean legacy = text && android.os.Build.VERSION.SDK_INT < 30;
            idleTimeout = legacy ? LEGACY_TEXT_IDLE_TIMEOUT_MS : FAST_TIMEOUT_MS;
            idleDeadline = started + idleTimeout;
            hardDeadline = started + (legacy ? LEGACY_TEXT_TOTAL_TIMEOUT_MS : text ? TEXT_TOTAL_TIMEOUT_MS : FAST_TIMEOUT_MS);
        }

        void received(int count) {
            long now = SystemClock.elapsedRealtime();
            if (firstRead < 0) firstRead = now;
            else maxReadGapMs = Math.max(maxReadGapMs, now - lastRead);
            lastRead = now;
            readBytes += count;
            progress(now);
        }

        void progress(long now) {
            lastProgress = now;
            if (text) idleDeadline = now + idleTimeout;
        }

        void expired(long now) {
            if (!text || now >= hardDeadline) failureCode = "TOTAL";
            else if ("SINK".equals(phase)) failureCode = "SINK_IDLE";
            else failureCode = firstRead < 0 ? "FIRST_BYTE" : "SOURCE_IDLE";
        }

        void log(Format format, Exception error) {
            long now = SystemClock.elapsedRealtime(), elapsed = now - started;
            if (signal != null && signal.isCanceled()) {
                Log.d("FingerprintPay", "FP320-DUMP-CANCELED format=" + format + " phase=" + phase
                        + " elapsedMs=" + elapsed + " readBytes=" + readBytes + " sentBytes=" + sentBytes);
                return;
            }
            if (error == null && (!text || elapsed < idleTimeout)) return;
            String code = error == null ? "SLOW" : failureCode == null ? phase : failureCode;
            String details = "FP320-CAP-" + code + " phase=" + phase + " format=" + format
                    + " sdk=" + android.os.Build.VERSION.SDK_INT + " elapsedMs=" + elapsed
                    + " commandMs=" + commandMs + " idleMs=" + (now - lastProgress)
                    + " firstByteMs=" + (firstRead < 0 ? -1 : firstRead - started)
                    + " maxReadGapMs=" + maxReadGapMs + " sinceReadMs=" + (lastRead < 0 ? -1 : now - lastRead)
                    + " readBytes=" + readBytes + " sentBytes=" + sentBytes;
            if (error == null) Log.i("FingerprintPay", details);
            else Log.w("FingerprintPay", details + " error=" + error.getClass().getSimpleName()
                    + (error instanceof ErrnoException ? " errno=" + ((ErrnoException) error).errno : ""));
        }
    }

    public static Format supportedFormat() {
        try {
            Class.forName("android.view.ViewDebug").getDeclaredField("REMOTE_COMMAND_DUMP_ENCODED");
            return Format.ENCODED;
        } catch (ReflectiveOperationException unavailable) { return Format.TEXT; }
    }

    public int transfer(IInterface client, Format format, ParcelFileDescriptor destination,
                        CancellationSignal signal) throws IOException {
        if (Looper.getMainLooper() != null && Looper.myLooper() == Looper.getMainLooper())
            throw new IOException("Window capture requires a worker thread");
        if (client == null || format == null || destination == null || !client.asBinder().isBinderAlive())
            throw new IOException("Window unavailable");
        if (signal != null) signal.throwIfCanceled();
        if (!active.tryAcquire()) throw new IOException("Window capture busy");
        ParcelFileDescriptor[] pipe = null;
        int originalFlags = -1;
        Transfer transfer = null;
        Exception failure = null;
        try {
            if ((Os.fstat(destination.getFileDescriptor()).st_mode & OsConstants.S_IFMT) != OsConstants.S_IFIFO)
                throw new IOException("Capture requires a dedicated pipe");
            originalFlags = Os.fcntlInt(destination.getFileDescriptor(), OsConstants.F_GETFL, 0);
            Os.fcntlInt(destination.getFileDescriptor(), OsConstants.F_SETFL, originalFlags | OsConstants.O_NONBLOCK);
            pipe = ParcelFileDescriptor.createPipe();
            transfer = new Transfer(format, signal);
            if (signal != null) signal.throwIfCanceled();
            Log.d("FingerprintPay", "FP320-DUMP-DISPATCH format=" + format + " elapsedRealtimeMs=" + transfer.started);
            Reflection.call(client, "executeCommand", new Class<?>[]{String.class, String.class, ParcelFileDescriptor.class},
                    format == Format.ENCODED ? "DUMP_ENCODED" : "DUMP", "", pipe[1]);
            transfer.commandMs = SystemClock.elapsedRealtime() - transfer.started;
            pipe[1].close();
            return relay(pipe[0], destination, client.asBinder(), transfer);
        } catch (IOException | ReflectiveOperationException | ErrnoException error) {
            failure = error;
            if (error instanceof IOException) throw (IOException) error;
            throw new IOException("Window channel unavailable", error);
        } finally {
            if (pipe != null) for (ParcelFileDescriptor fd : pipe) try { fd.close(); } catch (IOException ignored) { }
            if (originalFlags >= 0) try {
                Os.fcntlInt(destination.getFileDescriptor(), OsConstants.F_SETFL, originalFlags);
            } catch (ErrnoException ignored) { }
            Arrays.fill(buffer, (byte) 0);
            active.release();
            if (transfer != null) transfer.log(format, failure);
            else if (failure != null) Log.w("FingerprintPay", "FP320-CAP-SETUP format=" + format
                    + " error=" + failure.getClass().getSimpleName());
        }
    }

    private int relay(ParcelFileDescriptor input, ParcelFileDescriptor output, IBinder window, Transfer transfer)
            throws IOException, ErrnoException {
        StructPollfd reader = new StructPollfd(), writer = new StructPollfd();
        reader.fd = input.getFileDescriptor(); reader.events = (short) OsConstants.POLLIN;
        writer.fd = output.getFileDescriptor(); writer.events = (short) OsConstants.POLLOUT;
        while (window.isBinderAlive()) {
            transfer.phase = "SOURCE";
            ready(reader, transfer);
            int count;
            try { count = Os.read(reader.fd, buffer, 0, buffer.length); }
            catch (ErrnoException error) {
                if (error.errno == OsConstants.EAGAIN || error.errno == OsConstants.EINTR) continue;
                throw error;
            }
            if (count == 0) {
                if (transfer.sentBytes == 0) {
                    transfer.failureCode = "EMPTY";
                    throw new IOException("Empty window snapshot");
                }
                return transfer.sentBytes;
            }
            transfer.received(count);
            if (transfer.readBytes > MAX_BYTES) {
                transfer.failureCode = "LIMIT";
                throw new IOException("Window snapshot exceeds limit");
            }
            transfer.phase = "SINK";
            for (int offset = 0; offset < count;) {
                ready(writer, transfer);
                try {
                    int written = Os.write(writer.fd, buffer, offset, count - offset);
                    if (written <= 0) throw new IOException("Window relay closed");
                    offset += written;
                    transfer.sentBytes += written;
                    transfer.progress(SystemClock.elapsedRealtime());
                } catch (ErrnoException error) {
                    if (error.errno != OsConstants.EAGAIN && error.errno != OsConstants.EINTR) throw error;
                }
            }
        }
        transfer.failureCode = "WINDOW_DIED";
        throw new IOException("Window unavailable");
    }

    private static void ready(StructPollfd descriptor, Transfer transfer) throws IOException, ErrnoException {
        while (true) {
            if (transfer.signal != null) transfer.signal.throwIfCanceled();
            long deadline = Math.min(transfer.idleDeadline, transfer.hardDeadline);
            long now = SystemClock.elapsedRealtime(), remaining = deadline - now;
            if (remaining <= 0) {
                transfer.expired(now);
                throw new IOException("Window capture expired");
            }
            try {
                if (Os.poll(new StructPollfd[]{descriptor}, (int) Math.min(100, remaining)) == 0) continue;
            } catch (ErrnoException interrupted) {
                if (interrupted.errno == OsConstants.EINTR) continue;
                throw interrupted;
            }
            if (SystemClock.elapsedRealtime() >= deadline) continue;
            if ((descriptor.revents & (OsConstants.POLLERR | OsConstants.POLLNVAL)) != 0)
                throw new IOException("Window pipe closed");
            return;
        }
    }
}
