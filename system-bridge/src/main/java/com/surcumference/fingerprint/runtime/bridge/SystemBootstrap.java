package com.surcumference.fingerprint.runtime.bridge;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Rect;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.os.UserHandle;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public final class SystemBootstrap extends Binder {
    private static final String SHARED = "fingerprintpay.runtime.system.v1";
    private static final String[] PACKAGES = PaymentApplications.PACKAGES.toArray(new String[0]);
    private static final Set<String> TARGETS = PaymentApplications.TARGETS;
    private final Handler handler;
    private final Map<Long, Peer> peers = new HashMap<>();
    private final Map<Long, RetryBackoff> retries = new HashMap<>();
    private final Map<Long, Runnable> reconnects = new HashMap<>();
    private final Set<Integer> stoppedUsers = new HashSet<>();
    private final Map<Integer, Long> apkVersions = new HashMap<>();
    private final Map<IBinder, SystemWindowAccess.Window> attemptedWindows = java.util.Collections.synchronizedMap(new HashMap<>());
    private volatile int backends, state = RuntimeProtocol.STARTING;
    private String diagnosticCode;
    private int availabilityChecks, fingerprintChecks;
    private SystemWindowAccess windows;
    private volatile WindowEvents events;
    private TouchGuard guard;
    private volatile InputFilterChain filter;
    private volatile TouchGuard.Session filterLease;
    private SystemInputDispatcher input;
    private SystemBiometric biometric;
    private PaymentDimmer dimmer;
    private final ViewDebugChannel channel = new ViewDebugChannel();
    private volatile SystemWindowAccess.Window target;
    private volatile long targetRevision = 1;
    private volatile long processedCaptureRevision;

    public static void start(String backend) {
        if (android.os.Process.myUid() != 1000) throw new SecurityException("System process required");
        int mode = "Zygisk".equals(backend) ? RuntimeProtocol.ZYGISK : "Xposed".equals(backend) ? RuntimeProtocol.XPOSED : 0;
        if (mode == 0) throw new IllegalArgumentException("Unknown runtime backend");
        synchronized (System.getProperties()) {
            Object existing = System.getProperties().get(SHARED);
            if (existing == null) {
                if (!BootLatch.claim()) return;
                SystemBootstrap created = new SystemBootstrap(mode);
                System.getProperties().put(SHARED, created);
                created.handler.post(created::initialize);
            } else if (existing instanceof IBinder) {
                Parcel data = Parcel.obtain();
                try { data.writeInterfaceToken(RuntimeProtocol.BRIDGE); data.writeInt(mode); ((IBinder) existing).transact(1, data, null, 0); }
                catch (Exception ignored) { }
                finally { data.recycle(); }
            }
        }
    }

    private SystemBootstrap(int mode) {
        backends = mode;
        HandlerThread thread = new HandlerThread("FingerprintPay-bridge", android.os.Process.THREAD_PRIORITY_BACKGROUND);
        thread.start(); handler = new Handler(thread.getLooper()) {
            @Override public void dispatchMessage(Message message) {
                try { super.dispatchMessage(message); } catch (Throwable failure) { fail("FP-DISPATCH", failure); }
            }
        };
    }

    @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
        if (code != 1 || Binder.getCallingPid() != android.os.Process.myPid() || Binder.getCallingUid() != 1000) return false;
        data.enforceInterface(RuntimeProtocol.BRIDGE);
        int mode = data.readInt();
        if (mode != RuntimeProtocol.XPOSED && mode != RuntimeProtocol.ZYGISK || data.dataAvail() != 0) return false;
        backends |= mode;
        if (backends == 3) handler.post(() -> {
            setState(RuntimeProtocol.CONFLICT, null);
            if (dimmer != null) dimmer.close();
            if (guard != null) guard.cancel();
            for (Peer peer : new ArrayList<>(peers.values())) { if (biometric != null && peer.worker != null) biometric.cancel(peer.worker); peer.notifyState(); }
            refreshObservation();
            if (windows != null) { ensurePeer(0, RuntimeProtocol.ZYGISK); ensurePeer(0, RuntimeProtocol.XPOSED); }
        });
        return true;
    }

    private void initialize() {
        try {
            Object service = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "window");
            boolean booted = "1".equals(Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class).invoke(null, "sys.boot_completed"));
            if (service == null || !booted) {
                if (++availabilityChecks < 180) handler.postDelayed(this::initialize, availabilityChecks < 10 ? 100 : availabilityChecks < 20 ? 500 : 1000);
                else {
                    String code = booted ? "FP-WINDOW-TIMEOUT" : "FP-BOOT-TIMEOUT";
                    setState(RuntimeProtocol.FAILED, code);
                    android.util.Log.w("FingerprintPay", code);
                }
                return;
            }
            windows = new SystemWindowAccess();
            dimmer = new PaymentDimmer(handler);
            guard = new TouchGuard(this::windowRevision, ended -> handler.post(() -> protectionEnded(ended)));
            String capabilityCode = null;
            try { input = new SystemInputDispatcher(); }
            catch (ReflectiveOperationException | RuntimeException unavailable) {
                capabilityCode = "FP-INPUT-INIT";
                reportUnavailable(capabilityCode, unavailable);
                input = null;
            }
            try { biometric = new SystemBiometric(windows.context()); }
            catch (ReflectiveOperationException | RuntimeException unavailable) {
                if (unavailable instanceof SystemBiometric.MissingServiceException
                        && !RuntimeProtocol.supportsSystemFingerprintPrompt()
                        && windows.context().getPackageManager().hasSystemFeature("android.hardware.fingerprint")
                        && ++fingerprintChecks < 30) {
                    handler.postDelayed(this::initialize, 500);
                    return;
                }
                String code = unavailable instanceof SystemBiometric.MissingServiceException ? "FP-BIO-MISSING" : "FP-BIO-INIT";
                reportUnavailable(code, unavailable);
                capabilityCode = capabilityCode == null ? code : capabilityCode + ", " + code;
                biometric = null;
            }
            if (backends == 3) setState(RuntimeProtocol.CONFLICT, null);
            else setState(capabilityCode == null ? RuntimeProtocol.ACTIVE : RuntimeProtocol.UNSUPPORTED, capabilityCode);
            registerLifecycle();
            if ((backends & RuntimeProtocol.ZYGISK) != 0) registerWorkers();
            int user = (Integer) Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null);
            if ((backends & RuntimeProtocol.ZYGISK) != 0) ensurePeer(0, RuntimeProtocol.ZYGISK);
            if ((backends & RuntimeProtocol.XPOSED) != 0) ensurePeer(user, RuntimeProtocol.XPOSED);
            refreshObservation();
        } catch (Throwable failure) {
            fail("FP-BRIDGE-INIT", failure);
        }
    }

    static void reportUnavailable(String stage, Throwable failure) {
        while (failure instanceof java.lang.reflect.InvocationTargetException && failure.getCause() != null)
            failure = failure.getCause();
        StackTraceElement[] stack = failure.getStackTrace();
        String member = failure.getMessage();
        boolean missingMember = (failure instanceof NoSuchFieldException || failure instanceof NoSuchMethodException)
                && member != null && member.matches("[a-zA-Z0-9_.$]{1,192}");
        android.util.Log.w("FingerprintPay", stage + " unavailable: " + failure.getClass().getSimpleName()
                + (missingMember ? " " + member : "")
                + (stack.length == 0 ? "" : " at " + stack[0]));
    }

    private Context userContext(int user) throws ReflectiveOperationException {
        if (user == android.os.Process.myUid() / 100000) return windows.context();
        Object handle = UserHandle.class.getDeclaredConstructor(int.class).newInstance(user);
        return (Context) Reflection.call(windows.context(), "createPackageContextAsUser",
                new Class<?>[]{String.class, int.class, UserHandle.class}, "android", 0, handle);
    }

    private void registerLifecycle() throws ReflectiveOperationException {
        android.content.BroadcastReceiver receiver = new android.content.BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                String action = intent.getAction(); int user = intent.getIntExtra("android.intent.extra.user_handle", -1);
                if (Intent.ACTION_PACKAGE_REPLACED.equals(action)) {
                    int uid = intent.getIntExtra(Intent.EXTRA_UID, -1);
                    if (uid >= 0 && intent.getData() != null && RuntimeProtocol.APK.equals(intent.getData().getSchemeSpecificPart())
                            && (backends & RuntimeProtocol.XPOSED) != 0) ensurePeer(uid / 100000, RuntimeProtocol.XPOSED);
                    return;
                }
                if ("android.intent.action.USER_UNLOCKED".equals(action)) {
                    stoppedUsers.remove(user);
                    if ((backends & RuntimeProtocol.XPOSED) != 0) ensurePeer(user, RuntimeProtocol.XPOSED);
                    refreshObservation(); return;
                }
                if (Intent.ACTION_SCREEN_ON.equals(action) || Intent.ACTION_USER_PRESENT.equals(action)) {
                    refreshObservation(); return;
                }
                if (user >= 0 && ("android.intent.action.USER_STOPPED".equals(action) || "android.intent.action.USER_REMOVED".equals(action))) {
                    stoppedUsers.add(user);
                    for (int backend : new int[]{RuntimeProtocol.XPOSED, RuntimeProtocol.ZYGISK}) {
                        long key = (long) backend << 32 | user;
                        retries.remove(key);
                        Runnable pending = reconnects.remove(key);
                        if (pending != null) handler.removeCallbacks(pending);
                    }
                }
                boolean all = Intent.ACTION_SCREEN_OFF.equals(action) || "android.intent.action.USER_SWITCHED".equals(action);
                if (all) attemptedWindows.clear();
                if (all || target != null && target.uid / 100000 == user) { dimmer.close(); guard.cancel(); target = null; targetRevision++; }
                for (Peer peer : new ArrayList<>(peers.values())) {
                    if (!all && peer.user != user) continue;
                    if (biometric != null && peer.worker != null) biometric.cancel(peer.worker);
                    if (peer.user == user && ("android.intent.action.USER_STOPPED".equals(action)
                            || "android.intent.action.USER_REMOVED".equals(action))) {
                        peer.retired = true; peer.close(); retries.remove((long) peer.backend << 32 | peer.user);
                        if (peer.backend == RuntimeProtocol.ZYGISK) try { rootRequest("runtimeStop", peer.user); } catch (Exception ignored) { }
                    } else peer.notifyWindow(null);
                }
                if ("android.intent.action.USER_SWITCHED".equals(action)) {
                    if ((backends & RuntimeProtocol.XPOSED) != 0) ensurePeer(user, RuntimeProtocol.XPOSED);
                    refreshObservation();
                }
                if (Intent.ACTION_SCREEN_OFF.equals(action)) refreshObservation();
            }
        };
        android.content.IntentFilter filter = new android.content.IntentFilter();
        for (String action : new String[]{"android.intent.action.USER_UNLOCKED", "android.intent.action.USER_SWITCHED",
                "android.intent.action.USER_STOPPED", "android.intent.action.USER_REMOVED", Intent.ACTION_SCREEN_OFF,
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT}) filter.addAction(action);
        registerLifecycleReceiver(receiver, filter);
        if ((backends & RuntimeProtocol.XPOSED) != 0) {
            android.content.IntentFilter updates = new android.content.IntentFilter(Intent.ACTION_PACKAGE_REPLACED);
            updates.addDataScheme("package");
            registerLifecycleReceiver(receiver, updates);
        }
    }

    private void registerLifecycleReceiver(android.content.BroadcastReceiver receiver, android.content.IntentFilter filter)
            throws ReflectiveOperationException {
        UserHandle all = (UserHandle) UserHandle.class.getField("ALL").get(null);
        if (android.os.Build.VERSION.SDK_INT >= 33)
            Reflection.call(windows.context(), "registerReceiverAsUser", new Class<?>[]{android.content.BroadcastReceiver.class,
                    UserHandle.class, android.content.IntentFilter.class, String.class, Handler.class, int.class},
                    receiver, all, filter, null, handler, Context.RECEIVER_EXPORTED);
        else Reflection.call(windows.context(), "registerReceiverAsUser", new Class<?>[]{android.content.BroadcastReceiver.class,
                UserHandle.class, android.content.IntentFilter.class, String.class, Handler.class}, receiver, all, filter, null, handler);
    }

    private void registerWorkers() {
        android.content.BroadcastReceiver receiver = new android.content.BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (!RuntimeProtocol.REGISTER.equals(intent.getAction())) return;
                try {
                    int user = intent.getIntExtra("user", -1);
                    Peer peer = peers.get((long) RuntimeProtocol.ZYGISK << 32 | (user & 0xffffffffL));
                    if (peer == null || peer.closed || peer.worker != null || intent.getExtras() == null) return;
                    IBinder worker = intent.getExtras().getBinder("worker");
                    if (worker == null || !worker.isBinderAlive()) return;
                    peer.expectedPid = startRootWorker(user);
                    peer.connect(worker);
                } catch (Exception unavailable) { reportUnavailable("worker-registration", unavailable); }
            }
        };
        android.content.IntentFilter filter = new android.content.IntentFilter(RuntimeProtocol.REGISTER);
        if (android.os.Build.VERSION.SDK_INT >= 33)
            windows.context().registerReceiver(receiver, filter, "android.permission.INTERACT_ACROSS_USERS_FULL", handler, Context.RECEIVER_EXPORTED);
        else windows.context().registerReceiver(receiver, filter, "android.permission.INTERACT_ACROSS_USERS_FULL", handler);
    }

    private void changed() {
        if (windows == null || events == null || state == RuntimeProtocol.FAILED) return;
        try {
            java.util.List<SystemWindowAccess.Window> attempted;
            synchronized (attemptedWindows) { attempted = new ArrayList<>(attemptedWindows.values()); }
            for (SystemWindowAccess.Window old : attempted) if (!windows.registered(old)) attemptedWindows.remove(old.token);
            SystemWindowAccess.Window next = backends == 3 ? null : windows.focused(TARGETS);
            SystemWindowAccess.Window previous = target;
            for (Peer peer : peers.values()) if (biometric != null) {
                if (peer.lease != null && peer.leaseWindow != null) {
                    long sensorRevision = events.revision();
                    Rect sensor = biometric.sensorBounds(peer.worker);
                    guard.sensorRegion(peer.lease, windows.fingerprintRegion(peer.leaseWindow.displayId, sensor), sensorRevision);
                }
                boolean ownsPrompt = biometric.ownsPrompt(peer.worker);
                if (ownsPrompt && next == null && windows.biometricPromptFocused()) {
                    if (peer.lease != null) guard.promptVisible(peer.lease, true);
                    return;
                }
                // Framework authentication starts asynchronously before its prompt has a session.
                if (peer.prompt && peer.lease != null && (ownsPrompt || biometric.authenticating(peer.worker))) {
                    guard.promptVisible(peer.lease, false);
                    if (previous != null && (previous.sameTarget(next) || next == null && targetAwaitingFocus(previous))) return;
                    if (android.util.Log.isLoggable("FingerprintPay", android.util.Log.DEBUG))
                        android.util.Log.d("FingerprintPay", "authentication-window changed: target=" + (next != null)
                                + " sameToken=" + (previous != null && next != null && previous.token.equals(next.token))
                                + " ownsPrompt=" + ownsPrompt + " focusMissing=" + windows.focusMissing());
                }
            }
            if (dimmer != null) dimmer.windowChanged(next);
            long revision = events.captureRevision();
            if (revision != processedCaptureRevision || previous == null && next != null || previous != null && !previous.sameTarget(next)) targetRevision++;
            processedCaptureRevision = revision;
            target = next;
            if (previous != null && !previous.sameTarget(next)) {
                guard.cancel();
            }
            if (next != null) ensurePeer(next.uid / 100000, backends);
            for (Peer peer : new ArrayList<>(peers.values())) peer.notifyWindow(next != null && next.uid / 100000 == peer.user ? next : null);
        } catch (Throwable failure) { fail("FP-WINDOW-READ", failure); }
    }

    private boolean targetAwaitingFocus(SystemWindowAccess.Window window) throws ReflectiveOperationException {
        boolean waiting = window != null && windows.focusMissing() && windows.registered(window);
        if (waiting && android.util.Log.isLoggable("FingerprintPay", android.util.Log.DEBUG))
            android.util.Log.d("FingerprintPay", "authentication-window focus gap retained");
        return waiting;
    }

    private long windowRevision() {
        WindowEvents current = events;
        return current == null ? -1 : current.revision();
    }

    private ViewDebugChannel.CaptureWindow captureFence(WindowEvents watched, long revision, long generation) {
        return new ViewDebugChannel.CaptureWindow() {
            @Override public boolean isCurrent() {
                return events == watched && !watched.isClosed()
                        && watched.captureRevision() == revision && targetRevision == generation;
            }

            @Override public String invalidReason() {
                if (events != watched || watched.isClosed()) return "OBSERVATION_STOPPED";
                return watched.captureRevision() != revision ? watched.captureChange() : "TARGET_GENERATION";
            }
        };
    }

    private void refreshObservation() {
        if (windows == null || state == RuntimeProtocol.FAILED) return;
        try {
            Map<Integer, Set<String>> enabled = new HashMap<>();
            for (Peer peer : peers.values()) if (state == RuntimeProtocol.ACTIVE && !peer.closed
                    && peer.pid != -1 && backends == peer.backend && peer.enabled != 0) {
                Set<String> packages = enabled.get(peer.user);
                if (packages == null) { packages = new HashSet<>(); enabled.put(peer.user, packages); }
                packages.addAll(peer.allowed());
            }
            windows.enabled(enabled);
            android.os.PowerManager power = (android.os.PowerManager) windows.context().getSystemService(Context.POWER_SERVICE);
            android.app.KeyguardManager keyguard = (android.app.KeyguardManager) windows.context().getSystemService(Context.KEYGUARD_SERVICE);
            if (enabled.isEmpty() || power == null || !power.isInteractive() || keyguard == null || keyguard.isKeyguardLocked()) {
                attemptedWindows.clear();
                if (dimmer != null) dimmer.close();
                if (guard != null) guard.cancel();
                target = null; targetRevision++;
                WindowEvents previous = events; events = null;
                if (previous != null) previous.close();
                for (Peer peer : peers.values()) peer.notifyWindow(null);
                return;
            }
            if (events == null) events = windows.observe(handler, ignored -> changed());
            changed();
        } catch (Throwable failure) { fail("FP-WINDOW-OBSERVE", failure); }
    }

    private synchronized void setState(int next, String code) {
        state = next;
        diagnosticCode = code;
    }

    private synchronized void writeStatus(Parcel reply) {
        reply.writeNoException();
        reply.writeInt(state);
        reply.writeInt(biometric != null ? 1 : 0);
        reply.writeString(diagnosticCode);
    }

    private void fail(String code, Throwable failure) {
        reportUnavailable(code, failure);
        setState(RuntimeProtocol.FAILED, code);
        target = null;
        if (dimmer != null) dimmer.close();
        try { if (guard != null) guard.cancel(); } catch (Throwable ignored) { }
        try { if (events != null) events.close(); } catch (Throwable ignored) { }
        try { if (filter != null) filter.close(); } catch (Throwable ignored) { }
        try { for (Peer peer : new ArrayList<>(peers.values())) {
            if (biometric != null && peer.worker != null) biometric.cancel(peer.worker);
            peer.notifyState();
        } } catch (Throwable ignored) { }
    }

    private void protectionEnded(TouchGuard.Session ended) {
        if (dimmer != null) dimmer.released(ended);
        if (filterLease == ended) {
            filterLease = null;
            if (filter != null) { InputFilterChain previous = filter; filter = null; previous.close(); }
        }
        for (Peer peer : new ArrayList<>(peers.values())) if (peer.lease == ended) {
            IBinder token = peer.leaseToken;
            if (peer.leaseExpiry != null) handler.removeCallbacks(peer.leaseExpiry);
            peer.leaseExpiry = null;
            peer.prompt = false; peer.confirmationPending = false; peer.leaseWindow = null; peer.lease = null; peer.authorized = null; peer.leaseToken = null; peer.remaining = 0;
            if (biometric != null && peer.worker != null) biometric.cancel(peer.worker);
            peer.send(RuntimeProtocol.CANCELED, data -> data.writeStrongBinder(token));
        }
    }

    private void ensurePeer(int user, int mode) {
        if (mode != RuntimeProtocol.XPOSED && mode != RuntimeProtocol.ZYGISK || user < 0 || user > 21474 || stoppedUsers.contains(user)) return;
        long key = (long) mode << 32 | user;
        if (peers.containsKey(key) || peers.size() >= 8) return;
        android.content.pm.ApplicationInfo application = null;
        if (mode == RuntimeProtocol.XPOSED) try {
            Context context = userContext(user);
            if (android.os.Build.VERSION.SDK_INT >= 24
                    && !((android.os.UserManager) context.getSystemService(Context.USER_SERVICE)).isUserUnlocked()) return;
            android.content.pm.PackageInfo installed = context.getPackageManager().getPackageInfo(RuntimeProtocol.APK, 0);
            application = installed.applicationInfo;
            if (application == null || application.uid / 100000 != user) return;
            long version = android.os.Build.VERSION.SDK_INT >= 28 ? installed.getLongVersionCode() : installed.versionCode;
            Long previous = apkVersions.put(user, version);
            if (previous != null && previous.longValue() != version) retries.remove(key);
        } catch (ReflectiveOperationException | android.content.pm.PackageManager.NameNotFoundException unavailable) { return; }
        RetryBackoff retry = retries.get(key);
        if (retry != null && retry.remaining(SystemClock.elapsedRealtime()) > 0) {
            scheduleReconnect(user, mode, retry.remaining(SystemClock.elapsedRealtime())); return;
        }
        Runnable pending = reconnects.remove(key);
        if (pending != null) handler.removeCallbacks(pending);
        Peer peer = new Peer(user, mode);
        peers.put(key, peer);
        handler.postDelayed(peer.connectionTimeout, mode == RuntimeProtocol.XPOSED ? 10000 : 60000);
        try {
            if (mode == RuntimeProtocol.XPOSED) {
                Object handle = UserHandle.class.getDeclaredConstructor(int.class).newInstance(user);
                peer.uid = application.uid;
                Intent intent = new Intent().setComponent(new ComponentName(RuntimeProtocol.APK, RuntimeProtocol.SERVICE));
                peer.bound = true;
                boolean bound = Boolean.TRUE.equals(Reflection.call(windows.context(), "bindServiceAsUser",
                        new Class<?>[]{Intent.class, ServiceConnection.class, int.class, UserHandle.class}, intent, peer,
                        Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT, handle));
                if (!bound) throw new IllegalStateException("Runtime service unavailable");
            } else {
                peer.uid = user * 100000 + 1000;
                peer.expectedPid = startRootWorker(user);
            }
        } catch (Throwable failure) { reportUnavailable("worker-bind-" + mode + "-user-" + user, failure); peer.close(); }
    }

    private void scheduleReconnect(int user, int backend, long delay) {
        long key = (long) backend << 32 | user;
        if (reconnects.containsKey(key)) return;
        Runnable retry = () -> { reconnects.remove(key); ensurePeer(user, backend); };
        reconnects.put(key, retry); handler.postDelayed(retry, delay);
    }

    private int startRootWorker(int user) throws Exception {
        org.json.JSONObject response = rootRequest("runtimeStart", user);
        int pid = response.optInt("pid", -1);
        if (pid <= 0) throw new IllegalStateException("Runtime worker unavailable");
        return pid;
    }
    private org.json.JSONObject rootRequest(String operation, int user) throws Exception {
        try (LocalSocket socket = new LocalSocket()) {
            socket.connect(new LocalSocketAddress("fingerprintpay.config.v1", LocalSocketAddress.Namespace.ABSTRACT));
            socket.setSoTimeout(1500);
            if (socket.getPeerCredentials().getUid() != 0) throw new SecurityException("Untrusted runtime supervisor");
            byte[] request = ("{\"op\":\"" + operation + "\",\"user\":" + user + "}").getBytes(StandardCharsets.UTF_8);
            DataOutputStream output = new DataOutputStream(socket.getOutputStream());
            output.writeInt(request.length); output.write(request); output.flush();
            DataInputStream input = new DataInputStream(socket.getInputStream());
            int length = input.readInt();
            if (length < 1 || length > 1024) throw new IllegalStateException("Invalid supervisor response");
            byte[] reply = new byte[length]; input.readFully(reply);
            org.json.JSONObject response = new org.json.JSONObject(new String(reply, StandardCharsets.UTF_8));
            if (!response.optBoolean("ok")) throw new IllegalStateException("Runtime supervisor rejected request");
            return response;
        }
    }

    private final class Peer extends Binder implements ServiceConnection, IBinder.DeathRecipient {
        final int user, backend;
        final Map<IBinder, SystemWindowAccess.Window> observedWindows = new HashMap<>();
        final long challenge = new SecureRandom().nextLong();
        long deadline;
        int uid, expectedPid = -1;
        volatile int pid = -1, enabled, remaining, sequence, inputMode;
        volatile boolean bound, closed, prompt, retired, confirmationPending;
        volatile IBinder worker, leaseToken;
        volatile TouchGuard.Session lease, authorized;
        SystemWindowAccess.Window leaseWindow;
        long credentialVersion, restoreRevision = -1, restoreSince, lastFailureAt, lastInputFailureAt;
        Runnable leaseExpiry;
        final Runnable healthy, connectionTimeout;
        boolean windowDelivered;
        long deliveredGeneration;
        SystemWindowAccess.Window lastWindow;
        Peer(int user, int backend) {
            this.user = user; this.backend = backend;
            healthy = () -> {
                if (!closed && pid != -1 && worker != null && worker.isBinderAlive()) retries.remove((long) backend << 32 | user);
            };
            connectionTimeout = () -> {
                if (!closed && pid == -1) {
                    android.util.Log.w("FingerprintPay", "Worker connection timed out: backend=" + backend + " user=" + user);
                    close();
                }
            };
        }

        void connect(IBinder binder) {
            if (closed || worker != null) return;
            try {
                deadline = SystemClock.elapsedRealtime() + 10000;
                worker = binder; binder.linkToDeath(this, 0);
                handler.postDelayed(connectionTimeout, 10000);
                Parcel data = Parcel.obtain();
                try {
                    data.writeInterfaceToken(RuntimeProtocol.WORKER); data.writeInt(RuntimeProtocol.VERSION);
                    data.writeInt(backend); data.writeInt(user); data.writeLong(challenge); data.writeStrongBinder(this);
                    if (!binder.transact(RuntimeProtocol.CONNECT, data, null, IBinder.FLAG_ONEWAY)) close();
                } finally { data.recycle(); }
            } catch (Exception failure) { close(); }
        }

        @Override public void onServiceConnected(ComponentName name, IBinder service) { handler.post(() -> connect(service)); }
        @Override public void onServiceDisconnected(ComponentName name) { handler.post(this::close); }
        @Override public void onBindingDied(ComponentName name) { handler.post(this::close); }
        @Override public void onNullBinding(ComponentName name) { handler.post(this::close); }
        @Override public void binderDied() { handler.post(this::close); }

        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code == RuntimeProtocol.WECHAT_NATIVE_CAPTURE || code == RuntimeProtocol.WECHAT_AUTOFILL)
                return captureWeChat(code, data, reply);
            return transactLocked(code, data, reply);
        }

        private synchronized boolean transactLocked(int code, Parcel data, Parcel reply) {
            if (closed || Binder.getCallingUid() != uid || data.dataSize() > 4096) return false;
            try {
                data.enforceInterface(RuntimeProtocol.BRIDGE);
                if (code == RuntimeProtocol.HELLO) {
                    long nonce = data.readLong(); int mask = data.readInt(); complete(data);
                    if (pid != -1 || nonce != challenge || (mask & ~PaymentApplications.MASK) != 0 || SystemClock.elapsedRealtime() >= deadline
                            || backend == RuntimeProtocol.ZYGISK && Binder.getCallingPid() != expectedPid)
                        throw new SecurityException("Worker handshake expired");
                    pid = Binder.getCallingPid(); enabled = mask;
                    handler.removeCallbacks(connectionTimeout);
                    handler.postDelayed(healthy, 60000);
                    handler.post(() -> { notifyState(); refreshObservation(); });
                } else {
                    if (pid != Binder.getCallingPid()) throw new SecurityException("Wrong runtime process");
                    switch (code) {
                        case RuntimeProtocol.STATUS: complete(data); writeStatus(reply); return true;
                        case RuntimeProtocol.LEGACY_PROMPT:
                            SystemWindowAccess.Window promptTarget = requireTarget(data.readStrongBinder(), data.readLong()); complete(data);
                            reply.writeNoException(); reply.writeInt(biometric != null && biometric.supportsLegacyPrompt(promptTarget.packageName) ? 1 : 0); return true;
                        case RuntimeProtocol.ENABLED:
                            int nextEnabled = data.readInt(); complete(data);
                            if ((nextEnabled & ~PaymentApplications.MASK) != 0) throw new SecurityException("Invalid target mask");
                            enabled = nextEnabled; handler.post(SystemBootstrap.this::refreshObservation); break;
                        case RuntimeProtocol.AUTHENTICATE:
                            if (backends != backend || biometric == null) throw new IllegalStateException("Biometric runtime unavailable");
                            long operation = data.readLong(); String title = data.readString(); int presentation = data.readInt(); IBinder callback = data.readStrongBinder(); complete(data);
                            if (callback == null) throw new SecurityException("Authentication callback required");
                            if (presentation < RuntimeProtocol.PROMPT_DIALOG || presentation > RuntimeProtocol.PROMPT_UNDER_DISPLAY
                                    || lease == null && presentation != RuntimeProtocol.PROMPT_SYSTEM)
                                throw new SecurityException("Invalid authentication presentation");
                            long caller = Binder.clearCallingIdentity();
                            TouchGuard.Session requestedLease = lease;
                            authorized = null; remaining = 0; confirmationPending = false; restoreRevision = -1;
                            try {
                                if (requestedLease != null) {
                                    if (leaseWindow == null || !guard.valid(requestedLease)) throw new SecurityException("Payment lease expired");
                                    windows.requireUnobscured(leaseWindow);
                                    synchronized (attemptedWindows) {
                                        if (attemptedWindows.containsKey(leaseWindow.token) || attemptedWindows.size() >= 64)
                                            throw new SecurityException("Payment flow already attempted");
                                        attemptedWindows.put(leaseWindow.token, leaseWindow);
                                    }
                                    guard.suspend(requestedLease, biometric.presentation(presentation) != RuntimeProtocol.PROMPT_SYSTEM); prompt = true;
                                }
                                biometric.authenticate(worker, user, operation, title, presentation, leaseWindow == null ? 0 : leaseWindow.displayId,
                                        leaseWindow != null ? leaseWindow.packageName : topActivityPackage(), new SystemBiometric.Result() {
                                    public void completed(boolean success, int error) {
                                        guard.sensorRegion(requestedLease, null, 0);
                                        handler.post(() -> completeAuthentication(callback, requestedLease, success, error, SystemClock.elapsedRealtime() + 2000));
                                    }
                                    public void promptBounds(Rect bounds) { guard.promptBounds(requestedLease, bounds); }
                                });
                            }
                            finally { Binder.restoreCallingIdentity(caller); }
                            break;
                        case RuntimeProtocol.CANCEL_AUTH:
                            complete(data);
                            authorized = null; remaining = 0; confirmationPending = false;
                            if (lease != null) guard.cancel();
                            if (biometric != null) biometric.cancel(worker); break;
                        case RuntimeProtocol.CONNECT_USER:
                            int requestedUser = data.readInt(); complete(data);
                            if (backend != RuntimeProtocol.ZYGISK || user != 0 || requestedUser < 0 || requestedUser > 21474)
                                throw new SecurityException("Runtime supervisor required");
                            BiometricUserResolver.credentialOwner(windows.context(), requestedUser);
                            handler.post(() -> ensurePeer(requestedUser, backend)); break;
                        case RuntimeProtocol.CAPTURE:
                            IBinder captureToken = data.readStrongBinder();
                            long captureGeneration = data.readLong();
                            SystemWindowAccess.Window captured;
                            try { captured = requireTarget(captureToken, captureGeneration); }
                            catch (SecurityException | IllegalStateException changed) {
                                android.util.Log.w("FingerprintPay", "FP320-CAP-TARGET_REJECTED");
                                throw changed;
                            }
                            int format = data.readInt();
                            if (format < 0 || format > 1 || format == 0 && ViewDebugChannel.supportedFormat() != ViewDebugChannel.Format.ENCODED)
                                throw new SecurityException("Unsupported capture format");
                            WindowEvents captureEvents = events;
                            if (captureEvents == null) throw new IllegalStateException("Window observation stopped");
                            long captureRevision = captureEvents.captureRevision();
                            ViewDebugChannel.CaptureWindow currentWindow = captureFence(captureEvents, captureRevision, captureGeneration);
                            try (ParcelFileDescriptor destination = ParcelFileDescriptor.CREATOR.createFromParcel(data)) {
                                complete(data);
                                long identity = Binder.clearCallingIdentity();
                                try {
                                    int size = windows.capture(captured, allowed(), channel,
                                            ViewDebugChannel.Format.values()[format], destination, currentWindow, capturePrompt(captured));
                                    if (!currentWindow.isCurrent()) {
                                        android.util.Log.w("FingerprintPay", "FP320-CAP-REVISION_CHANGED app=" + captured.packageName
                                                + " cause=" + currentWindow.invalidReason());
                                        throw new IllegalStateException("Window changed during capture");
                                    }
                                    reply.writeNoException(); reply.writeInt(size); return true;
                                } finally { Binder.restoreCallingIdentity(identity); }
                            }
                        case RuntimeProtocol.PROTECT:
                            IBinder protectedToken = data.readStrongBinder(); long protectionGeneration = data.readLong();
                            SystemWindowAccess.Window protectedWindow = requireTarget(protectedToken, protectionGeneration);
                            Rect keyboard = Rect.CREATOR.createFromParcel(data); long until = data.readLong(); int volume = data.readInt();
                            long nextVersion = data.readLong(); complete(data);
                            if (nextVersion <= 0) throw new SecurityException("Credential version required");
                            windows.requireUnobscured(protectedWindow);
                            if (input == null || lease != null) throw new IllegalStateException("Input protection unavailable");
                            if (filter == null) filter = InputFilterChain.attach(guard, work -> handler.post(work));
                            if (!filter.attached()) throw new IllegalStateException("Input protection unavailable");
                            credentialVersion = nextVersion;
                            lease = guard.arm(worker, protectedWindow.token, protectedWindow.frame(), keyboard, protectedWindow.displayId,
                                    events.revision(), until, protectedWindow.protectTouch, volume);
                            filterLease = lease; leaseWindow = protectedWindow;
                            long visualCaller = Binder.clearCallingIdentity();
                            try { if (usesPaymentDim()) dimmer.show(lease, protectedWindow, windows.dimTarget(protectedWindow), until, worker); }
                            finally { Binder.restoreCallingIdentity(visualCaller); }
                            if (!guard.valid(lease)) throw new SecurityException("Dim lease changed");
                            if (!protectedWindow.sameTarget(requireTarget(protectedToken, protectionGeneration)))
                                throw new SecurityException("Protected window changed");
                            TouchGuard.Session expiring = lease;
                            leaseExpiry = () -> guard.cancel(expiring);
                            handler.postDelayed(leaseExpiry, Math.max(0, until - SystemClock.elapsedRealtime()));
                            if (closed || backends != backend) { guard.cancel(lease); throw new SecurityException("Runtime changed"); }
                            leaseToken = new Binder(); reply.writeNoException(); reply.writeStrongBinder(leaseToken); return true;
                        case RuntimeProtocol.BEGIN_INPUT:
                            if (leaseToken == null || !leaseToken.equals(data.readStrongBinder()) || lease == null
                                    || authorized != lease || remaining != 0 || !guard.valid(lease) || leaseWindow == null || (usesPaymentDim() && !dimmer.inputReady(lease))) throw new SecurityException("Fingerprint authorization required");
                            int count = data.readInt(); long version = data.readLong(); int mode = data.readInt(), confirm = data.readInt();
                            if (confirm < 0 || confirm > 1) throw new SecurityException("Invalid confirmation plan");
                            Rect confirmBounds = confirm == 1 ? Rect.CREATOR.createFromParcel(data) : null; complete(data);
                            if (count < 1 || count > 256 || version != credentialVersion || mode < 0 || mode > 1
                                    || confirm == 1 && mode != 1
                                    || mode == 1 && !AlipayWindow.matches(leaseWindow.packageName, leaseWindow.activity)) throw new SecurityException("Input plan changed");
                            long inputLifetime = guard.beginInput(lease);
                            if (confirmBounds != null) guard.allowConfirmation(lease, confirmBounds);
                            if (leaseExpiry != null) { handler.removeCallbacks(leaseExpiry); handler.postDelayed(leaseExpiry, inputLifetime); }
                            remaining = count; sequence = 0; inputMode = mode; confirmationPending = confirm == 1; authorized = null; break;
                        case RuntimeProtocol.END_EPISODE:
                            SystemWindowAccess.Window ended = requireTarget(data.readStrongBinder(), data.readLong()); complete(data);
                            if (lease != null || remaining != 0 || biometric != null && biometric.authenticating(worker))
                                throw new SecurityException("Payment authorization still active");
                            dimmer.flowEnded(ended);
                            attemptedWindows.remove(ended.token); break;
                        case RuntimeProtocol.TAP:
                        case RuntimeProtocol.CHARACTER:
                            if (leaseToken == null || !leaseToken.equals(data.readStrongBinder()) || lease == null || remaining <= 0 || leaseWindow == null || (usesPaymentDim() && !dimmer.inputReady(lease))
                                    || data.readInt() != sequence || inputMode != (code == RuntimeProtocol.CHARACTER ? 1 : 0)) throw new SecurityException("Input lease unavailable");
                            float x = 0, y = 0; int keyCode = 0, metaState = 0;
                            if (code == RuntimeProtocol.CHARACTER) {
                                keyCode = data.readInt(); metaState = data.readInt();
                                if (!PrintableKey.accepts(keyCode, metaState)) throw new SecurityException("Printable input required");
                            } else { x = data.readFloat(); y = data.readFloat(); }
                            complete(data);
                            SystemWindowAccess.Window current = target;
                            if (backends != backend || current == null || current.uid / 100000 != user || !leaseWindow.sameTarget(current)) throw new SecurityException("Input target changed");
                            remaining--; sequence++;
                            boolean sent = code == RuntimeProtocol.CHARACTER
                                    ? input.character(windows, current, allowed(), guard, lease, keyCode, metaState)
                                    : input.tap(windows, current, allowed(), guard, lease, x, y);
                            if (!sent) android.util.Log.w("FingerprintPay", "Input rejected: " + input.failure());
                            if (sent && remaining == 0 && !confirmationPending) dimmer.completed(lease);
                            if (!sent || remaining == 0 && !confirmationPending) guard.cancel();
                            reply.writeNoException(); reply.writeInt(sent ? 1 : 0); return true;
                        case RuntimeProtocol.CONFIRM:
                            if (leaseToken == null || !leaseToken.equals(data.readStrongBinder()) || lease == null
                                    || !confirmationPending || remaining != 0 || inputMode != 1 || leaseWindow == null
                                    || data.readInt() != sequence || !guard.valid(lease)) throw new SecurityException("Confirmation unavailable");
                            complete(data);
                            SystemWindowAccess.Window confirmed = target;
                            if (backends != backend || confirmed == null || confirmed.uid / 100000 != user
                                    || !leaseWindow.sameTarget(confirmed)) throw new SecurityException("Confirmation target changed");
                            confirmationPending = false; sequence++;
                            boolean confirmedInput = input.confirm(windows, confirmed, allowed(), guard, lease);
                            guard.cancel();
                            reply.writeNoException(); reply.writeInt(confirmedInput ? 1 : 0); return true;
                        case RuntimeProtocol.RELEASE: complete(data); prompt = false;
                            if (leaseExpiry != null) handler.removeCallbacks(leaseExpiry); leaseExpiry = null;
                            if (lease != null) guard.cancel(); leaseWindow = null; lease = null; authorized = null; leaseToken = null; remaining = 0; confirmationPending = false; break;
                        default: return false;
                    }
                }
                if (data.dataAvail() != 0) throw new SecurityException("Unexpected runtime arguments");
                if (reply != null) reply.writeNoException();
                return true;
            } catch (Throwable failure) {
                long now = SystemClock.elapsedRealtime();
                boolean inputOperation = code == RuntimeProtocol.TAP || code == RuntimeProtocol.CHARACTER
                        || code == RuntimeProtocol.BEGIN_INPUT || code == RuntimeProtocol.CONFIRM;
                if (inputOperation ? now - lastInputFailureAt >= 2000 : now - lastFailureAt >= 2000) {
                    if (inputOperation) lastInputFailureAt = now; else lastFailureAt = now;
                    reportUnavailable("operation-" + code, failure);
                }
                if (code == RuntimeProtocol.PROTECT) {
                    if (lease != null) guard.cancel(lease);
                    else if (filterLease == null && filter != null) {
                        InputFilterChain previous = filter; filter = null; previous.close();
                    }
                }
                if (reply != null) reply.writeException(new IllegalStateException("System runtime request rejected"));
                return true;
            }
        }

        private boolean captureWeChat(int code, Parcel data, Parcel reply) {
            boolean nativePath = code == RuntimeProtocol.WECHAT_NATIVE_CAPTURE;
            ParcelFileDescriptor destination = null;
            try {
                if (Binder.getCallingUid() != uid || data.dataSize() > 4096) return false;
                data.enforceInterface(RuntimeProtocol.BRIDGE);
                IBinder token = data.readStrongBinder();
                long generation = data.readLong();
                SystemWindowAccess.Window window;
                WindowEvents observed;
                long revision;
                Set<String> packages;
                int format = -1;
                synchronized (this) {
                    if (closed || Binder.getCallingPid() != pid || backend != RuntimeProtocol.ZYGISK)
                        throw new SecurityException("Parallel capture peer unavailable");
                    window = requireTarget(token, generation);
                    if (window.displayId != 0 || !WeChatParallelCapture.supports(windows.context(), window.packageName,
                            window.activity, window.uid)) throw new SecurityException("Parallel capture target unavailable");
                    observed = events;
                    if (observed == null || observed.isClosed()) throw new IllegalStateException("Observation stopped");
                    revision = observed.captureRevision();
                    packages = allowed();
                    if (nativePath) {
                        format = data.readInt();
                        if (format < 0 || format > 1 || format == 0 && ViewDebugChannel.supportedFormat() != ViewDebugChannel.Format.ENCODED)
                            throw new SecurityException("Unsupported capture format");
                        destination = ParcelFileDescriptor.CREATOR.createFromParcel(data);
                    }
                    complete(data);
                }
                // Both host requests may wait independently. Revalidate the shared state before replying.
                ViewDebugChannel.CaptureWindow current = captureFence(observed, revision, generation);
                IBinder ownPrompt = capturePrompt(window);
                int size = 0;
                android.os.Bundle structure = null;
                if (nativePath) {
                    long identity = Binder.clearCallingIdentity();
                    try {
                        size = windows.capture(window, packages, channel, ViewDebugChannel.Format.values()[format],
                                destination, current, ownPrompt);
                    } finally { Binder.restoreCallingIdentity(identity); }
                } else {
                    windows.requireUnobscured(window, ownPrompt);
                    structure = WeChatAutofill.capture(windows, window);
                    windows.requireUnobscured(window, ownPrompt);
                }
                synchronized (this) {
                    if (!current.isCurrent()) {
                        android.util.Log.i("FingerprintPay", "FP320-CAP-DISCARDED path="
                                + (nativePath ? "NATIVE" : "AUTOFILL") + " cause=" + current.invalidReason());
                        throw new IllegalStateException("Window changed during parallel capture");
                    }
                    if (closed || requireTarget(token, generation) != window)
                        throw new IllegalStateException("Window changed during parallel capture");
                }
                reply.writeNoException();
                if (nativePath) reply.writeInt(size);
                else reply.writeBundle(structure);
                return true;
            } catch (Exception unavailable) {
                if (reply != null) reply.writeException(new IllegalStateException("Parallel capture unavailable"));
                return true;
            } finally {
                if (destination != null) try { destination.close(); } catch (java.io.IOException ignored) { }
            }
        }

        private IBinder capturePrompt(SystemWindowAccess.Window window) {
            TouchGuard.Session currentLease = lease;
            return prompt && currentLease != null && window.sameTarget(leaseWindow) && guard.valid(currentLease)
                    && biometric != null ? biometric.promptWindow(worker) : null;
        }

        private boolean usesPaymentDim() { return leaseWindow != null && leaseWindow.protectTouch && PACKAGES[0].equals(leaseWindow.packageName); }

        // Android 11 only accepts a result whose opPackageName equals the top activity; without a payment
        // lease (enrollment/save) resolve it from the same source the framework guard reads so the match holds.
        private String topActivityPackage() {
            if (android.os.Build.VERSION.SDK_INT != android.os.Build.VERSION_CODES.R) return "android";
            try {
                Object atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
                java.util.List<?> tasks = (java.util.List<?>) Reflection.call(atm, "getTasks", new Class<?>[]{int.class}, 1);
                if (tasks == null || tasks.isEmpty()) return "android";
                android.content.ComponentName top = (android.content.ComponentName) Reflection.field(tasks.get(0), "topActivity");
                return top == null ? "android" : top.getPackageName();
            } catch (ReflectiveOperationException | RuntimeException unavailable) { return "android"; }
        }

        void completeAuthentication(IBinder callback, TouchGuard.Session expected, boolean success, int error, long until) {
            if (expected == null) { authResult(callback, success, error); return; }
            try {
                SystemWindowAccess.Window current = target;
                if (!success || closed || backends != backend || expected != lease || !guard.valid(expected) || current == null
                        || SystemClock.elapsedRealtime() >= until)
                    throw new IllegalStateException("Authorization expired");
                if (usesPaymentDim()) dimmer.authorize(expected);
                if (!current.sameTarget(windows.focused(allowed())) || windows.biometricPromptPresent(current.displayId)) {
                    if (SystemClock.elapsedRealtime() < until && biometric.ownsPrompt(worker)
                            && (windows.biometricPromptFocused() || current.sameTarget(windows.focused(allowed()))
                                || targetAwaitingFocus(current))) {
                        handler.postDelayed(() -> completeAuthentication(callback, expected, true, 0, until), 50); return;
                    }
                    throw new IllegalStateException("Payment window left");
                }
                if (windows.fingerprintOverlayPresent(current.displayId)) {
                    if (SystemClock.elapsedRealtime() >= until) throw new IllegalStateException("Fingerprint overlay remained visible");
                    handler.postDelayed(() -> completeAuthentication(callback, expected, true, 0, until), 50); return;
                }
                long captureRevision = events.captureRevision();
                long revision = events.revision(), now = SystemClock.elapsedRealtime();
                if (restoreRevision != revision) { restoreRevision = revision; restoreSince = now; }
                if (now - restoreSince < 100) {
                    if (now >= until) throw new IllegalStateException("Window restoration expired");
                    handler.postDelayed(() -> completeAuthentication(callback, expected, true, 0, until), 50); return;
                }
                guard.resume(expected, revision); processedCaptureRevision = captureRevision; prompt = false; authorized = expected;
                authResult(callback, true, 0);
            } catch (Exception failure) {
                if (success) reportUnavailable("authentication-restoration", failure);
                prompt = false; guard.cancel(expected); authResult(callback, false, error == 0 ? 5 : error);
            }
        }

        Set<String> allowed() {
            Set<String> result = new HashSet<>();
            for (int i = 0; i < PACKAGES.length; i++) if ((enabled & 1 << i) != 0) result.add(PACKAGES[i]);
            return result;
        }

        SystemWindowAccess.Window requireTarget(IBinder token, long generation) throws Exception {
            SystemWindowAccess.Window current = target;
            if (backends != backend || current == null || current.uid / 100000 != user || !current.token.equals(token)
                    || targetRevision != generation || !current.sameTarget(windows.focused(allowed())))
                throw new SecurityException("Runtime window changed");
            return current;
        }

        void notifyState() { send(RuntimeProtocol.STATE, data -> { data.writeInt(state); data.writeInt(biometric != null ? 1 : 0); }); }
        void notifyWindow(SystemWindowAccess.Window window) {
            if (closed || pid == -1 || worker == null) return;
            if (window != null && !allowed().contains(window.packageName)) window = null;
            try {
                for (SystemWindowAccess.Window old : new ArrayList<>(observedWindows.values())) if (!windows.registered(old)) {
                    observedWindows.remove(old.token);
                    send(RuntimeProtocol.WINDOW_CLOSED, data -> data.writeStrongBinder(old.token));
                }
            } catch (ReflectiveOperationException unavailable) { close(); return; }
            if (window != null && !observedWindows.containsKey(window.token)) {
                if (observedWindows.size() >= 16) window = null;
                else observedWindows.put(window.token, window);
            }
            long generation = targetRevision;
            if (windowDelivered && (window == null ? lastWindow == null : deliveredGeneration == generation
                    && window.sameTarget(lastWindow) && window.activity.equals(lastWindow.activity))) return;
            windowDelivered = true; deliveredGeneration = generation; lastWindow = window;
            SystemWindowAccess.Window value = window;
            send(RuntimeProtocol.WINDOW, data -> {
                data.writeLong(generation); data.writeInt(ViewDebugChannel.supportedFormat().ordinal());
                data.writeInt(value == null ? 0 : 1);
                if (value != null) {
                    data.writeString(value.packageName); data.writeString(value.activity); data.writeInt(value.uid);
                    data.writeInt(value.displayId); data.writeInt(value.taskId); data.writeStrongBinder(value.token); value.frame().writeToParcel(data, 0);
                }
            });
        }
        void authResult(IBinder callback, boolean success, int error) {
            if (callback == null) return;
            success = success && !closed && backends == backend;
            Parcel data = Parcel.obtain();
            try { data.writeInterfaceToken(RuntimeProtocol.WORKER); data.writeInt(success ? 1 : 0); data.writeInt(error);
                callback.transact(RuntimeProtocol.AUTH_RESULT, data, null, IBinder.FLAG_ONEWAY);
            } catch (Exception ignored) { } finally { data.recycle(); }
        }
        void send(int code, Writer writer) {
            if (closed || pid == -1 || worker == null) return;
            Parcel data = Parcel.obtain();
            try { data.writeInterfaceToken(RuntimeProtocol.WORKER); data.writeStrongBinder(this); writer.write(data);
                if (!worker.transact(code, data, null, IBinder.FLAG_ONEWAY)) close(); }
            catch (Exception failure) { close(); } finally { data.recycle(); }
        }
        void close() {
            if (android.os.Looper.myLooper() != handler.getLooper()) { handler.post(this::close); return; }
            if (closed) return;
            closed = true;
            if (worker != null) {
                Parcel notice = Parcel.obtain();
                try { notice.writeInterfaceToken(RuntimeProtocol.WORKER); notice.writeStrongBinder(this);
                    worker.transact(RuntimeProtocol.DISCONNECTED, notice, null, IBinder.FLAG_ONEWAY);
                } catch (Exception ignored) { } finally { notice.recycle(); }
            }
            handler.removeCallbacks(healthy);
            handler.removeCallbacks(connectionTimeout);
            if (leaseExpiry != null) handler.removeCallbacks(leaseExpiry); leaseExpiry = null;
            if (dimmer != null) dimmer.ownerClosed(worker);
            if (lease != null && guard != null) guard.cancel();
            if (worker != null) {
                if (biometric != null) biometric.cancel(worker);
                try { worker.unlinkToDeath(this, 0); } catch (RuntimeException ignored) { }
            }
            if (bound) try { windows.context().unbindService(this); } catch (RuntimeException ignored) { }
            long key = (long) backend << 32 | user;
            if (peers.get(key) == this) peers.remove(key);
            handler.post(SystemBootstrap.this::refreshObservation);
            if (!retired && state != RuntimeProtocol.FAILED && (backends & backend) != 0) {
                RetryBackoff retry = retries.get(key);
                if (retry == null) { retry = new RetryBackoff(); retries.put(key, retry); }
                scheduleReconnect(user, backend, retry.failed(SystemClock.elapsedRealtime()));
            } else {
                Runnable pending = reconnects.remove(key);
                if (pending != null) handler.removeCallbacks(pending);
            }
        }
    }
    private static void complete(Parcel data) {
        if (data.dataAvail() != 0) throw new SecurityException("Unexpected runtime arguments");
    }
    private interface Writer { void write(Parcel data); }
}
