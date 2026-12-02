package com.surcumference.fingerprint.runtime.bridge;

import android.system.Os;
import android.system.OsConstants;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

final class BootLatch {
    static boolean claim() {
        FileDescriptor descriptor = null;
        try {
            byte[] boot = new byte[64]; int length;
            try (FileInputStream input = new FileInputStream("/proc/sys/kernel/random/boot_id")) { length = input.read(boot); }
            if (length != 37 || !new String(boot, 0, length, StandardCharsets.US_ASCII).matches("[0-9a-f-]{36}\\n")) return false;
            descriptor = Os.open("/data/system/fingerprintpay-bridge-java.boot",
                    OsConstants.O_CREAT | OsConstants.O_RDWR | OsConstants.O_CLOEXEC | OsConstants.O_NOFOLLOW, 0600);
            android.system.StructStat stat = Os.fstat(descriptor);
            if (stat.st_uid != 1000 || !OsConstants.S_ISREG(stat.st_mode) || (stat.st_mode & 0077) != 0) return false;
            byte[] previous = new byte[64]; int count = Os.read(descriptor, previous, 0, previous.length);
            if (count == length && java.util.Arrays.equals(java.util.Arrays.copyOf(boot, length), java.util.Arrays.copyOf(previous, count))) return false;
            Os.lseek(descriptor, 0, OsConstants.SEEK_SET); Os.ftruncate(descriptor, 0);
            if (Os.write(descriptor, boot, 0, length) != length) return false;
            Os.fsync(descriptor); return true;
        } catch (Exception unavailable) { return false; }
        finally { if (descriptor != null) try { Os.close(descriptor); } catch (Exception ignored) { } }
    }
    private BootLatch() { }
}
