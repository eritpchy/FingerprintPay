package com.surcumference.fingerprint.runtime.bridge;

import android.graphics.Rect;
import android.os.Build;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import java.lang.reflect.Method;

public final class TouchGuard implements InputFilterChain.Policy {
    public interface Revision { long current(); }
    public interface Listener { void invalidated(Session session); }
    private static final int INJECTED = 0x01000000;
    private final Revision revision;
    private final Revision sensorRevision;
    private final Listener listener;
    private final Method displayId;
    private final int[] devices = new int[8];
    private final int[] displays = new int[8];
    private final long[] gestures = new long[8];
    private Session session;
    private Tap tap;
    private CharacterKey character;

    public final class Session implements IBinder.DeathRecipient {
        private final IBinder owner, window;
        private final Rect bounds, keyboard;
        private Rect confirmation;
        private final int display, volumeKey;
        private long generation;
        private long deadline;
        private boolean suspended, promptVisible, protectWhileSuspended;
        private Rect promptBounds;
        private android.graphics.Region sensorRegion;
        private long sensorRevision;
        private final boolean protect;
        private Session(IBinder owner, IBinder window, Rect bounds, Rect keyboard, int display,
                        long generation, long deadline, boolean protect, int volumeKey) {
            this.owner = owner; this.window = window; this.bounds = new Rect(bounds); this.keyboard = new Rect(keyboard);
            this.display = display; this.generation = generation; this.deadline = deadline;
            this.protect = protect; this.volumeKey = volumeKey;
        }
        @Override public void binderDied() { synchronized (TouchGuard.this) { if (session == this) cancel(); } }
    }

    public static final class Tap {
        public final long downTime;
        public final float x, y;
        public final int display;
        private final long expires;
        private boolean down, up;
        private Tap(float x, float y, int display) {
            this.x = x; this.y = y; this.display = display;
            downTime = SystemClock.uptimeMillis(); expires = SystemClock.elapsedRealtime() + 500;
        }
    }

    public static final class CharacterKey {
        public final long downTime;
        public final int code, meta, display;
        private final long expires;
        private boolean down, up;
        private CharacterKey(int code, int meta, int display) {
            this.code = code; this.meta = meta; this.display = display;
            downTime = SystemClock.uptimeMillis(); expires = SystemClock.elapsedRealtime() + 500;
        }
    }

    public TouchGuard(Revision revision, Listener listener) throws ReflectiveOperationException {
        this(revision, revision, listener);
    }

    TouchGuard(Revision revision, Revision sensorRevision, Listener listener) throws ReflectiveOperationException {
        if (revision == null || sensorRevision == null || listener == null) throw new IllegalArgumentException("Guard dependencies required");
        this.revision = revision; this.sensorRevision = sensorRevision; this.listener = listener;
        displayId = Build.VERSION.SDK_INT >= 29 ? InputEvent.class.getMethod("getDisplayId") : null;
    }

    public synchronized Session arm(IBinder owner, IBinder window, Rect bounds, Rect keyboard, int display,
                                    long generation, long deadline, boolean protect, int volumeKey) throws RemoteException {
        long now = SystemClock.elapsedRealtime();
        if (owner == null || window == null || !owner.isBinderAlive() || !window.isBinderAlive()
                || bounds == null || keyboard == null || keyboard.isEmpty() || !bounds.contains(keyboard)
                || display < 0 || Build.VERSION.SDK_INT < 29 && display != 0
                || generation != revision.current() || deadline <= now || deadline - now > 60000
                || volumeKey != 0 && volumeKey != KeyEvent.KEYCODE_VOLUME_UP && volumeKey != KeyEvent.KEYCODE_VOLUME_DOWN)
            throw new IllegalArgumentException("Invalid input protection lease");
        if (session != null) throw new IllegalStateException("Input protection already active");
        Session next = new Session(owner, window, bounds, keyboard, display, generation, deadline, protect, volumeKey);
        owner.linkToDeath(next, 0);
        session = next;
        if (!owner.isBinderAlive()) { cancel(); throw new RemoteException("Worker unavailable"); }
        return next;
    }

    public synchronized boolean valid(Session expected) {
        if (session == null || expected != session) return false;
        if (!session.owner.isBinderAlive() || !session.window.isBinderAlive()
                || !session.suspended && revision.current() != session.generation || SystemClock.elapsedRealtime() >= session.deadline) {
            cancel(); return false;
        }
        return true;
    }

