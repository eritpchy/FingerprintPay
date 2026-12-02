package com.surcumference.fingerprint.storage;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import com.surcumference.fingerprint.runtime.storage.RuntimeSettings;
import com.surcumference.fingerprint.runtime.worker.RuntimeWorker;
import com.surcumference.fingerprint.util.Task;
import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;
import java.io.DataOutputStream;
import java.io.IOException;

public final class FrameworkSettings {
    private static volatile XposedService service;

    public static void listen(Context app) {
        XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
            @Override public void onServiceBind(XposedService connected) {
                service = connected;
                Task.onBackground(() -> {
                    try {
                        // Revoke snapshots previously published for in-app module entry points.
                        try (DataOutputStream out = new DataOutputStream(new ParcelFileDescriptor.AutoCloseOutputStream(
                                connected.openRemoteFile("settings-revision")))) {
                            out.writeLong(-1);
                        }
                        for (String pkg : ConfigContract.PACKAGES)
                            connected.deleteRemotePreferences("settings." + pkg);
                        RuntimeWorker.apk(app).syncFrameworkSettings();
                    } catch (Exception failure) { Log.w("FingerprintPay", "Framework configuration sync failed", failure); }
                });
            }
            @Override public void onServiceDied(XposedService disconnected) {
                if (service == disconnected) service = null;
            }
        });
    }
    public static void publish(RuntimeSettings settings) {
        XposedService connected = service;
        if (connected == null) return;
        try {
            if (!connected.getRemotePreferences("settings.system").edit()
                    .putString("record", settings.frameworkSnapshot().toString()).commit())
                throw new IOException("Framework snapshot commit failed");
        } catch (Exception failure) { Log.w("FingerprintPay", "Framework configuration sync failed", failure); }
    }
    static int api() { XposedService s = service; return s == null ? 0 : s.getApiVersion(); }
    static String framework() { XposedService s = service; return s == null ? "Xposed" : s.getFrameworkName(); }
    private FrameworkSettings() {}
}
