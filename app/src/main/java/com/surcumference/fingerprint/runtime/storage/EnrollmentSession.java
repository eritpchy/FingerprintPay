package com.surcumference.fingerprint.runtime.storage;

import android.os.SystemClock;
import com.surcumference.fingerprint.storage.ConfigContract;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.crypto.Cipher;
import org.json.JSONObject;

public final class EnrollmentSession implements AutoCloseable {
    public interface Authentication {
        interface Callback {
            void success(Cipher cipher);
            void failed();
            void canceled();
            default void inputNotReady() { failed(); }
        }
        void start(String application, Cipher cipher, CredentialStore.Protection protection, Callback callback) throws Exception;
        void cancel();
    }
    public interface Credentials {
        boolean enabled(String application) throws Exception;
        long version(String application) throws Exception;
        Cipher prepare(String application, String transaction) throws Exception;
        CredentialStore.Protection protection();
        JSONObject encrypt(String application, String transaction, Cipher cipher, char[] password) throws Exception;
        void commit(String application, String transaction, long expectedVersion, JSONObject record) throws Exception;
        void discard(String application, String transaction);
        default Cipher prepareShared(Map<String, Long> targets, String transaction) throws Exception { throw new UnsupportedOperationException(); }
        default JSONObject encryptShared(String transaction, Cipher cipher, char[] password) throws Exception { throw new UnsupportedOperationException(); }
        default void commitShared(Map<String, Long> targets, String transaction, JSONObject record) throws Exception { throw new UnsupportedOperationException(); }
        default void discardShared(String transaction) { }
    }
    public interface Queue {
        boolean post(Runnable action, long delayMillis);
        void remove(Runnable action);
    }
    private final Authentication authentication;
    private final Credentials credentials;
    private final Queue queue;
    private final Map<String, Request> requests = new HashMap<>();
    private Request active;
    private boolean closed;
    private final Runnable completed;

    private static final class Request {
        final String application, id;
        final long version, deadline = SystemClock.elapsedRealtime() + 120000;
        final Map<String, Long> targets;
        final boolean shared;
        char[] password;
        Cipher cipher;
        CredentialStore.Protection protection;
        String status = "waiting";
        String failure;
        Runnable expiry, start;
        final AtomicBoolean response = new AtomicBoolean();
        Request(String application, char[] password, long version, String id, Map<String, Long> targets, boolean shared) {
            this.application = application; this.password = password.clone(); this.version = version; this.id = id;
            this.targets = java.util.Collections.unmodifiableMap(new java.util.TreeMap<>(targets)); this.shared = shared;
        }
        void wipe() { Arrays.fill(password, '\0'); password = new char[0]; cipher = null; }
    }

    public EnrollmentSession(Authentication authentication, Credentials credentials, Queue queue) {
        this(authentication, credentials, queue, () -> { });
    }
    public EnrollmentSession(Authentication authentication, Credentials credentials, Queue queue, Runnable completed) {
        if (authentication == null || credentials == null || queue == null)
            throw new IllegalArgumentException("Enrollment dependencies required");
        this.authentication = authentication; this.credentials = credentials; this.queue = queue; this.completed = completed;
    }

    public synchronized JSONObject begin(String application, char[] password, long expectedVersion) throws Exception {
        return begin(application, password, expectedVersion, UUID.randomUUID().toString().replace("-", ""));
    }

    public synchronized JSONObject begin(String application, char[] password, long expectedVersion, String transaction) throws Exception {
        return begin(application, java.util.Collections.singletonMap(application, expectedVersion), password, transaction, false);
    }

    public synchronized JSONObject beginShared(String application, Map<String, Long> targets, char[] password, String transaction) throws Exception {
        return begin(application, targets, password, transaction, true);
    }

    private JSONObject begin(String application, Map<String, Long> targets, char[] password, String transaction, boolean shared) throws Exception {
        if (closed || active != null) throw new IllegalStateException("Enrollment unavailable or busy");
        if (!ConfigContract.PACKAGES.contains(application) || password == null || password.length == 0 || password.length > 256
                || transaction == null || !transaction.matches("[0-9a-f]{32}"))
            throw new IllegalArgumentException("Invalid enrollment request");
        if (targets == null || targets.isEmpty() || targets.size() > ConfigContract.PACKAGES.size() || !targets.containsKey(application))
            throw new IllegalArgumentException("Invalid enrollment scope");
        for (Map.Entry<String, Long> target : targets.entrySet()) {
            if (!ConfigContract.PACKAGES.contains(target.getKey()) || target.getValue() == null || target.getValue() < 0
                    || target.getValue() == Long.MAX_VALUE) throw new IllegalArgumentException("Invalid enrollment target");
            Request prior = requests.get(target.getKey());
            if (prior != null && prior.id.equals(transaction)) throw new IllegalStateException("Enrollment transaction already consumed");
            if (!credentials.enabled(target.getKey()) || credentials.version(target.getKey()) != target.getValue())
                throw new IllegalStateException("Credential or application settings changed");
        }
        Request next = new Request(application, password, targets.get(application), transaction, targets, shared);
        active = next;
        for (String target : targets.keySet()) requests.put(target, next);
        next.expiry = () -> finish(next, "expired");
        next.start = () -> start(next);
        if (!queue.post(next.expiry, 120000) || !queue.post(next.start, 0)) finish(next, "failed");
        return status(application, next.id);
    }