    public synchronized void suspend(Session expected) {
        suspend(expected, false);
    }
    public synchronized void suspend(Session expected, boolean protectKeyboard) {
        if (!valid(expected) || tap != null || character != null) throw new IllegalStateException("Protection unavailable");
        expected.suspended = true; expected.protectWhileSuspended = protectKeyboard;
    }
    public synchronized void promptVisible(Session expected, boolean visible) {
        if (session != expected || expected == null || !expected.suspended || expected.promptVisible == visible) return;
        expected.promptVisible = visible;
        android.util.Log.d("FingerprintPay", "FP320-GUARD-SYSTEM_PROMPT visible=" + visible);
    }
    public synchronized void promptBounds(Session expected, Rect bounds) {
        if (session != expected || expected == null || !expected.suspended || !expected.protectWhileSuspended) return;
        expected.promptBounds = bounds == null ? null : new Rect(bounds);
        if (expected.promptBounds != null && !expected.promptBounds.intersect(expected.bounds)) expected.promptBounds = null;
        if (android.util.Log.isLoggable("FingerprintPay", android.util.Log.DEBUG))
            android.util.Log.d("FingerprintPay", "Authentication prompt bounds=" + expected.promptBounds);
    }
    public synchronized void sensorRegion(Session expected, android.graphics.Region region, long generation) {
        if (session != expected || expected == null || !expected.suspended || !expected.protectWhileSuspended) return;
        expected.sensorRegion = region == null ? null : new android.graphics.Region(region);
        expected.sensorRevision = generation;
    }
    public synchronized void resume(Session expected, long generation) {
        if (!valid(expected) || generation != revision.current()) throw new IllegalStateException("Protection changed");
        expected.generation = generation; expected.suspended = false;
    }

    public synchronized long beginInput(Session expected) {
        return beginInput(expected, null, null);
    }

    public synchronized long beginInput(Session expected, Rect keyboard, Rect confirmation) {
        if (!valid(expected) || expected.suspended) throw new IllegalStateException("Input protection unavailable");
        if (keyboard != null && (keyboard.isEmpty() || !expected.bounds.contains(keyboard)))
            throw new IllegalArgumentException("Input keyboard outside the payment window");
        if (confirmation != null) checkConfirmation(expected, confirmation, keyboard == null ? expected.keyboard : keyboard);
        if (keyboard != null) expected.keyboard.set(keyboard);
        if (confirmation != null) expected.confirmation = new Rect(confirmation);
        long now = SystemClock.elapsedRealtime();
        expected.deadline = Math.min(expected.deadline, now + 15000);
        return expected.deadline - now;
    }

    public synchronized Tap permit(Session expected, float x, float y) {
        if (!valid(expected) || expected.suspended || Float.isNaN(x) || Float.isInfinite(x) || Float.isNaN(y) || Float.isInfinite(y)
                || !session.keyboard.contains((int) x, (int) y) || tap != null || character != null)
            throw new IllegalStateException("Input permit unavailable");
        return tap = new Tap(x, y, session.display);
    }

    public synchronized void allowConfirmation(Session expected, Rect button) {
        if (!valid(expected) || expected.suspended) throw new IllegalStateException("Confirmation unavailable");
        checkConfirmation(expected, button, expected.keyboard);
        expected.confirmation = new Rect(button);
    }

    private void checkConfirmation(Session expected, Rect button, Rect keyboard) {
        if (expected.confirmation != null || tap != null || character != null || button == null || button.isEmpty()
                || !expected.bounds.contains(button) || Rect.intersects(button, keyboard))
            throw new IllegalStateException("Confirmation unavailable");
    }

    public synchronized Tap permitConfirmation(Session expected) {
        if (!valid(expected) || expected.suspended || expected.confirmation == null || tap != null || character != null)
            throw new IllegalStateException("Confirmation permit unavailable");
        Rect button = expected.confirmation; expected.confirmation = null;
        return tap = new Tap(button.exactCenterX(), button.exactCenterY(), expected.display);
    }

    public synchronized void finish(Tap expected, boolean delivered) {
        if (tap != expected || expected == null) return;
        tap = null;
        if (!delivered) cancel();
    }

    public synchronized CharacterKey permitCharacter(Session expected, int code, int meta) {
        if (!valid(expected) || expected.suspended || tap != null || character != null || !PrintableKey.accepts(code, meta))
            throw new IllegalStateException("Character permit unavailable");
        return character = new CharacterKey(code, meta, session.display);
    }

    public synchronized void finish(CharacterKey expected, boolean delivered) {
        if (character != expected || expected == null) return;
        character = null;
        if (!delivered) cancel();
    }

