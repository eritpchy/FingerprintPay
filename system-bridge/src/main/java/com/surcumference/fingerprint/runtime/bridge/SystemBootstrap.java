package com.surcumference.fingerprint.runtime.bridge;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Rect;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Binder;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.OperationCanceledException;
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
import java.util.concurrent.atomic.AtomicReference;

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
    private boolean workerReceiverRegistered;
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
        handler.post(() -> addBackend(mode));
        return true;
    }

    private int activeBackend() {
        return (backends & RuntimeProtocol.ZYGISK) != 0 ? RuntimeProtocol.ZYGISK : RuntimeProtocol.XPOSED;
    }

    private void addBackend(int mode) {
        if ((backends & mode) != 0) return;
        backends |= mode;
        if (state == RuntimeProtocol.STARTING || state == RuntimeProtocol.FAILED) return;
        if (mode == RuntimeProtocol.XPOSED) {
            try { ensurePeer(currentUser(), mode); }
            catch (ReflectiveOperationException unavailable) { reportUnavailable("current-user", unavailable); }
            return;
        }
        if (dimmer != null) dimmer.close();
        if (guard != null) guard.cancel();
        target = null;
        targetRevision++;
        for (Peer peer : new ArrayList<>(peers.values())) {
            if (biometric != null && peer.worker != null) biometric.cancel(peer.worker);
            peer.notifyState();
        }
        registerWorkers();
        ensurePeer(0, mode);
        refreshObservation();
    }

    private int currentUser() throws ReflectiveOperationException {
        return (Integer) Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null);
    }

    private void initialize() {
        try {
            android.util.Log.i("FingerprintPay", "FP-CAPTURE-BUILD " + CapturePolicy.buildMode());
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
            guard = new TouchGuard(this::paymentWindowRevision, this::windowRevision,
                    ended -> handler.post(() -> protectionEnded(ended)));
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
            setState(capabilityCode == null ? RuntimeProtocol.ACTIVE : RuntimeProtocol.UNSUPPORTED, capabilityCode);
            registerLifecycle();
            if ((backends & RuntimeProtocol.ZYGISK) != 0) registerWorkers();
            if ((backends & RuntimeProtocol.ZYGISK) != 0) ensurePeer(0, RuntimeProtocol.ZYGISK);
            if ((backends & RuntimeProtocol.XPOSED) != 0) ensurePeer(currentUser(), RuntimeProtocol.XPOSED);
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
        android.content.IntentFilter updates = new android.content.IntentFilter(Intent.ACTION_PACKAGE_REPLACED);
        updates.addDataScheme("package");
        registerLifecycleReceiver(receiver, updates);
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
        if (workerReceiverRegistered) return;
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
        workerReceiverRegistered = true;
    }

    private void changed() {
        if (windows == null || events == null || state == RuntimeProtocol.FAILED) return;
        try {
            java.util.List<SystemWindowAccess.Window> attempted;
            synchronized (attemptedWindows) { attempted = new ArrayList<>(attemptedWindows.values()); }
            for (SystemWindowAccess.Window old : attempted) {
                if (!windows.attemptEnded(old)) continue;
                synchronized (attemptedWindows) {
                    if (attemptedWindows.get(old.token) != old) continue;
                    attemptedWindows.remove(old.token);
                }
                android.util.Log.d("FingerprintPay", "FP320-WINDOW-ATTEMPT_ENDED app=" + old.packageName);
            }
            SystemWindowAccess.Window next = windows.paymentWindow(TARGETS);
            SystemWindowAccess.Window previous = target;
            for (Peer peer : peers.values()) if (biometric != null) {
                if (peer.lease != null && peer.leaseWindow != null) {
                    long sensorRevision = events.revision();
                    Rect sensor = biometric.sensorBounds(peer.worker);
                    guard.sensorRegion(peer.lease, windows.fingerprintRegion(peer.leaseWindow.displayId, sensor), sensorRevision);
                }
                boolean ownsPrompt = biometric.ownsPrompt(peer.worker);
                if (ownsPrompt && (next == null || previous != null && previous.sameTarget(next))
                        && windows.biometricPromptFocused()
                        && (peer.leaseWindow == null || windows.activityUnchanged(peer.leaseWindow))) {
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
            if (next != null) synchronized (attemptedWindows) {
                if (next.resumedAfter(attemptedWindows.get(next.token))) {
                    attemptedWindows.remove(next.token);
                    android.util.Log.d("FingerprintPay", "FP320-WINDOW-ATTEMPT_RESUMED app=" + next.packageName);
                }
            }
            if (dimmer != null) dimmer.windowChanged(next);
            if (previous == null ? next != null : !previous.sameTarget(next)) targetRevision++;
            target = next;
            if (previous != null && !previous.sameTarget(next)) {
                guard.cancel();
            }
            if (next != null) ensurePeer(next.uid / 100000, activeBackend());
            for (Peer peer : new ArrayList<>(peers.values())) peer.notifyWindow(next != null && next.uid / 100000 == peer.user ? next : null);
        } catch (Throwable failure) { fail("FP-WINDOW-READ", failure); }
    }

    private boolean targetAwaitingFocus(SystemWindowAccess.Window window) throws ReflectiveOperationException {
        boolean waiting = window != null && windows.focusMissing() && windows.activityUnchanged(window);
        if (waiting && android.util.Log.isLoggable("FingerprintPay", android.util.Log.DEBUG))
            android.util.Log.d("FingerprintPay", "authentication-window focus gap retained");
        return waiting;
    }

    private long windowRevision() {
        WindowEvents current = events;
        return current == null ? -1 : current.revision();
    }

    private long paymentWindowRevision() {
        WindowEvents current = events;
        return current == null ? -1 : current.targetRevision();
    }

    private void refreshObservation() {
        if (windows == null || state == RuntimeProtocol.FAILED) return;
        try {
            Map<Integer, Set<String>> enabled = new HashMap<>();
            for (Peer peer : peers.values()) if (state == RuntimeProtocol.ACTIVE && !peer.closed
                    && peer.pid != -1 && activeBackend() == peer.backend && peer.enabled != 0) {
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

    private int stateFor(int backend) {
        return backend == activeBackend() ? state : RuntimeProtocol.CONFLICT;
    }

    private synchronized void writeStatus(Parcel reply, int backend) {
        boolean active = backend == activeBackend();
        reply.writeNoException();
        reply.writeInt(stateFor(backend));
        reply.writeInt(active && biometric != null ? 1 : 0);
        reply.writeString(active ? diagnosticCode : "FP-ZYGISK-PRIORITY");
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
        int editableBackspaces;
        Rect backspaceBounds;
        volatile boolean bound, closed, prompt, retired, confirmationPending;
        volatile IBinder worker, leaseToken;
        volatile TouchGuard.Session lease, authorized;
        SystemWindowAccess.Window leaseWindow;
        long credentialVersion, restoreRevision = -1, restoreSince, lastFailureAt, lastInputFailureAt;
        private long authorizedLayoutRevision;
        Runnable leaseExpiry;
        final Runnable healthy, connectionTimeout;
        boolean windowDelivered;
        long deliveredGeneration;
        SystemWindowAccess.Window lastWindow;
        final AtomicReference<WeChatAutofill.Capture> autofillCapture = new AtomicReference<>();
        private final Map<CancellationSignal, Long> activeCaptures = new HashMap<>();
        private long canceledThrough;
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
            if (code == RuntimeProtocol.CANCEL_CAPTURE_RACE) {
                if (closed || pid < 0 || Binder.getCallingUid() != uid || data.dataSize() > 4096) return false;
                data.enforceInterface(RuntimeProtocol.BRIDGE);
                // Oneway calls have no caller PID, so bind cancellation to the established peer.
                if (data.readLong() != challenge) return false;
                long race = data.readLong();
                complete(data);
                if (race > 0) cancelCaptureRaces(race);
                return true;
            }
            if (code == RuntimeProtocol.PARALLEL_NATIVE_CAPTURE || code == RuntimeProtocol.WECHAT_AUTOFILL
                    || code == RuntimeProtocol.ACCESSIBILITY_CAPTURE || code == RuntimeProtocol.CACHED_CAPTURE)
                return captureParallel(code, data, reply);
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
                    handler.post(() -> {
                        notifyState();
                        if (activeBackend() == backend) refreshObservation();
                    });
                } else {
                    if (pid != Binder.getCallingPid()) throw new SecurityException("Wrong runtime process");
                    switch (code) {
                        case RuntimeProtocol.STATUS: complete(data); writeStatus(reply, backend); return true;
                        case RuntimeProtocol.LEGACY_PROMPT:
                            SystemWindowAccess.Window promptTarget = requireTarget(data.readStrongBinder(), data.readLong()); complete(data);
                            reply.writeNoException(); reply.writeInt(biometric != null && biometric.supportsLegacyPrompt(promptTarget.packageName) ? 1 : 0); return true;
                        case RuntimeProtocol.ENABLED:
                            int nextEnabled = data.readInt(); complete(data);
                            if ((nextEnabled & ~PaymentApplications.MASK) != 0) throw new SecurityException("Invalid target mask");
                            enabled = nextEnabled;
                            if (activeBackend() == backend) handler.post(SystemBootstrap.this::refreshObservation);
                            break;
                        case RuntimeProtocol.AUTHENTICATE:
                            if (activeBackend() != backend || biometric == null) throw new IllegalStateException("Biometric runtime unavailable");
                            long operation = data.readLong(); String title = data.readString(); int presentation = data.readInt(); IBinder callback = data.readStrongBinder(); complete(data);
                            if (callback == null) throw new SecurityException("Authentication callback required");
                            if (presentation < RuntimeProtocol.PROMPT_DIALOG || presentation > RuntimeProtocol.PROMPT_UNDER_DISPLAY
                                    || lease == null && presentation != RuntimeProtocol.PROMPT_SYSTEM)
                                throw new SecurityException("Invalid authentication presentation");
                            long caller = Binder.clearCallingIdentity();
                            TouchGuard.Session requestedLease = lease;
                            boolean systemPresentation = biometric.presentation(presentation) == RuntimeProtocol.PROMPT_SYSTEM;
                            boolean checkSystemDim = systemPresentation && android.os.Build.VERSION.SDK_INT >= 36;
                            authorized = null; remaining = 0; confirmationPending = false; restoreRevision = -1;
                            try {
                                if (requestedLease != null) {
                                    if (leaseWindow == null || !guard.valid(requestedLease)) throw new SecurityException("Payment lease expired");
                                    synchronized (attemptedWindows) {
                                        if (attemptedWindows.containsKey(leaseWindow.token) || attemptedWindows.size() >= 64)
                                            throw new SecurityException("Payment flow already attempted");
                                        attemptedWindows.put(leaseWindow.token, leaseWindow);
                                    }
                                    guard.suspend(requestedLease, !systemPresentation); prompt = true;
                                }
                                biometric.authenticate(worker, user, operation, title, presentation, leaseWindow == null ? 0 : leaseWindow.displayId,
                                        leaseWindow != null ? leaseWindow.packageName : topActivityPackage(), new SystemBiometric.Result() {
                                    public void completed(boolean success, int error) {
                                        guard.sensorRegion(requestedLease, null, 0);
                                        handler.post(() -> completeAuthentication(callback, requestedLease, success, error,
                                                SystemClock.elapsedRealtime() + 2000, checkSystemDim));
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
                            if (!CapturePolicy.nativeEnabled(captured.packageName))
                                throw new SecurityException("Native capture disabled");
                            int format = data.readInt();
                            if (format < 0 || format > 1 || format == 0 && ViewDebugChannel.supportedFormat() != ViewDebugChannel.Format.ENCODED)
                                throw new SecurityException("Unsupported capture format");
                            try (ParcelFileDescriptor destination = ParcelFileDescriptor.CREATOR.createFromParcel(data)) {
                                complete(data);
                                long identity = Binder.clearCallingIdentity();
                                try {
                                    int size = windows.capture(captured, channel,
                                            ViewDebugChannel.Format.values()[format], destination);
                                    validateCapturedTarget(captured, captureGeneration);
                                    reply.writeNoException(); reply.writeInt(size); return true;
                                } finally { Binder.restoreCallingIdentity(identity); }
                            }
                        case RuntimeProtocol.PROTECT:
                            IBinder protectedToken = data.readStrongBinder(); long protectionGeneration = data.readLong();
                            SystemWindowAccess.Window protectedWindow = requireTarget(protectedToken, protectionGeneration);
                            Rect keyboard = Rect.CREATOR.createFromParcel(data); long until = data.readLong(); int volume = data.readInt();
                            long nextVersion = data.readLong(); complete(data);
                            if (nextVersion <= 0) throw new SecurityException("Credential version required");
                            if (input == null || lease != null) throw new IllegalStateException("Input protection unavailable");
                            if (filter == null) filter = InputFilterChain.attach(guard, work -> handler.post(work));
                            if (!filter.attached()) throw new IllegalStateException("Input protection unavailable");
                            credentialVersion = nextVersion;
                            lease = guard.arm(worker, protectedWindow.token, protectedWindow.frame(), keyboard, protectedWindow.displayId,
                                    paymentWindowRevision(), until, protectedWindow.protectTouch, volume);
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
                            if (closed || activeBackend() != backend) { guard.cancel(lease); throw new SecurityException("Runtime changed"); }
                            leaseToken = new Binder(); reply.writeNoException(); reply.writeStrongBinder(leaseToken); return true;
                        case RuntimeProtocol.BEGIN_INPUT:
                            IBinder inputToken = data.readStrongBinder();
                            if (leaseToken == null || !leaseToken.equals(inputToken) || lease == null || leaseWindow == null)
                                throw new SecurityException("Input lease missing");
                            if (authorized != lease || remaining != 0)
                                throw new SecurityException("Input authorization missing");
                            if (!guard.valid(lease) || !leaseWindow.sameTarget(windows.focused(allowed())))
                                throw new SecurityException("Input payment window changed");
                            if (usesPaymentDim() && !dimmer.inputReady(lease))
                                throw new SecurityException("Input dim protection unavailable");
                            int count = data.readInt(); long version = data.readLong(); int mode = data.readInt(), confirm = data.readInt();
                            if (confirm < 0 || confirm > 1) throw new SecurityException("Invalid confirmation plan");
                            Rect confirmBounds = confirm == 1 ? Rect.CREATOR.createFromParcel(data) : null;
                            Rect refreshedKeyboard = data.dataAvail() >= 4 * Integer.BYTES ? Rect.CREATOR.createFromParcel(data) : null;
                            int clears = 0;
                            Rect backspace = null;
                            if (data.dataAvail() == 5 * Integer.BYTES) {
                                clears = data.readInt();
                                backspace = Rect.CREATOR.createFromParcel(data);
                                if (mode != 1 || clears < 1 || clears >= count || clears > 64 || refreshedKeyboard == null
                                        || backspace.isEmpty() || !refreshedKeyboard.contains(backspace))
                                    throw new SecurityException("Invalid backspace plan");
                            }
                            complete(data);
                            if (count < 1 || count > 256 || version != credentialVersion || mode < 0 || mode > 1
                                    || confirm == 1 && mode != 1
                                    || refreshedKeyboard != null && mode == 1 && confirm == 0
                                    || mode == 1 && !AlipayWindow.matches(leaseWindow.packageName, leaseWindow.activity)) throw new SecurityException("Input plan changed");
                            long inputLifetime = guard.beginInput(lease, refreshedKeyboard, confirmBounds);
                            if (leaseExpiry != null) { handler.removeCallbacks(leaseExpiry); handler.postDelayed(leaseExpiry, inputLifetime); }
                            if (android.util.Log.isLoggable("FingerprintPay", android.util.Log.DEBUG))
                                android.util.Log.d("FingerprintPay", "FP320-INPUT-BEGIN app=" + leaseWindow.packageName
                                        + " layoutChanged=" + (authorizedLayoutRevision != windowRevision())
                                        + " keyboardRefreshed=" + (refreshedKeyboard != null));
                            editableBackspaces = clears; backspaceBounds = backspace;
                            remaining = count; sequence = 0; inputMode = mode; confirmationPending = confirm == 1; authorized = null; break;
                        case RuntimeProtocol.END_EPISODE:
                            SystemWindowAccess.Window ended = requireTarget(data.readStrongBinder(), data.readLong()); complete(data);
                            if (lease != null || remaining != 0 || biometric != null && biometric.authenticating(worker))
                                throw new SecurityException("Payment authorization still active");
                            dimmer.flowEnded(ended);
                            attemptedWindows.remove(ended.token); break;
                        case RuntimeProtocol.TAP:
                        case RuntimeProtocol.CHARACTER:
                            boolean clearingEditable = inputMode == 1 && sequence < editableBackspaces;
                            boolean characterInput = code == RuntimeProtocol.CHARACTER;
                            if (leaseToken == null || !leaseToken.equals(data.readStrongBinder()) || lease == null || remaining <= 0 || leaseWindow == null || (usesPaymentDim() && !dimmer.inputReady(lease))
                                    || data.readInt() != sequence || characterInput != (inputMode == 1 && !clearingEditable))
                                throw new SecurityException("Input lease unavailable");
                            float x = 0, y = 0; int keyCode = 0, metaState = 0;
                            if (code == RuntimeProtocol.CHARACTER) {
                                keyCode = data.readInt(); metaState = data.readInt();
                                if (!PrintableKey.accepts(keyCode, metaState)) throw new SecurityException("Printable input required");
                            } else {
                                x = data.readFloat(); y = data.readFloat();
                                if (clearingEditable && (x != backspaceBounds.exactCenterX() || y != backspaceBounds.exactCenterY()))
                                    throw new SecurityException("Backspace target changed");
                            }
                            complete(data);
                            SystemWindowAccess.Window current = target;
                            if (activeBackend() != backend || current == null || current.uid / 100000 != user || !leaseWindow.sameTarget(current)) throw new SecurityException("Input target changed");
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
                            if (activeBackend() != backend || confirmed == null || confirmed.uid / 100000 != user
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

        private void cancelCaptureRaces(long race) {
            ArrayList<CancellationSignal> canceled = new ArrayList<>();
            synchronized (activeCaptures) {
                canceledThrough = Math.max(canceledThrough, race);
                java.util.Iterator<Map.Entry<CancellationSignal, Long>> entries = activeCaptures.entrySet().iterator();
                while (entries.hasNext()) {
                    Map.Entry<CancellationSignal, Long> entry = entries.next();
                    if (entry.getValue() > race) continue;
                    canceled.add(entry.getKey());
                    entries.remove();
                }
            }
            for (CancellationSignal signal : canceled) signal.cancel();
            if (race != Long.MAX_VALUE) android.util.Log.d("FingerprintPay", "FP320-HOST-RACE-CANCEL attempt=" + race
                    + " running=" + canceled.size());
        }

        private boolean captureParallel(int code, Parcel data, Parcel reply) {
            boolean nativePath = code == RuntimeProtocol.PARALLEL_NATIVE_CAPTURE;
            boolean autofill = code == RuntimeProtocol.WECHAT_AUTOFILL;
            boolean cached = code == RuntimeProtocol.CACHED_CAPTURE;
            boolean cachedAutofill = false;
            ParcelFileDescriptor destination = null;
            WeChatAutofill.Capture autofillRequest = null;
            CancellationSignal signal = null;
            String path = nativePath ? "NATIVE" : autofill ? "AUTOFILL" : cached ? "CACHED" : "ACCESSIBILITY";
            long race = 0, started = -1;
            try {
                if (Binder.getCallingUid() != uid || data.dataSize() > (autofill || cached ? 8192 : 4096)) return false;
                data.enforceInterface(RuntimeProtocol.BRIDGE);
                IBinder token = data.readStrongBinder();
                long generation = data.readLong();
                race = data.readLong();
                if (race < 0) throw new SecurityException("Invalid capture race");
                SystemWindowAccess.Window window;
                String[] anchors = null;
                int format = -1;
                synchronized (this) {
                    if (closed || Binder.getCallingPid() != pid)
                        throw new SecurityException("Parallel capture peer unavailable");
                    window = requireTarget(token, generation);
                    boolean enabled = nativePath ? CapturePolicy.nativeEnabled(window.packageName)
                            : autofill ? CapturePolicy.autofillEnabled(window.packageName)
                            : cached ? CapturePolicy.cachedEnabled(window.packageName, window.displayId)
                            : CapturePolicy.accessibilityEnabled(window.packageName, window.displayId);
                    if (!enabled)
                        throw new SecurityException("Parallel capture target unavailable");
                    if (nativePath) {
                        format = data.readInt();
                        if (format < 0 || format > 1 || format == 0 && ViewDebugChannel.supportedFormat() != ViewDebugChannel.Format.ENCODED)
                            throw new SecurityException("Unsupported capture format");
                        destination = ParcelFileDescriptor.CREATOR.createFromParcel(data);
                    }
                    if (cached || autofill && data.dataAvail() > 0) {
                        if (!CapturePolicy.cachedEnabled(window.packageName, window.displayId))
                            throw new SecurityException("Cached controls unavailable");
                        anchors = ControlAnchors.normalize(data.createStringArray(), window.packageName);
                        if (anchors.length == 0) throw new SecurityException("Missing cached controls");
                    }
                    complete(data);
                    if (race > 0) {
                        synchronized (activeCaptures) {
                            if (race <= canceledThrough) throw new OperationCanceledException();
                            signal = new CancellationSignal();
                            activeCaptures.put(signal, race);
                        }
                    }
                    cachedAutofill = cached && CapturePolicy.cachedLiteAutofillEnabled(
                            window.packageName, window.activity, window.displayId, anchors);
                    if (autofill || cachedAutofill) {
                        autofillRequest = new WeChatAutofill.Capture(windows, window, generation, anchors);
                        if (!autofillCapture.compareAndSet(null, autofillRequest))
                            throw new IllegalStateException("Autofill capture already pending");
                        if (closed || activeBackend() != backend || targetRevision != generation
                                || !window.sameTarget(target)) autofillRequest.cancel();
                        if (signal != null) signal.setOnCancelListener(autofillRequest::cancel);
                    }
                }
                // Do not hold the peer lock while the host handles either request.
                if (signal != null) signal.throwIfCanceled();
                started = SystemClock.elapsedRealtime();
                android.util.Log.d("FingerprintPay", "FP320-HOST-CAPTURE-START path=" + path
                        + " elapsedRealtimeMs=" + started + " race=" + race
                        + (cachedAutofill ? " transport=AUTOFILL" : ""));
                int size = 0;
                android.os.Bundle structure = null;
                if (nativePath) {
                    long identity = Binder.clearCallingIdentity();
                    try {
                        size = windows.capture(window, channel, ViewDebugChannel.Format.values()[format], destination, signal);
                    } finally { Binder.restoreCallingIdentity(identity); }
                } else if (autofillRequest != null) {
                    structure = autofillRequest.await();
                    if (cachedAutofill) structure = WeChatAutofill.cachedControls(structure);
                } else if (cached) {
                    structure = AccessibilityPaymentCapture.captureAnchors(windows, window, anchors, signal);
                } else {
                    structure = AccessibilityPaymentCapture.capture(windows, window, signal);
                }
                if (signal != null) signal.throwIfCanceled();
                synchronized (this) { validateCapturedTarget(window, generation); }
                if (autofill) WeChatAutofill.claimTree(structure);
                reply.writeNoException();
                if (nativePath) reply.writeInt(size);
                else reply.writeBundle(structure);
                return true;
            } catch (Exception unavailable) {
                if (reply != null) reply.writeException(new IllegalStateException("Parallel capture unavailable"));
                return true;
            } finally {
                if (signal != null) {
                    synchronized (activeCaptures) { activeCaptures.remove(signal); }
                    if (signal.isCanceled()) android.util.Log.d("FingerprintPay", "FP320-HOST-CAPTURE-CANCELED path=" + path
                            + " race=" + race + " elapsedMs=" + (started < 0 ? 0 : SystemClock.elapsedRealtime() - started));
                }
                if (autofillRequest != null) autofillCapture.compareAndSet(autofillRequest, null);
                if (destination != null) try { destination.close(); } catch (java.io.IOException ignored) { }
                if (started >= 0) android.util.Log.d("FingerprintPay", "FP320-HOST-CAPTURE-END path=" + path
                        + " startedAt=" + started + " elapsedMs=" + (SystemClock.elapsedRealtime() - started));
            }
        }

        private boolean usesPaymentDim() { return leaseWindow != null && leaseWindow.protectTouch && PACKAGES[0].equals(leaseWindow.packageName); }

        // The foreground-activity check assumes an app caller with an Activity. system_server has no
        // Activity of its own, so its default request attribution is "android". Request attribution
        // is separate from the Binder caller and does not replace successful fingerprint authentication.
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

        void completeAuthentication(IBinder callback, TouchGuard.Session expected, boolean success, int error,
                                    long until, boolean checkSystemDim) {
            if (expected == null) { authResult(callback, success, error); return; }
            try {
                long revision = paymentWindowRevision();
                SystemWindowAccess.Window current = target;
                if (!success || closed || activeBackend() != backend || expected != lease || !guard.valid(expected)
                        || leaseWindow == null || !leaseWindow.sameTarget(current)
                        || SystemClock.elapsedRealtime() >= until)
                    throw new IllegalStateException("Authorization expired");
                if (usesPaymentDim()) dimmer.authorize(expected);
                if (!current.sameTarget(windows.focused(allowed())) || windows.biometricPromptPresent(current.displayId)) {
                    restoreRevision = -1;
                    if (SystemClock.elapsedRealtime() < until && biometric.ownsPrompt(worker)
                            && (windows.biometricPromptFocused() || current.sameTarget(windows.paymentWindow(allowed()))
                                || targetAwaitingFocus(current))) {
                        handler.postDelayed(() -> completeAuthentication(callback, expected, true, 0, until, checkSystemDim), 50); return;
                    }
                    throw new IllegalStateException("Payment window left");
                }
                if (windows.fingerprintOverlayPresent(current.displayId)) {
                    restoreRevision = -1;
                    if (SystemClock.elapsedRealtime() >= until) throw new IllegalStateException("Fingerprint overlay remained visible");
                    handler.postDelayed(() -> completeAuthentication(callback, expected, true, 0, until, checkSystemDim), 50); return;
                }
                long now = SystemClock.elapsedRealtime();
                if (restoreRevision != revision) { restoreRevision = revision; restoreSince = now; }
                if (now - restoreSince < 100) {
                    if (now >= until) throw new IllegalStateException("Window restoration expired");
                    handler.postDelayed(() -> completeAuthentication(callback, expected, true, 0, until, checkSystemDim), 50); return;
                }
                if (checkSystemDim) {
                    SystemPromptDim.State dim = SystemPromptDim.inspect(current);
                    now = SystemClock.elapsedRealtime();
                    if (now >= until) throw new IllegalStateException("Input-window restoration expired");
                    if (SystemPromptDim.mustWait(dim, now - restoreSince)) {
                        android.util.Log.d("FingerprintPay", "FP320-INPUT-WAIT app=" + current.packageName
                                + " systemDim=" + dim + " restoredMs=" + (now - restoreSince));
                        handler.postDelayed(() -> completeAuthentication(callback, expected, true, 0, until, true), 50); return;
                    }
                    if (!guard.valid(expected) || expected != lease || activeBackend() != backend
                            || !current.sameTarget(target)) {
                        throw new IllegalStateException("Payment authorization changed during input readiness check");
                    }
                    if (!current.sameTarget(windows.focused(allowed())) || paymentWindowRevision() != revision) {
                        restoreRevision = -1;
                        handler.postDelayed(() -> completeAuthentication(callback, expected, true, 0, until, true), 50); return;
                    }
                    android.util.Log.d("FingerprintPay", "FP320-INPUT-READY app=" + current.packageName
                            + " systemDim=" + dim + " restoredMs=" + (now - restoreSince));
                }
                guard.resume(expected, revision); prompt = false;
                authorizedLayoutRevision = windowRevision(); authorized = expected;
                authResult(callback, true, 0);
            } catch (Exception failure) {
                if (success) reportUnavailable("authentication-restoration", failure);
                int failureCode = error != 0 ? error
                        : success && checkSystemDim && SystemClock.elapsedRealtime() >= until
                            ? RuntimeProtocol.AUTH_INPUT_NOT_READY : 5;
                prompt = false; guard.cancel(expected); authResult(callback, false, failureCode);
            }
        }

        Set<String> allowed() {
            Set<String> result = new HashSet<>();
            for (int i = 0; i < PACKAGES.length; i++) if ((enabled & 1 << i) != 0) result.add(PACKAGES[i]);
            return result;
        }

        private void validateCapturedTarget(SystemWindowAccess.Window window, long generation) throws Exception {
            if (closed || activeBackend() != backend || targetRevision != generation || !window.sameTarget(target)
                    || !allowed().contains(window.packageName) || !windows.registered(window))
                throw new IllegalStateException("Payment target left during capture");
        }

        SystemWindowAccess.Window requireTarget(IBinder token, long generation) throws Exception {
            SystemWindowAccess.Window current = target;
            if (activeBackend() != backend || current == null || current.uid / 100000 != user || !current.token.equals(token)
                    || targetRevision != generation || !current.sameTarget(windows.paymentWindow(allowed())))
                throw new SecurityException("Runtime window changed");
            return current;
        }

        void notifyState() {
            send(RuntimeProtocol.STATE, data -> {
                data.writeInt(stateFor(backend));
                data.writeInt(activeBackend() == backend && biometric != null ? 1 : 0);
            });
        }
        void notifyWindow(SystemWindowAccess.Window window) {
            if (closed || pid == -1 || worker == null) return;
            if (window != null && (activeBackend() != backend || !allowed().contains(window.packageName))) window = null;
            cancelStaleAutofill(window, targetRevision);
            try {
                for (SystemWindowAccess.Window old : new ArrayList<>(observedWindows.values())) {
                    if (!(window != null && window.resumedAfter(old)) && !windows.attemptEnded(old)) continue;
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
            boolean accepted = success && activeBackend() == backend;
            // Authentication and lease release share the worker binder's ordered oneway queue.
            send(RuntimeProtocol.AUTH_RESULT, data -> {
                data.writeStrongBinder(callback);
                data.writeInt(accepted ? 1 : 0);
                data.writeInt(error);
            });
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
            cancelCaptureRaces(Long.MAX_VALUE);
            cancelStaleAutofill(null, targetRevision);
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
            if (activeBackend() == backend) handler.post(SystemBootstrap.this::refreshObservation);
            if (!retired && state != RuntimeProtocol.FAILED && (backends & backend) != 0) {
                RetryBackoff retry = retries.get(key);
                if (retry == null) { retry = new RetryBackoff(); retries.put(key, retry); }
                scheduleReconnect(user, backend, retry.failed(SystemClock.elapsedRealtime()));
            } else {
                Runnable pending = reconnects.remove(key);
                if (pending != null) handler.removeCallbacks(pending);
            }
        }

        private void cancelStaleAutofill(SystemWindowAccess.Window window, long generation) {
            WeChatAutofill.Capture request = autofillCapture.get();
            if (request != null && (request.generation != generation || !request.target.sameTarget(window))
                    && autofillCapture.compareAndSet(request, null)) {
                request.cancel();
            }
        }
    }
    private static void complete(Parcel data) {
        if (data.dataAvail() != 0) throw new SecurityException("Unexpected runtime arguments");
    }
    private interface Writer { void write(Parcel data); }
}
