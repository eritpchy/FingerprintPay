package com.surcumference.fingerprint.runtime.bridge;

import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.Semaphore;

public final class ViewDebugChannel {
    public enum Format { ENCODED, TEXT }
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final int TIMEOUT_MS = 750;
    private static final int LEGACY_TEXT_TIMEOUT_MS = 2500;
    private final Semaphore active = new Semaphore(1);
    private final byte[] buffer = new byte[16384];

    public static Format supportedFormat() {
        try {
            Class.forName("android.view.ViewDebug").getDeclaredField("REMOTE_COMMAND_DUMP_ENCODED");
            return Format.ENCODED;
        } catch (ReflectiveOperationException unavailable) { return Format.TEXT; }
    }

    public static boolean usesLegacyTextExport() {
        return android.os.Build.VERSION.SDK_INT < 30;
    }

    public int transfer(IInterface client, Format format, ParcelFileDescriptor destination) throws IOException {
        if (Looper.getMainLooper() != null && Looper.myLooper() == Looper.getMainLooper())
            throw new IOException("Window capture requires a worker thread");
        if (client == null || format == null || destination == null || !client.asBinder().isBinderAlive())
            throw new IOException("Window unavailable");
        if (!active.tryAcquire()) throw new IOException("Window capture busy");
        ParcelFileDescriptor[] pipe = null;
        int originalFlags = -1;
        try {
            if ((Os.fstat(destination.getFileDescriptor()).st_mode & OsConstants.S_IFMT) != OsConstants.S_IFIFO)
                throw new IOException("Capture requires a dedicated pipe");
            originalFlags = Os.fcntlInt(destination.getFileDescriptor(), OsConstants.F_GETFL, 0);
            Os.fcntlInt(destination.getFileDescriptor(), OsConstants.F_SETFL, originalFlags | OsConstants.O_NONBLOCK);
            pipe = ParcelFileDescriptor.createPipe();
            int timeout = format == Format.TEXT && usesLegacyTextExport() ? LEGACY_TEXT_TIMEOUT_MS : TIMEOUT_MS;
            long deadline = SystemClock.elapsedRealtime() + timeout;
            Reflection.call(client, "executeCommand", new Class<?>[]{String.class, String.class, ParcelFileDescriptor.class},
                    format == Format.ENCODED ? "DUMP_ENCODED" : "DUMP", "", pipe[1]);
            pipe[1].close();
            return relay(pipe[0], destination, client.asBinder(), deadline);
        } catch (ReflectiveOperationException | ErrnoException error) {
            throw new IOException("Window channel unavailable", error);
        } finally {
            Arrays.fill(buffer, (byte) 0);
            if (pipe != null) for (ParcelFileDescriptor fd : pipe) try { fd.close(); } catch (IOException ignored) { }
            if (originalFlags >= 0) try {
                Os.fcntlInt(destination.getFileDescriptor(), OsConstants.F_SETFL, originalFlags);
            } catch (ErrnoException ignored) { }
            active.release();
        }
    }

    private int relay(ParcelFileDescriptor input, ParcelFileDescriptor output, IBinder window, long deadline)
            throws IOException, ErrnoException {
        StructPollfd reader = new StructPollfd(), writer = new StructPollfd();
        reader.fd = input.getFileDescriptor(); reader.events = (short) OsConstants.POLLIN;
        writer.fd = output.getFileDescriptor(); writer.events = (short) OsConstants.POLLOUT;
        int total = 0;
        while (window.isBinderAlive()) {
            ready(reader, deadline);
            int count = Os.read(reader.fd, buffer, 0, buffer.length);
            if (count == 0) {
                if (total == 0) throw new IOException("Empty window snapshot");
                return total;
            }
            if (total + count > MAX_BYTES) throw new IOException("Window snapshot exceeds limit");
            for (int offset = 0; offset < count;) {
                ready(writer, deadline);
                try {
                    int written = Os.write(writer.fd, buffer, offset, count - offset);
                    if (written <= 0) throw new IOException("Window relay closed");
                    offset += written;
                } catch (ErrnoException error) {
                    if (error.errno != OsConstants.EAGAIN && error.errno != OsConstants.EINTR) throw error;
                }
            }
            total += count;
        }
        throw new IOException("Window unavailable");
    }

    private static void ready(StructPollfd descriptor, long deadline) throws IOException, ErrnoException {
        while (true) {
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) throw new IOException("Window capture expired");
            try {
                if (Os.poll(new StructPollfd[]{descriptor}, (int) Math.min(100, remaining)) == 0) continue;
            } catch (ErrnoException interrupted) {
                if (interrupted.errno == OsConstants.EINTR) continue;
                throw interrupted;
            }
            if ((descriptor.revents & (OsConstants.POLLERR | OsConstants.POLLNVAL)) != 0)
                throw new IOException("Window pipe closed");
            return;
        }
    }
}
