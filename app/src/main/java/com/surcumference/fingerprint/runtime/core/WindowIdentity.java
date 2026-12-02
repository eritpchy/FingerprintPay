package com.surcumference.fingerprint.runtime.core;

import java.util.Objects;

public final class WindowIdentity {
    public enum Backend { Zygisk, Xposed }

    public final Backend backend;
    public final String packageName;
    public final int userId, uid, displayId, taskId;
    public final long windowId, generation;

    public WindowIdentity(Backend backend, String packageName, int userId, int uid,
                          int displayId, int taskId, long windowId, long generation) {
        if (backend == null || packageName == null || packageName.isEmpty() || userId < 0
                || uid < 0 || uid / 100000 != userId || displayId < 0 || taskId < 0
                || windowId <= 0 || generation <= 0) throw new IllegalArgumentException("Invalid window identity");
        this.backend = backend;
        this.packageName = packageName;
        this.userId = userId;
        this.uid = uid;
        this.displayId = displayId;
        this.taskId = taskId;
        this.windowId = windowId;
        this.generation = generation;
    }

    public boolean sameWindow(WindowIdentity other) {
        return other != null && backend == other.backend && packageName.equals(other.packageName)
                && userId == other.userId && uid == other.uid && displayId == other.displayId
                && taskId == other.taskId && windowId == other.windowId;
    }

    @Override public boolean equals(Object other) {
        return other instanceof WindowIdentity && sameWindow((WindowIdentity) other)
                && generation == ((WindowIdentity) other).generation;
    }

    @Override public int hashCode() {
        return Objects.hash(backend, packageName, userId, uid, displayId, taskId, windowId, generation);
    }
}