    private synchronized void start(Request request) {
        if (!current(request)) return;
        try {
            request.cipher = request.shared ? credentials.prepareShared(request.targets, request.id)
                    : credentials.prepare(request.application, request.id);
            request.protection = credentials.protection();
            if (request.protection == null || (request.cipher == null) != (request.protection == CredentialStore.Protection.SOFTWARE))
                throw new SecurityException("Invalid enrollment protection");
            request.status = "authenticating";
            authentication.start(request.application, request.cipher, request.protection, new Authentication.Callback() {
                @Override public void success(Cipher cipher) {
                    if (!request.response.compareAndSet(false, true)) return;
                    if (!queue.post(() -> authorized(request, cipher), 0)) finish(request, "failed");
                }
                @Override public void failed() { if (request.response.compareAndSet(false, true)) finish(request, "failed"); }
                @Override public void canceled() { if (request.response.compareAndSet(false, true)) finish(request, "canceled"); }
            });
        } catch (Exception failure) { failed(request, failure); }
    }

    private synchronized void authorized(Request request, Cipher cipher) {
        if (!current(request) || !"authenticating".equals(request.status)) return;
        try {
            if (request.cipher != cipher) throw new SecurityException("Wrong enrollment authorization");
            for (Map.Entry<String, Long> target : request.targets.entrySet())
                if (!credentials.enabled(target.getKey()) || credentials.version(target.getKey()) != target.getValue())
                    throw new SecurityException("Enrollment authorization no longer valid");
            JSONObject record = request.shared ? credentials.encryptShared(request.id, cipher, request.password)
                    : credentials.encrypt(request.application, request.id, cipher, request.password);
            if (!current(request)) return;
            for (String target : request.targets.keySet())
                if (!credentials.enabled(target)) throw new SecurityException("Application disabled during enrollment");
            if (request.shared) credentials.commitShared(request.targets, request.id, record);
            else credentials.commit(request.application, request.id, request.version, record);
            finish(request, "done");
        } catch (Exception failure) { failed(request, failure); }
    }

    private void failed(Request request, Exception failure) {
        Throwable cause = failure;
        while (cause instanceof java.lang.reflect.InvocationTargetException && cause.getCause() != null) cause = cause.getCause();
        StackTraceElement[] stack = cause.getStackTrace();
        request.failure = cause.getClass().getSimpleName()
                + (stack.length == 0 ? "" : ":" + stack[0].getClassName() + "." + stack[0].getMethodName());
        finish(request, "failed");
    }

    private boolean current(Request request) {
        if (request != active || closed) return false;
        if (SystemClock.elapsedRealtime() >= request.deadline) { finish(request, "expired"); return false; }
        return true;
    }

    public synchronized JSONObject status(String application, String id) throws Exception {
        Request request = requests.get(application);
        if (request == null || !request.id.equals(id)) return new JSONObject().put("status", "superseded");
        current(request);
        JSONObject result = new JSONObject().put("id", request.id).put("status", request.status);
        if (request.protection != null) result.put("protection", request.protection.name());
        if (request.shared) result.put("applications", request.targets.size());
        if (request.failure != null) result.put("failure", request.failure);
        return result;
    }

    public synchronized void cancel(String application, String id) {
        Request request = requests.get(application);
        if (request != null && request.id.equals(id)) finish(request, "canceled");
    }

    public synchronized boolean isActive() { return active != null; }

    public synchronized void cancelActive() { if (active != null) finish(active, "canceled"); }

    private synchronized void finish(Request request, String status) {
        if (request != active) return;
        active = null; request.status = status;
        request.response.set(true);
        queue.remove(request.expiry); queue.remove(request.start);
        request.wipe();
        try { authentication.cancel(); } catch (RuntimeException ignored) { }
        if (!"done".equals(status)) try {
            if (request.shared) credentials.discardShared(request.id);
            else credentials.discard(request.application, request.id);
        } catch (RuntimeException ignored) { }
        try { completed.run(); } catch (RuntimeException ignored) { }
    }

    @Override public synchronized void close() {
        if (active != null) finish(active, "canceled");
        closed = true;
    }
}
