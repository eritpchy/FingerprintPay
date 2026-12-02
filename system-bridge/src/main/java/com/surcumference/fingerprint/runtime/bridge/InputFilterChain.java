package com.surcumference.fingerprint.runtime.bridge;

import android.os.Binder;
import android.os.IInterface;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

public final class InputFilterChain implements AutoCloseable {
    public interface Policy {
        boolean consume(InputEvent event, int policyFlags);
        void detached();
    }

    private final Object service, lock, previous, filter;
    private final Class<?> filterType;
    private final Method receive, send, uninstall, recycle;
    private final boolean inserted;
    private final java.util.concurrent.Executor restoration;
    private volatile Object host;
    private volatile Policy policy;
    private volatile boolean attached;

    public static InputFilterChain attach(Policy policy, java.util.concurrent.Executor restoration) throws ReflectiveOperationException {
        if (android.os.Process.myUid() != 1000) throw new SecurityException("System process required");
        Object service = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                .invoke(null, "input");
        if (service == null || !service.getClass().getName().contains("InputManagerService"))
            throw new IllegalStateException("Local input service required");
        return new InputFilterChain(service, policy, restoration);
    }

    InputFilterChain(Object service, Policy policy) throws ReflectiveOperationException { this(service, policy, Runnable::run); }

    private InputFilterChain(Object service, Policy policy, java.util.concurrent.Executor restoration) throws ReflectiveOperationException {
        if (policy == null || restoration == null) throw new IllegalArgumentException("Input policy required");
        this.service = service; this.policy = policy; this.restoration = restoration;
        lock = Reflection.field(service, "mInputFilterLock");
        filterType = Class.forName("android.view.IInputFilter");
        Class<?> hostType = Class.forName("android.view.IInputFilterHost");
        receive = filterType.getMethod("filterInputEvent", InputEvent.class, int.class);
        uninstall = filterType.getMethod("uninstall");
        send = hostType.getMethod("sendInputEvent", InputEvent.class, int.class);
        recycle = InputEvent.class.getMethod("recycle");
        Binder token = new Binder();
        filter = Proxy.newProxyInstance(filterType.getClassLoader(), new Class<?>[]{filterType}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "asBinder": return token;
                case "equals": return proxy == args[0];
                case "hashCode": return System.identityHashCode(proxy);
                case "toString": return "FingerprintPayInputFilter";
                case "install": host = args[0]; attached = true; return null;
                case "uninstall": detached(); return null;
                case "filterInputEvent": dispatch((InputEvent) args[0], (Integer) args[1]); return null;
                default: throw new UnsupportedOperationException("Unknown input filter operation");
            }
        });
        token.attachInterface((IInterface) filter, "android.view.IInputFilter");
        synchronized (lock) {
            previous = Reflection.field(service, "mInputFilter");
            inserted = previous != null;
            if (inserted) {
                host = Reflection.field(service, "mInputFilterHost");
                if (host == null) throw new IllegalStateException("Existing input filter has no host");
                // Keep the accessibility filter's host and in-flight gesture state intact.
                Reflection.set(service, "mInputFilter", filter);
                attached = true;
            } else {
                Reflection.call(service, "setInputFilter", new Class<?>[]{filterType}, filter);
                if (!attached || host == null) {
                    if (Reflection.field(service, "mInputFilter") == filter)
                        Reflection.call(service, "setInputFilter", new Class<?>[]{filterType}, (Object) null);
                    throw new IllegalStateException("Input filter installation failed");
                }
            }
        }
    }

    public boolean attached() { return attached && policy != null; }

    private void dispatch(InputEvent event, int flags) {
        if (event == null) return;
        Policy active = policy;
        if (attached && active != null) {
            try { if (active.consume(event, flags)) { recycle(event); return; } }
            catch (Throwable failure) { disablePolicy(); }
        }
        try {
            if (previous != null) receive.invoke(previous, event, flags);
            else {
                Object destination = host;
                if (attached && destination != null) send.invoke(destination, event, flags);
                recycle(event);
            }
        } catch (Throwable failure) {
            SystemBootstrap.reportUnavailable("input-forward", failure);
            disablePolicy();
            restoration.execute(this::close);
            recycle(event);
        }
    }

    private void detached() {
        attached = false; host = null;
        disablePolicy();
        if (previous != null) try { uninstall.invoke(previous); } catch (Throwable ignored) { }
    }

    private void disablePolicy() {
        Policy old = policy; policy = null;
        if (old != null) try { old.detached(); } catch (Throwable ignored) { }
    }

    @Override public void close() {
        synchronized (lock) {
            disablePolicy();
            try {
                if (Reflection.field(service, "mInputFilter") == filter) {
                    if (inserted) Reflection.set(service, "mInputFilter", previous);
                    else Reflection.call(service, "setInputFilter", new Class<?>[]{filterType}, (Object) null);
                }
            } catch (ReflectiveOperationException ignored) { return; }
            attached = false; host = null;
        }
    }

    private void recycle(InputEvent event) {
        try {
            if (event instanceof MotionEvent) ((MotionEvent) event).recycle();
            else if (event instanceof KeyEvent) recycle.invoke(event);
        } catch (ReflectiveOperationException | RuntimeException ignored) { }
    }
}