    @Override public synchronized boolean consume(InputEvent event, int flags) {
        int display;
        try { display = displayId == null ? 0 : (Integer) displayId.invoke(event); }
        catch (ReflectiveOperationException failure) { cancel(); return false; }
        if (event instanceof MotionEvent) {
            if (display < 0) { cancel(); return false; }
            MotionEvent motion = (MotionEvent) event;
            int action = motion.getActionMasked(), device = motion.getDeviceId();
            long start = motion.getDownTime();
            for (int i = 0; i < gestures.length; i++) if (gestures[i] != 0 && devices[i] == device && displays[i] == display) {
                if (action == MotionEvent.ACTION_DOWN && gestures[i] != start) { gestures[i] = 0; continue; }
                if (gestures[i] == start) {
                    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) gestures[i] = 0;
                    return true;
                }
            }
        }
        if (!valid(session)) return false;
        if (display >= 0 && display != session.display) return false;
        if (event instanceof KeyEvent) {
            KeyEvent key = (KeyEvent) event;
            CharacterKey permitted = character;
            if ((flags & INJECTED) != 0 && permitted != null && !session.suspended
                    && display == permitted.display && key.getDeviceId() == -1
                    && key.getSource() == InputDevice.SOURCE_KEYBOARD && key.getRepeatCount() == 0
                    && key.getDownTime() == permitted.downTime && key.getKeyCode() == permitted.code
                    && key.getMetaState() == permitted.meta
                    && (key.getFlags() & (KeyEvent.FLAG_FROM_SYSTEM | KeyEvent.FLAG_VIRTUAL_HARD_KEY))
                        == (KeyEvent.FLAG_FROM_SYSTEM | KeyEvent.FLAG_VIRTUAL_HARD_KEY)
                    && SystemClock.elapsedRealtime() < permitted.expires) {
                if (key.getAction() == KeyEvent.ACTION_DOWN && !permitted.down) { permitted.down = true; return false; }
                if (key.getAction() == KeyEvent.ACTION_UP && permitted.down && !permitted.up) { permitted.up = true; return false; }
                cancel(); return true;
            }
            if (key.getAction() == KeyEvent.ACTION_DOWN && (key.getKeyCode() == KeyEvent.KEYCODE_BACK
                    || session.volumeKey != 0 && key.getKeyCode() == session.volumeKey
                    || key.isPrintingKey() || key.getKeyCode() == KeyEvent.KEYCODE_DEL
                    || key.getKeyCode() == KeyEvent.KEYCODE_FORWARD_DEL || key.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    || key.getKeyCode() == KeyEvent.KEYCODE_PASTE || key.getKeyCode() == KeyEvent.KEYCODE_CUT)) cancel();
            return false;
        }
        if (session.suspended) {
            if (event instanceof MotionEvent && ((MotionEvent) event).getActionMasked() == MotionEvent.ACTION_DOWN
                    && android.util.Log.isLoggable("FingerprintPay", android.util.Log.DEBUG))
                android.util.Log.d("FingerprintPay", "Authentication touch x=" + ((MotionEvent) event).getRawX()
                        + " y=" + ((MotionEvent) event).getRawY() + " prompt=" + session.promptBounds + " keyboard=" + session.keyboard);
            if (session.promptVisible) return false;
            if (session.promptBounds != null && event instanceof MotionEvent
                    && session.promptBounds.contains((int) ((MotionEvent) event).getRawX(), (int) ((MotionEvent) event).getRawY())) return false;
            if (session.protectWhileSuspended && !session.protect) return false;
            if (session.sensorRegion != null && session.sensorRevision == sensorRevision.current() && event instanceof MotionEvent
                    && session.sensorRegion.contains((int) ((MotionEvent) event).getRawX(), (int) ((MotionEvent) event).getRawY())) return false;
            if (!session.protectWhileSuspended) {
                if (event instanceof MotionEvent && ((MotionEvent) event).getActionMasked() == MotionEvent.ACTION_DOWN) {
                    android.util.Log.i("FingerprintPay", "FP320-GUARD-CANCEL source=touch-without-focused-system-prompt");
                    cancel();
                }
                return false;
            }
        }
        if (!(event instanceof MotionEvent) || (event.getSource() & InputDevice.SOURCE_CLASS_POINTER) == 0) return false;
        MotionEvent motion = (MotionEvent) event;
        int action = motion.getActionMasked();
        Tap permitted = tap;
        if ((flags & INJECTED) != 0 && permitted != null && motion.getDeviceId() == -1
                && motion.getPointerCount() == 1 && motion.getDownTime() == permitted.downTime
                && Math.abs(motion.getRawX() - permitted.x) < 0.5f && Math.abs(motion.getRawY() - permitted.y) < 0.5f
                && SystemClock.elapsedRealtime() < permitted.expires) {
            if (action == MotionEvent.ACTION_DOWN && !permitted.down) { permitted.down = true; return false; }
            if (action == MotionEvent.ACTION_UP && permitted.down && !permitted.up) { permitted.up = true; return false; }
        }
        if (action != MotionEvent.ACTION_DOWN) return false;
        if (session.protect && session.keyboard.contains((int) motion.getRawX(), (int) motion.getRawY())) {
            for (int i = 0; i < gestures.length; i++) if (gestures[i] == 0) {
                devices[i] = motion.getDeviceId(); displays[i] = display; gestures[i] = motion.getDownTime(); return true;
            }
        }
        cancel();
        return false;
    }

    public synchronized void cancel(Session expected) { if (session == expected) cancel(); }

    public synchronized void cancel() {
        Session old = session; session = null; tap = null; character = null;
        if (old == null) return;
        try { old.owner.unlinkToDeath(old, 0); } catch (RuntimeException ignored) { }
        try { listener.invalidated(old); } catch (RuntimeException ignored) { }
    }

    @Override public void detached() { cancel(); }
}
