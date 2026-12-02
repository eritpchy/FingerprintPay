package com.surcumference.fingerprint.runtime.worker;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import java.io.FileDescriptor;
import java.io.PrintWriter;
import org.json.JSONObject;

public final class RuntimeService extends Service {
    @Override public IBinder onBind(Intent intent) {
        try { return RuntimeWorker.apk(this).bridge; }
        catch (Exception failure) {
            android.util.Log.w("FingerprintPay", "Runtime service creation unavailable: " + failure.getClass().getSimpleName());
            return null;
        }
    }
    @Override protected void dump(FileDescriptor fd, PrintWriter writer, String[] args) {
        try {
            writer.println(RuntimeWorker.apk(this).request(new JSONObject().put("op", "runtimeStatus")
                    .put("user", android.os.Process.myUid() / 100000).put("package", "com.tencent.mm"), false));
        } catch (Exception failure) { writer.println("Runtime status unavailable"); }
    }
}
