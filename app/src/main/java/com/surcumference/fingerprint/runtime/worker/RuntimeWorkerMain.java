package com.surcumference.fingerprint.runtime.worker;

import android.content.Context;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.IBinder;
import android.os.Looper;
import android.os.UserHandle;
import com.surcumference.fingerprint.runtime.bridge.RuntimeProtocol;
import com.surcumference.fingerprint.runtime.core.WindowIdentity;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.json.JSONObject;

public final class RuntimeWorkerMain {
    public static void main(String[] args) {
        try {
            if (args.length != 1 || android.os.Process.myUid() % 100000 != 1000) throw new SecurityException("Worker UID required");
            int user = android.os.Process.myUid() / 100000;
            File directory = new File(args[0]);
            if (!directory.getPath().equals("/data/misc/fingerprintpay/" + user)) throw new SecurityException("Worker directory mismatch");
            Class<?> properties = Class.forName("android.os.SystemProperties");
            for (int waiting = 0; !"1".equals(properties.getMethod("get", String.class).invoke(null, "sys.boot_completed")); waiting++) {
                if (waiting >= 180) throw new IllegalStateException("System startup expired");
                Thread.sleep(1000);
            }
            Looper.prepareMainLooper();
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object thread = activityThread.getMethod("systemMain").invoke(null);
            Context system = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
            if (java.security.Security.getProvider("AndroidKeyStore") == null)
                Class.forName(android.os.Build.VERSION.SDK_INT >= 31 ? "android.security.keystore2.AndroidKeyStoreProvider"
                        : "android.security.keystore.AndroidKeyStoreProvider").getMethod("install").invoke(null);
            UserHandle handle = (UserHandle) UserHandle.class.getDeclaredConstructor(int.class).newInstance(user);
            Context context = (Context) Context.class.getMethod("createPackageContextAsUser", String.class, int.class, UserHandle.class).invoke(system, "android", 0, handle);
            RuntimeWorker worker = new RuntimeWorker(context, WindowIdentity.Backend.Zygisk, directory);
            LocalServerSocket socket = new LocalServerSocket("fingerprintpay.worker.v1." + user);
            android.os.Handler registration = new android.os.Handler(Looper.getMainLooper());
            WorkerRegistration register = new WorkerRegistration(registration, worker.bridge::connected,
                    worker.bridge::checkConnection, () -> {
                try {
                    android.content.Intent intent = new android.content.Intent(RuntimeProtocol.REGISTER).setPackage("android")
                            .addFlags(android.content.Intent.FLAG_RECEIVER_REGISTERED_ONLY);
                    android.os.Bundle values = new android.os.Bundle(); values.putInt("user", user); values.putBinder("worker", worker.bridge);
                    intent.putExtras(values);
                    UserHandle systemUser = (UserHandle) UserHandle.class.getDeclaredConstructor(int.class).newInstance(0);
                    Context.class.getMethod("sendBroadcastAsUser", android.content.Intent.class, UserHandle.class).invoke(context, intent, systemUser);
                } catch (ReflectiveOperationException unavailable) { throw new IllegalStateException("Worker registration unavailable", unavailable); }
            });
            worker.bridge.onConnectionChanged(() -> registration.post(register::changed));
            register.changed();
            Thread management = new Thread(() -> serve(socket, worker), "FingerprintPay-management");
            management.setDaemon(true); management.start();
            Looper.loop();
        } catch (Throwable failure) {
            StringBuilder detail = new StringBuilder("Independent runtime unavailable");
            for (int depth = 0; failure != null && depth < 4; depth++, failure = failure.getCause()) {
                detail.append(" ").append(failure.getClass().getSimpleName());
                StackTraceElement[] stack = failure.getStackTrace();
                if (stack.length > 0) detail.append(" at ").append(stack[0]);
            }
            android.util.Log.e("FingerprintPay", detail.toString());
            System.exit(1);
        }
    }

    private static void serve(LocalServerSocket server, RuntimeWorker worker) {
        for (;;) {
            LocalSocket accepted;
            try { accepted = server.accept(); }
            catch (java.io.IOException closed) { worker.close(); System.exit(1); return; }
            try (LocalSocket socket = accepted) {
                if (socket.getPeerCredentials().getUid() != 0) continue;
                socket.setSoTimeout(5000);
                DataInputStream input = new DataInputStream(socket.getInputStream());
                int size = input.readInt();
                if (size < 1 || size > 65536) continue;
                byte[] bytes = new byte[size]; JSONObject response;
                try {
                    input.readFully(bytes);
                    JSONObject request = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
                    if ("connectUser".equals(request.optString("op"))) {
                        worker.connectUser(request.getInt("user")); response = new JSONObject().put("ok", true);
                    } else response = worker.request(request, true);
                } catch (Exception failure) { response = RuntimeWorker.failure(failure); }
                finally { Arrays.fill(bytes, (byte) 0); }
                byte[] output = response.toString().getBytes(StandardCharsets.UTF_8);
                DataOutputStream out = new DataOutputStream(socket.getOutputStream()); out.writeInt(output.length); out.write(output); out.flush();
            } catch (Exception failure) {
                // A malformed management connection must not terminate the authenticated worker.
            }
        }
    }
    private RuntimeWorkerMain() { }
}
