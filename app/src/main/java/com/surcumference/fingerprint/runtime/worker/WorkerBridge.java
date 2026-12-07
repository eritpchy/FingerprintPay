package com.surcumference.fingerprint.runtime.worker;

import android.hardware.fingerprint.FingerprintManager;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Parcel;
import android.graphics.Rect;
import android.os.ParcelFileDescriptor;
import com.surcumference.fingerprint.runtime.core.WindowIdentity;
import com.surcumference.fingerprint.runtime.bridge.RuntimeProtocol;
import com.surcumference.fingerprint.runtime.storage.CredentialStore;
import com.surcumference.fingerprint.runtime.storage.EnrollmentSession;
import com.surcumference.fingerprint.runtime.storage.WorkerIdentity;
import javax.crypto.Cipher;
import org.json.JSONObject;

public final class WorkerBridge extends Binder implements EnrollmentSession.Authentication, AutoCloseable {
    private final WorkerIdentity owner;
    private final Handler handler;
    private final Runnable invalidated;
    private volatile IBinder remote;
    private volatile int systemPid = -1, state = RuntimeProtocol.STARTING;
    private String diagnosticCode;
    private volatile boolean enrollmentAvailable;
    private final long startedAt = android.os.SystemClock.elapsedRealtime();
    public interface Windows { void changed(Target target); default void closed(IBinder window) { } }
    public static final class Target {
        public final WindowIdentity identity;
        public final String activity;
        public final IBinder token;
        public final Rect frame;
        public final int format;
        Target(WindowIdentity identity, String activity, IBinder token, Rect frame, int format) {
            this.identity = identity; this.activity = activity; this.token = token;
            this.frame = new Rect(frame); this.format = format;
        }
    }
    private Windows windows;
    private int enabled;
    private long windowSerial, peerChallenge;
    private IBinder lastWindow, lease;
    private int sequence;
    private volatile Target target;
    private Attempt attempt;
    public void observe(Windows observer) { windows = observer; }
    public Target target() { return target; }
    public boolean connected() { return remote != null; }
    public boolean inputAvailable() { return remote != null && state == RuntimeProtocol.ACTIVE; }
    public boolean leaseValid() { return lease != null && inputAvailable(); }
    public void enabled(int mask) throws Exception {
        enabled = mask;
        if (remote != null) call(RuntimeProtocol.ENABLED, data -> data.writeInt(mask));
    }
    private IBinder.DeathRecipient death;
    private volatile Runnable connectionChanged = () -> { };
    private boolean closed;
    public void onConnectionChanged(Runnable listener) { connectionChanged = listener; }
    public void checkConnection() {
        handler.post(() -> {
            IBinder expected = remote;
            if (expected != null) try { call(expected, RuntimeProtocol.STATUS, data -> { }, reply -> { reply.readInt(); reply.readInt(); }); }
            catch (Exception unavailable) { disconnected(expected); }
        });
    }

    WorkerBridge(WorkerIdentity owner, Handler handler, Runnable invalidated) {
        this.owner = owner; this.handler = handler; this.invalidated = invalidated;
    }

