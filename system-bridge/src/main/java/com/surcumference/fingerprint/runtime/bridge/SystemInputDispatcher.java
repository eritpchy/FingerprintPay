package com.surcumference.fingerprint.runtime.bridge;

import android.os.Binder;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import android.view.KeyEvent;
import android.view.KeyCharacterMap;
import java.lang.reflect.Method;
import java.util.Set;

public final class SystemInputDispatcher {
    private final Object service;
    private final Method inject, display;
    private final boolean targeted;
    private volatile String failure = "none";
    public String failure() { return failure; }
    private boolean rejected(String reason) { failure = reason; return false; }

    public SystemInputDispatcher() throws ReflectiveOperationException {
        if (android.os.Process.myUid() != 1000) throw new SecurityException("System process required");
        service = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "input");
        if (service == null || !service.getClass().getName().contains("InputManagerService"))
            throw new IllegalStateException("Local input service required");
        Method found;
        boolean scoped;
        try { found = service.getClass().getMethod("injectInputEventToTarget", InputEvent.class, int.class, int.class); scoped = true; }
        catch (NoSuchMethodException legacy) { found = service.getClass().getMethod("injectInputEvent", InputEvent.class, int.class); scoped = false; }
        inject = found; targeted = scoped;
        display = Build.VERSION.SDK_INT >= 29 ? InputEvent.class.getMethod("setDisplayId", int.class) : null;
    }

    public boolean tap(SystemWindowAccess windows, SystemWindowAccess.Window target, Set<String> enabled,
                       TouchGuard guard, TouchGuard.Session session, float x, float y) throws Exception {
        return tap(windows, target, enabled, guard, session, x, y, false);
    }

    public boolean confirm(SystemWindowAccess windows, SystemWindowAccess.Window target, Set<String> enabled,
                           TouchGuard guard, TouchGuard.Session session) throws Exception {
        return tap(windows, target, enabled, guard, session, 0, 0, true);
    }

    private boolean tap(SystemWindowAccess windows, SystemWindowAccess.Window target, Set<String> enabled,
                        TouchGuard guard, TouchGuard.Session session, float x, float y, boolean confirmation) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper()) throw new IllegalStateException("Input requires a worker thread");
        failure = "none";
        if (target == null || !target.sameTarget(windows.focused(enabled))) return rejected("window");
        if (!guard.valid(session)) return rejected("lease");
        TouchGuard.Tap permit = confirmation ? guard.permitConfirmation(session) : guard.permit(session, x, y);
        boolean delivered = false;
        long caller = Binder.clearCallingIdentity();
        try {
            if (!targeted && Build.VERSION.SDK_INT >= 26 && Build.VERSION.SDK_INT < 28
                    && !windows.tapTargetsPayment(target, permit.x, permit.y)) return rejected("touch-target");
            if (!send(permit, MotionEvent.ACTION_DOWN, target.uid)) return rejected("down");
            if (!target.sameTarget(windows.focused(enabled))) return rejected("window-after-down");
            if (!guard.valid(session)) return rejected("lease-after-down");
            delivered = send(permit, MotionEvent.ACTION_UP, target.uid);
            if (!delivered) rejected("up");
        } finally { guard.finish(permit, delivered); Binder.restoreCallingIdentity(caller); }
        return delivered;
    }

    public boolean character(SystemWindowAccess windows, SystemWindowAccess.Window target, Set<String> enabled,
                             TouchGuard guard, TouchGuard.Session session, int code, int meta) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper()) throw new IllegalStateException("Input requires a worker thread");
        failure = "none";
        if (target == null || !target.sameTarget(windows.focused(enabled))) return rejected("window");
        if (!guard.valid(session)) return rejected("lease");
        TouchGuard.CharacterKey permit = guard.permitCharacter(session, code, meta);
        boolean delivered = false;
        long caller = Binder.clearCallingIdentity();
        try {
            if (!send(permit, KeyEvent.ACTION_DOWN, target.uid)) return rejected("down");
            if (!target.sameTarget(windows.focused(enabled))) return rejected("window-after-down");
            if (!guard.valid(session)) return rejected("lease-after-down");
            delivered = send(permit, KeyEvent.ACTION_UP, target.uid);
            if (!delivered) rejected("up");
        } finally { guard.finish(permit, delivered); Binder.restoreCallingIdentity(caller); }
        return delivered;
    }

    private boolean send(TouchGuard.CharacterKey permit, int action, int uid) throws ReflectiveOperationException {
        KeyEvent event = new KeyEvent(permit.downTime, SystemClock.uptimeMillis(), action, permit.code, 0, permit.meta,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_FROM_SYSTEM | KeyEvent.FLAG_VIRTUAL_HARD_KEY, InputDevice.SOURCE_KEYBOARD);
        if (display != null) display.invoke(event, permit.display);
        return Boolean.TRUE.equals(targeted ? inject.invoke(service, event, 2, uid) : inject.invoke(service, event, 2));
    }

    private boolean send(TouchGuard.Tap permit, int action, int uid) throws ReflectiveOperationException {
        MotionEvent event = MotionEvent.obtain(permit.downTime, SystemClock.uptimeMillis(), action,
                permit.x, permit.y, 1f, 1f, 0, 1f, 1f, -1, 0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try {
            if (display != null) display.invoke(event, permit.display);
            return Boolean.TRUE.equals(targeted ? inject.invoke(service, event, 2, uid) : inject.invoke(service, event, 2));
        } finally { event.recycle(); }
    }
}
