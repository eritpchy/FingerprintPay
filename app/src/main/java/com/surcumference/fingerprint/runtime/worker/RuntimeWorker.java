package com.surcumference.fingerprint.runtime.worker;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import com.surcumference.fingerprint.runtime.core.WindowIdentity;
import com.surcumference.fingerprint.runtime.storage.*;
import java.io.File;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

public final class RuntimeWorker implements AutoCloseable {
    private static RuntimeWorker apk;
    private final HandlerThread thread;
    private final Handler handler;
    private final EnrollmentSession enrollment;
    private final EnrollmentEnvelope envelopes;
    private final RuntimeSettings settings;
    private final RuntimeConfigEndpoint endpoint;
    private final PaymentWorker payment;
    public final WorkerBridge bridge;

    public static synchronized RuntimeWorker apk(Context context) throws Exception {
        if (apk == null) {
            Context app = context.getApplicationContext();
            File directory = new File(app.getFilesDir(), "runtime").getCanonicalFile();
            if (!directory.isDirectory() && !directory.mkdir()) throw new IllegalStateException("Private runtime directory unavailable");
            android.system.Os.chmod(directory.getPath(), 0700);
            apk = new RuntimeWorker(app, WindowIdentity.Backend.Xposed, directory);
        }
        return apk;
    }

    public RuntimeWorker(Context context, WindowIdentity.Backend backend, File directory) throws Exception {
        WorkerIdentity owner = WorkerIdentity.verify(context, backend, android.os.Process.myUid() / 100000);
        CredentialStore credentials = new CredentialStore(owner, directory);
        settings = new RuntimeSettings(owner, credentials, directory);
        settings.sensorContext(context);
        if (backend == WindowIdentity.Backend.Xposed) {
            try { settings.restoreSkippedVersion(context); }
            catch (Exception error) { android.util.Log.w("FingerprintPay", "Could not restore skipped version", error); }
        }
        envelopes = new EnrollmentEnvelope(owner);
        thread = new HandlerThread("FingerprintPay-worker", android.os.Process.THREAD_PRIORITY_BACKGROUND); thread.start();
        handler = new Handler(thread.getLooper());
        bridge = new WorkerBridge(owner, handler, this::invalidate);
        payment = new PaymentWorker(context, handler, owner, bridge, settings, credentials, directory);
        enrollment = new EnrollmentSession(bridge, new EnrollmentCredentials(context, owner, credentials, settings::enabled, true),
                new EnrollmentSession.Queue() {
                    @Override public boolean post(Runnable work, long delay) { return handler.postDelayed(work, delay); }
                    @Override public void remove(Runnable work) { handler.removeCallbacks(work); }
                }, () -> handler.post(() -> enrollmentCompleted(backend)));
        endpoint = new RuntimeConfigEndpoint(owner, settings, credentials, enrollment, envelopes, () -> bridge.status().put("payment", payment.status()));
        handler.post(() -> { try { payment.configurationChanged(); } catch (Exception failure) { payment.invalidate(com.surcumference.fingerprint.runtime.core.PaymentSessionEngine.Reason.INVALID_SNAPSHOT); } });
    }

    private void enrollmentCompleted(WindowIdentity.Backend backend) {
        try {
            payment.configurationChanged();
            if (backend == WindowIdentity.Backend.Xposed) com.surcumference.fingerprint.storage.FrameworkSettings.publish(settings);
        } catch (Exception failure) {
            payment.invalidate(com.surcumference.fingerprint.runtime.core.PaymentSessionEngine.Reason.CREDENTIAL_CHANGED);
        } finally {
            if (!enrollment.isActive()) payment.enrolling(false);
        }
    }

    public JSONObject request(JSONObject request, boolean root) throws Exception {
        return run(() -> {
            if ("password".equals(request.optString("op")) && !(request.has("password") && request.optString("password").isEmpty())
                    && !bridge.status().optBoolean("enrollment")) throw new IllegalStateException("System authentication unavailable");
            String operation = request.optString("op");
            if ("password".equals(operation)) payment.enrolling(true);
            JSONObject result;
            try { result = endpoint.request(request, root); }
            finally { if ("password".equals(operation) && !enrollment.isActive()) payment.enrolling(false); }
            if ("patch".equals(operation) || "password".equals(operation) && !enrollment.isActive()) {
                payment.configurationChanged();
                if (this == apk) com.surcumference.fingerprint.storage.FrameworkSettings.publish(settings);
            }
            if (result.has("runtimeEnrollment")) result.put("runtimeEnrollment", bridge.status().optBoolean("enrollment"));
            return result;
        });
    }
    public void syncFrameworkSettings() throws Exception {
        run(() -> {
            com.surcumference.fingerprint.storage.FrameworkSettings.publish(settings);
            return null;
        });
    }

    public JSONObject seal(String pkg, long version, char[] password) throws Exception {
        return run(() -> endpoint.seal(pkg, version, password));
    }
    public JSONObject sealShared(String pkg, long version, org.json.JSONArray targets, char[] password) throws Exception {
        return run(() -> endpoint.sealShared(pkg, version, targets, password));
    }
    public void connectUser(int user) throws Exception { run(() -> { bridge.connectUser(user); return null; }); }
    public static JSONObject failure(Throwable failure) throws org.json.JSONException {
        while (failure instanceof java.util.concurrent.ExecutionException && failure.getCause() != null) failure = failure.getCause();
        String message = failure.getMessage();
        if (!"Configuration changed; refresh and retry".equals(message)
                && !"System authentication unavailable".equals(message)
                && !"Credential changed during enrollment".equals(message)
                && !"Accept the license and set a password first".equals(message)) message = "Runtime request unavailable";
        return new JSONObject().put("ok", false).put("error", message);
    }
    private <T> T run(java.util.concurrent.Callable<T> operation) throws Exception {
        if (Looper.myLooper() == handler.getLooper()) return operation.call();
        FutureTask<T> task = new FutureTask<>(operation);
        if (!handler.post(task)) throw new IllegalStateException("Runtime stopped");
        try { return task.get(5, TimeUnit.SECONDS); }
        finally { if (!task.isDone()) { task.cancel(false); handler.removeCallbacks(task); } }
    }
    private void invalidate() {
        if (enrollment != null) enrollment.cancelActive();
        if (payment != null) payment.invalidate(com.surcumference.fingerprint.runtime.core.PaymentSessionEngine.Reason.WINDOW_CHANGED);
    }
    @Override public void close() {
        try { run(() -> { payment.close(); enrollment.close(); envelopes.close(); bridge.close(); return null; }); }
        catch (Exception ignored) { }
        thread.quitSafely();
    }
}