    @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
        if (Binder.getCallingUid() != 1000 || data.dataSize() > 4096) return false;
        try {
            data.enforceInterface(RuntimeProtocol.WORKER);
            if (code == RuntimeProtocol.CONNECT) {
                int version = data.readInt(), backend = data.readInt(), user = data.readInt();
                long challenge = data.readLong(); IBinder peer = data.readStrongBinder(); int pid = Binder.getCallingPid();
                if (version != RuntimeProtocol.VERSION || backend != backend() || user != owner.userId
                        || peer == null || data.dataAvail() != 0) return false;
                handler.post(() -> connect(peer, pid, challenge));
            } else {
                IBinder source = data.readStrongBinder(); int caller = Binder.getCallingPid();
                if (source == null) return false;
                if (code == RuntimeProtocol.DISCONNECTED) {
                    if (data.dataAvail() != 0) return false;
                    post(source, caller, () -> disconnected(source));
                } else if (code == RuntimeProtocol.STATE) {
                    int next = data.readInt(); boolean available = data.readInt() == 1;
                    if (data.dataAvail() != 0) return false;
                    post(source, caller, () -> {
                        setState(next, next == RuntimeProtocol.UNSUPPORTED || next == RuntimeProtocol.FAILED || next == RuntimeProtocol.CONFLICT
                                ? readDiagnostic(source, next) : null);
                        enrollmentAvailable = available && next != RuntimeProtocol.CONFLICT && next != RuntimeProtocol.FAILED;
                        if (!enrollmentAvailable) { cancel(); invalidated.run(); }
                    });
                } else if (code == RuntimeProtocol.AUTH_RESULT) {
                    IBinder request = data.readStrongBinder();
                    int result = data.readInt(), error = data.readInt();
                    if (request == null || result < 0 || result > 1 || data.dataAvail() != 0) return false;
                    post(source, caller, () -> finishAuthentication(request, result == 1, error));
                } else if (code == RuntimeProtocol.CANCELED) {
                    IBinder ended = data.readStrongBinder();
                    if (data.dataAvail() != 0) return false;
                    post(source, caller, () -> { if (lease != null && lease.equals(ended)) { lease = null; cancel(); invalidated.run(); } });
                } else if (code == RuntimeProtocol.WINDOW_CLOSED) {
                    IBinder ended = data.readStrongBinder();
                    if (ended == null || data.dataAvail() != 0) return false;
                    post(source, caller, () -> { if (windows != null) windows.closed(ended); });
                } else if (code == RuntimeProtocol.WINDOW) {
                    long generation = data.readLong(); int format = data.readInt(), present = data.readInt();
                    if (generation < 1 || format < 0 || format > 1 || present < 0 || present > 1) return false;
                    String pkg = null, activity = null; int uid = 0, display = 0, task = 0; IBinder token = null; Rect frame = null;
                    if (present == 1) {
                        pkg = data.readString(); activity = data.readString(); uid = data.readInt();
                        display = data.readInt(); task = data.readInt(); token = data.readStrongBinder(); frame = Rect.CREATOR.createFromParcel(data);
                        if (!com.surcumference.fingerprint.storage.ConfigContract.PACKAGES.contains(pkg) || uid / 100000 != owner.userId
                                || activity == null || activity.length() > 256 || token == null || frame.isEmpty()) return false;
                    }
                    if (data.dataAvail() != 0) return false;
                    final String name = pkg, component = activity; final int hostUid = uid, displayId = display, taskId = task;
                    final IBinder window = token; final Rect bounds = frame;
                    post(source, caller, () -> {
                        if (window != null && !window.equals(lastWindow)) { lastWindow = window; windowSerial++; }
                        target = window == null ? null : new Target(new WindowIdentity(owner.backend, name, owner.userId,
                                hostUid, displayId, taskId, windowSerial, generation), component, window, bounds, format);
                        if (windows != null) windows.changed(target);
                    });
                } else return false;
            }
            return true;
        } catch (RuntimeException malformed) { return false; }
    }

    private void post(IBinder source, int caller, Runnable work) {
        handler.post(() -> { if (source.equals(remote) && caller == systemPid) work.run(); });
    }
    int backend() { return owner.backend.name().equals("Zygisk") ? RuntimeProtocol.ZYGISK : RuntimeProtocol.XPOSED; }
    private void connect(IBinder peer, int pid, long challenge) {
        if (closed || peer.equals(remote)) return;
        IBinder.DeathRecipient nextDeath = () -> handler.post(() -> disconnected(peer));
        try {
            peer.linkToDeath(nextDeath, 0);
            call(peer, RuntimeProtocol.HELLO, data -> { data.writeLong(challenge); data.writeInt(enabled); }, reply -> { });
            disconnected(remote);
            peerChallenge = challenge;
            remote = peer; death = nextDeath; systemPid = pid; setState(RuntimeProtocol.STARTING, null);
            android.util.Log.i("FingerprintPay", "FP320-BRIDGE-CONNECTED backend=" + owner.backend);
            connectionChanged.run();
        } catch (Exception unavailable) {
            try { peer.unlinkToDeath(nextDeath, 0); } catch (RuntimeException ignored) { }
            if (remote == null) setState(state, "FP-HANDSHAKE");
            android.util.Log.w("FingerprintPay", "FP-HANDSHAKE: " + unavailable.getClass().getSimpleName());
        }
    }

    private String readDiagnostic(IBinder source, int expectedState) {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(RuntimeProtocol.BRIDGE);
            if (!source.transact(RuntimeProtocol.STATUS, data, reply, 0)) return null;
            reply.readException();
            int reportedState = reply.readInt();
            reply.readInt();
            // Older bridges end the status reply after the enrollment flag.
            return reportedState == expectedState && reply.dataAvail() > 0 ? reply.readString() : null;
        } catch (android.os.RemoteException | RuntimeException unavailable) {
            return null;
        } finally { data.recycle(); reply.recycle(); }
    }

    private synchronized void setState(int next, String code) {
        state = next;
        diagnosticCode = code;
    }

    public synchronized JSONObject status() throws Exception {
        String[] states = {"starting", "active", "conflict", "unsupported", "failed"};
        String value = state >= 0 && state < states.length ? states[state] : "failed";
        if (state == RuntimeProtocol.STARTING && remote == null && android.os.SystemClock.elapsedRealtime() - startedAt > 10000) value = "unavailable";
        String code = diagnosticCode;
        if (code == null && "unavailable".equals(value)) code = "FP-BRIDGE-WAIT";
        return new JSONObject().put("state", value).put("diagnosticCode", code)
                .put("backend", owner.backend.name()).put("user", owner.userId)
                .put("connected", remote != null)
                .put("enrollment", enrollmentAvailable && remote != null).put("automaticInput", inputAvailable()).put("inputLimit", 256);
    }

    @Override public void start(String application, Cipher cipher, CredentialStore.Protection protection, Callback callback) throws Exception {
        authenticate(cipher, protection, "FingerprintPay - 保存支付密码", callback);
    }

    public void authenticate(Cipher cipher, CredentialStore.Protection protection, String title, Callback callback) throws Exception {
        authenticate(cipher, protection, title, RuntimeProtocol.PROMPT_SYSTEM, callback);
    }

    public void authenticate(Cipher cipher, CredentialStore.Protection protection, String title, int presentation, Callback callback) throws Exception {
        if (!enrollmentAvailable || remote == null || attempt != null) throw new IllegalStateException("System authentication unavailable");
        long operation = 0;
        if (cipher != null) {
            if (android.os.Build.VERSION.SDK_INT >= 35) {
                operation = new android.hardware.biometrics.BiometricPrompt.CryptoObject(cipher).getOperationHandle();
            } else {
                FingerprintManager.CryptoObject crypto = new FingerprintManager.CryptoObject(cipher);
                java.lang.reflect.Method method = FingerprintManager.CryptoObject.class.getMethod("getOpId");
                method.setAccessible(true); operation = ((Number) method.invoke(crypto)).longValue();
            }
            if (operation == 0) throw new SecurityException("Authentication-bound operation required");
        }
        Attempt next = new Attempt(cipher, callback); attempt = next;
        long handle = operation;
        try { call(RuntimeProtocol.AUTHENTICATE, data -> {
            data.writeLong(handle); data.writeString(title); data.writeInt(presentation); data.writeStrongBinder(next);
        }); } catch (Exception failure) { attempt = null; throw failure; }
    }

    @Override public void cancel() {
        attempt = null;
        if (remote != null) try { call(RuntimeProtocol.CANCEL_AUTH, data -> { }); } catch (Exception ignored) { }
    }

    public void connectUser(int user) throws Exception {
        if (owner.userId != 0 || backend() != RuntimeProtocol.ZYGISK) throw new SecurityException("Supervisor worker required");
        call(RuntimeProtocol.CONNECT_USER, data -> data.writeInt(user));
    }

    android.os.Bundle weChatAutofill(Target target, String[] anchors, long race) throws Exception {
        return captureStructure(RuntimeProtocol.WECHAT_AUTOFILL, target, anchors, race);
    }

    android.os.Bundle accessibility(Target target, long race) throws Exception {
        return captureStructure(RuntimeProtocol.ACCESSIBILITY_CAPTURE, target, null, race);
    }

    android.os.Bundle cachedControls(Target target, String[] anchors, long race) throws Exception {
        return captureStructure(RuntimeProtocol.CACHED_CAPTURE, target, anchors, race);
    }

    private android.os.Bundle captureStructure(int operation, Target target, String[] anchors, long race) throws Exception {
        android.os.Bundle[] result = new android.os.Bundle[1];
        call(operation, data -> {
            data.writeStrongBinder(target.token);
            data.writeLong(target.identity.generation);
            data.writeLong(race);
            if (anchors != null) data.writeStringArray(anchors);
        }, reply -> result[0] = reply.readBundle());
        return result[0];
    }

    int capture(Target expected, int format, ParcelFileDescriptor output, boolean parallel, long race) throws Exception {
        int[] size = new int[1];
        call(parallel ? RuntimeProtocol.PARALLEL_NATIVE_CAPTURE : RuntimeProtocol.CAPTURE, data -> {
            data.writeStrongBinder(expected.token); data.writeLong(expected.identity.generation);
            if (parallel) data.writeLong(race);
            data.writeInt(format);
            output.writeToParcel(data, 0);
        }, reply -> {
            size[0] = reply.readInt();
            if (size[0] < 1 || size[0] > 4194304) throw new IllegalStateException("Invalid capture size");
        });
        return size[0];
    }

    void stopCaptureRace(long race) {
        IBinder peer = remote;
        if (peer == null) return;
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(RuntimeProtocol.BRIDGE);
            data.writeLong(peerChallenge);
            data.writeLong(race);
            peer.transact(RuntimeProtocol.CANCEL_CAPTURE_RACE, data, null, IBinder.FLAG_ONEWAY);
        } catch (android.os.RemoteException unavailable) {
            android.util.Log.d("FingerprintPay", "FP320-RACE-CANCEL-UNAVAILABLE attempt=" + race);
        } finally {
            data.recycle();
        }
    }
    public void protect(Target expected, Rect keyboard, long until, int volume, long version) throws Exception {
        if (lease != null) throw new IllegalStateException("Input lease already exists");
        call(RuntimeProtocol.PROTECT, data -> {
            data.writeStrongBinder(expected.token); data.writeLong(expected.identity.generation);
            keyboard.writeToParcel(data, 0); data.writeLong(until); data.writeInt(volume); data.writeLong(version);
        }, reply -> lease = reply.readStrongBinder());
    }
    public boolean supportsLegacyPrompt(Target expected) {
        boolean[] result = {false};
        try {
            call(RuntimeProtocol.LEGACY_PROMPT, data -> {
                data.writeStrongBinder(expected.token); data.writeLong(expected.identity.generation);
            }, reply -> result[0] = reply.readInt() == 1);
        } catch (Exception unavailable) { return false; }
        return result[0];
    }
    public void beginInput(int count, long version, boolean editable) throws Exception {
        beginInput(count, version, editable, null);
    }
    public void beginInput(int count, long version, boolean editable, Rect confirmation) throws Exception {
        beginInput(count, version, editable, confirmation, null);
    }
    public void beginInput(int count, long version, boolean editable, Rect confirmation, Rect keyboard) throws Exception {
        beginInput(count, version, editable, confirmation, keyboard, 0, null);
    }
    public void beginInput(int count, long version, boolean editable, Rect confirmation, Rect keyboard,
                           int backspaces, Rect backspace) throws Exception {
        call(RuntimeProtocol.BEGIN_INPUT, data -> {
            data.writeStrongBinder(lease); data.writeInt(count); data.writeLong(version); data.writeInt(editable ? 1 : 0);
            data.writeInt(confirmation == null ? 0 : 1);
            if (confirmation != null) confirmation.writeToParcel(data, 0);
            if (keyboard != null) keyboard.writeToParcel(data, 0);
            if (backspaces > 0) {
                data.writeInt(backspaces);
                backspace.writeToParcel(data, 0);
            }
        });
        sequence = 0;
    }
    public boolean confirm() throws Exception {
        boolean[] result = {false};
        call(RuntimeProtocol.CONFIRM, data -> { data.writeStrongBinder(lease); data.writeInt(sequence++); },
                reply -> result[0] = reply.readInt() == 1);
        return result[0];
    }
    public void endEpisode(Target expected) throws Exception {
        call(RuntimeProtocol.END_EPISODE, data -> {
            data.writeStrongBinder(expected.token); data.writeLong(expected.identity.generation);
        });
    }
    public boolean tap(float x, float y) throws Exception {
        boolean[] result = {false};
        call(RuntimeProtocol.TAP, data -> { data.writeStrongBinder(lease); data.writeInt(sequence++); data.writeFloat(x); data.writeFloat(y); },
                reply -> result[0] = reply.readInt() == 1);
        return result[0];
    }
    public boolean character(int code, int meta) throws Exception {
        boolean[] result = {false};
        call(RuntimeProtocol.CHARACTER, data -> {
            data.writeStrongBinder(lease); data.writeInt(sequence++); data.writeInt(code); data.writeInt(meta);
        }, reply -> result[0] = reply.readInt() == 1);
        return result[0];
    }
    public void release() {
        lease = null;
        if (remote != null) try { call(RuntimeProtocol.RELEASE, data -> { }); } catch (Exception ignored) { }
    }

    private static final class Attempt extends Binder {
        final Cipher cipher; final Callback callback;
        Attempt(Cipher cipher, Callback callback) { this.cipher = cipher; this.callback = callback; }
    }

    private void finishAuthentication(IBinder request, boolean success, int error) {
        Attempt current = attempt;
        if (current == null || !current.equals(request)) return;
        attempt = null;
        android.util.Log.i("FingerprintPay", "FP320-AUTH-RESULT success=" + success
                + " available=" + enrollmentAvailable + " platformCode=" + error);
        if (success && enrollmentAvailable) current.callback.success(current.cipher);
        else if (error == RuntimeProtocol.AUTH_INPUT_NOT_READY) current.callback.inputNotReady();
        else if (error == 5 || error == 10 || error == 13) current.callback.canceled();
        else current.callback.failed();
    }

    private void call(int operation, Writer writer) throws Exception { call(operation, writer, reply -> { }); }
    private void call(int operation, Writer writer, Reader reader) throws Exception {
        call(remote, operation, writer, reader);
    }
    private void call(IBinder target, int operation, Writer writer, Reader reader) throws Exception {
        if (target == null) throw new IllegalStateException("System bridge disconnected");
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(RuntimeProtocol.BRIDGE); writer.write(data);
            if (!target.transact(operation, data, reply, 0)) {
                disconnected(target);
                throw new IllegalStateException("System bridge session unavailable");
            }
            reply.readException(); reader.read(reply);
        } catch (android.os.RemoteException unavailable) {
            disconnected(target); throw unavailable;
        } finally { data.recycle(); reply.recycle(); }
    }

    private void disconnected(IBinder expected) {
        if (expected == null || !expected.equals(remote)) return;
        android.util.Log.w("FingerprintPay", "FP320-BRIDGE-LOST backend=" + owner.backend);
        IBinder previous = remote; remote = null; systemPid = -1; enrollmentAvailable = false; setState(RuntimeProtocol.FAILED, "FP-BRIDGE-LOST");
        peerChallenge = 0;
        lease = null; target = null; lastWindow = null;
        Attempt current = attempt; attempt = null;
        if (previous != null) try { previous.unlinkToDeath(death, 0); } catch (RuntimeException ignored) { }
        if (windows != null) windows.changed(null);
        if (current != null) current.callback.canceled();
        invalidated.run();
        connectionChanged.run();
    }
    @Override public void close() { closed = true; cancel(); disconnected(remote); }
    private interface Reader { void read(Parcel reply) throws Exception; }
    private interface Writer { void write(Parcel data); }
}
