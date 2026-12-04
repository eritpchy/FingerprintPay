package com.surcumference.fingerprint.runtime.bridge;

import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public final class WindowEvents implements AutoCloseable {
    public interface Observer { void changed(long revision); }
    interface State { Topology capture() throws ReflectiveOperationException; }
    static final class Topology {
        final Object focus;
        final Object visible;
        final Object captureWindows;

        Topology(Object focus, Object visible, Object captureWindows) {
            this.focus = focus;
            this.visible = visible;
            this.captureWindows = captureWindows;
        }
    }
    private final Object service;
    private final Handler handler;
    private final Observer observer;
    private final State state;
    private Topology previousState;
    private final AtomicLong revision = new AtomicLong(1), captureRevision = new AtomicLong(1);
    private volatile String captureChange = "WINDOW_EVENT";
    private final AtomicBoolean pending = new AtomicBoolean(), closed = new AtomicBoolean();
    private Object windows, focus;
    private Class<?> windowType, focusType;
    private volatile long deliveredAt;
    private final Runnable delivery = this::deliver;

    WindowEvents(Object service, Handler handler, Observer observer) throws ReflectiveOperationException {
        this(service, handler, observer, null);
    }

    WindowEvents(Object service, Handler handler, Observer observer, State state) throws ReflectiveOperationException {
        if (service == null || handler == null || observer == null || handler.getLooper() == Looper.getMainLooper())
            throw new IllegalArgumentException("Dedicated window event handler required");
        this.service = service; this.handler = handler; this.observer = observer; this.state = state;
        try {
            previousState = state == null ? null : state.capture();
            windowType = argument(service, "addWindowChangeListener");
            require(windowType, "windowsChanged");
            windows = listener(windowType);
            Reflection.call(service, "addWindowChangeListener", new Class<?>[]{windowType}, windows);
            boolean combined = false;
            try { require(windowType, "focusChanged"); combined = true; }
            catch (NoSuchMethodException separate) { }
            if (!combined) {
                focusType = argument(service, "addWindowFocusChangeListener");
                require(focusType, "focusChanged", IBinder.class);
                focus = listener(focusType);
                Reflection.call(service, "addWindowFocusChangeListener", new Class<?>[]{focusType}, focus);
            }
        } catch (ReflectiveOperationException | RuntimeException error) { close(); throw error; }
    }

    public long revision() { return revision.get(); }
    long captureRevision() { return captureRevision.get(); }
    String captureChange() { return captureChange; }
    public boolean isClosed() { return closed.get(); }

    private Object listener(Class<?> type) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                if ("equals".equals(method.getName())) return proxy == args[0];
                if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                return "FingerprintPayWindowListener";
            }
            if (!closed.get()) {
                try {
                    synchronized (this) {
                        if (state == null) captureRevision.incrementAndGet();
                        else {
                            Topology current = state.capture();
                            boolean sameFocus = current.focus.equals(previousState.focus);
                            boolean sameCapture = sameFocus && current.captureWindows.equals(previousState.captureWindows);
                            if (sameCapture && current.visible.equals(previousState.visible)) return null;
                            if (!sameCapture) {
                                captureChange = sameFocus ? "CAPTURE_TOPOLOGY" : "FOCUS_CHANGED";
                                captureRevision.incrementAndGet();
                            }
                            previousState = current;
                        }
                        revision.incrementAndGet();
                    }
                    schedule();
                } catch (Throwable error) {
                    try { close(); }
                    catch (Throwable ignored) { closed.set(true); revision.incrementAndGet(); }
                }
            }
            return null;
        });
    }

    private void schedule() {
        if (closed.get() || !pending.compareAndSet(false, true)) return;
        long delay = Math.max(0, 100 - (SystemClock.elapsedRealtime() - deliveredAt));
        if (!handler.postDelayed(delivery, delay)) close();
    }

    private void deliver() {
        if (closed.get()) return;
        deliveredAt = SystemClock.elapsedRealtime();
        pending.set(false);
        try { observer.changed(revision.get()); }
        catch (Throwable error) { close(); }
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        captureRevision.incrementAndGet();
        revision.incrementAndGet();
        handler.removeCallbacks(delivery);
        if (focus != null) try {
            Reflection.call(service, "removeWindowFocusChangeListener", new Class<?>[]{focusType}, focus);
        } catch (Throwable ignored) { }
        if (windows != null) try {
            Reflection.call(service, "removeWindowChangeListener", new Class<?>[]{windowType}, windows);
        } catch (Throwable ignored) { }
    }

    private static Class<?> argument(Object service, String name) throws NoSuchMethodException {
        for (Class<?> type = service.getClass(); type != null; type = type.getSuperclass()) {
            Class<?> result = null;
            for (Method method : type.getDeclaredMethods()) {
                if (!name.equals(method.getName()) || method.getParameterTypes().length != 1) continue;
                if (result != null || method.getReturnType() != void.class || !method.getParameterTypes()[0].isInterface())
                    throw new NoSuchMethodException("Ambiguous window event interface");
                result = method.getParameterTypes()[0];
            }
            if (result != null) return result;
        }
        throw new NoSuchMethodException(name);
    }

    private static void require(Class<?> type, String name, Class<?>... arguments) throws NoSuchMethodException {
        if (type.getMethod(name, arguments).getReturnType() != void.class) throw new NoSuchMethodException(name);
    }
}
