package com.surcumference.fingerprint.runtime.storage;

import android.content.Context;
import android.os.Process;
import com.surcumference.fingerprint.BuildConfig;
import com.surcumference.fingerprint.runtime.core.WindowIdentity;

public final class WorkerIdentity {
    public final WindowIdentity.Backend backend;
    public final int userId, uid;

    private WorkerIdentity(WindowIdentity.Backend backend, int userId, int uid) {
        this.backend = backend; this.userId = userId; this.uid = uid;
    }

    public static WorkerIdentity verify(Context context, WindowIdentity.Backend backend, int userId) {
        int uid = Process.myUid();
        if (backend == null || context == null || userId < 0 || uid / 100000 != userId)
            throw new SecurityException("Worker user context mismatch");
        if (backend == WindowIdentity.Backend.Xposed) {
            if (uid % 100000 < 10000 || context.getApplicationInfo().uid != uid
                    || !BuildConfig.APPLICATION_ID.equals(context.getPackageName()))
                throw new SecurityException("APK worker identity required");
        } else if (uid % 100000 != Process.SYSTEM_UID || !"android".equals(context.getPackageName())) {
            throw new SecurityException("Per-user system worker identity required");
        } else {
            try {
                int contextUser = (Integer) Context.class.getMethod("getUserId").invoke(context);
                int packageUid = context.getPackageManager().getApplicationInfo("android", 0).uid;
                if (contextUser != userId || packageUid != uid) throw new SecurityException("System worker context mismatch");
            } catch (Exception error) { throw new SecurityException("System worker context unavailable", error); }
        }
        return new WorkerIdentity(backend, userId, uid);
    }

    public String keyNamespace() { return "Runtime" + backend.name(); }
}
