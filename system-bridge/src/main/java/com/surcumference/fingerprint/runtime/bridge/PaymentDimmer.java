package com.surcumference.fingerprint.runtime.bridge;

import android.graphics.Rect;
import android.os.IBinder;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;

final class PaymentDimmer implements AutoCloseable {
    static final int FEEDBACK_TAIL_MS = 80;
    static final int FADE_MS = 120;
    private static final float DIM_ALPHA = .20f;
    interface Layer { default void setAlpha(float alpha) throws Exception { } void close(); }
    interface Factory { Layer create(SystemWindowAccess.DimTarget target) throws Exception; }
    private final Handler handler;
    private final Factory factory;
    private Object session;
    private IBinder owner;
    private SystemWindowAccess.Window window;
    private Layer layer;
    private Runnable expiry, animation;
    private float alpha;
    private boolean completed, authorized;

    PaymentDimmer(Handler handler) { this(handler, NativeLayer::new); }
    PaymentDimmer(Handler handler, Factory factory) { this.handler = handler; this.factory = factory; }

    void show(Object token, SystemWindowAccess.Window window, SystemWindowAccess.DimTarget target, long until) throws Exception {
        show(token, window, target, until, null);
    }
    synchronized void show(Object token, SystemWindowAccess.Window window, SystemWindowAccess.DimTarget target, long until, IBinder owner) throws Exception {
        if (token == null || until <= SystemClock.elapsedRealtime() || until - SystemClock.elapsedRealtime() > 60000)
            throw new IllegalArgumentException("Invalid dim lease");
        close();
        Layer created = factory.create(target);
        session = token; this.owner = owner; this.window = window; layer = created; completed = authorized = false; alpha = 0;
        expiry = () -> { synchronized (PaymentDimmer.this) { if (session == token) close(); } };
        if (!handler.postDelayed(expiry, Math.max(0, until - SystemClock.elapsedRealtime()))) {
            close(); throw new IllegalStateException("Dim expiry unavailable");
        }
        fadeTo(DIM_ALPHA, null);
    }

    synchronized void authorize(Object token) throws Exception {
        if (session != token || layer == null || completed) throw new IllegalStateException("Dim lease expired");
        authorized = true;
    }
    synchronized boolean inputReady(Object token) { return active(token) && authorized && !completed; }
    synchronized void completed(Object token) {
        if (session != token || layer == null) return;
        completed = true;
        handler.removeCallbacks(expiry);
        expiry = () -> { synchronized (PaymentDimmer.this) { if (session == token) finish(); } };
        if (!handler.postDelayed(expiry, FEEDBACK_TAIL_MS)) close();
    }
    synchronized void ownerClosed(IBinder expected) { if (expected != null && expected.equals(owner)) close(); }
    synchronized void aborted(Object token) { if (session == token) close(); }
    synchronized void released(Object token) { if (session == token && !completed) finish(); }
    synchronized void flowEnded(SystemWindowAccess.Window ended) { if (window != null && window.sameTarget(ended)) close(); }
    synchronized void windowChanged(SystemWindowAccess.Window next) {
        if (layer != null && (window == null || !window.sameTarget(next))) close();
    }
    synchronized boolean active(Object token) { return layer != null && session == token; }
    private void finish() {
        completed = true; authorized = false;
        handler.removeCallbacks(expiry);
        fadeTo(0, this::close);
    }
    private void fadeTo(float target, Runnable finished) {
        if (animation != null) handler.removeCallbacks(animation);
        Layer expected = layer;
        float from = alpha;
        long started = SystemClock.uptimeMillis();
        animation = new Runnable() {
            @Override public void run() {
                synchronized (PaymentDimmer.this) {
                    if (layer != expected || expected == null) return;
                    long elapsed = SystemClock.uptimeMillis() - started;
                    float progress = Math.min(1f, elapsed / (float) FADE_MS);
                    float eased = progress * progress * (3 - 2 * progress);
                    try { expected.setAlpha(alpha = from + (target - from) * eased); }
                    catch (Exception failure) { close(); return; }
                    if (progress >= 1) {
                        animation = null;
                        if (finished != null) finished.run();
                    } else if (!handler.postDelayed(this, Math.min(16, FADE_MS - elapsed))) close();
                }
            }
        };
        if (!handler.post(animation)) close();
    }
    @Override public synchronized void close() {
        if (expiry != null) handler.removeCallbacks(expiry);
        if (animation != null) handler.removeCallbacks(animation);
        animation = null; alpha = 0;
        Layer previous = layer; layer = null; window = null; session = null; owner = null; expiry = null; completed = authorized = false;
        if (previous != null) previous.close();
    }

    private static final class NativeLayer implements Layer {
        private final Class<?> control = Class.forName("android.view.SurfaceControl");
        private Object surface, transaction, surfaceSession;
        NativeLayer(SystemWindowAccess.DimTarget target) throws Exception {
            if (target == null || target.bounds.isEmpty()) throw new IllegalArgumentException("Dim target required");
            try {
                if (Build.VERSION.SDK_INT >= 28) {
                    if (target.parent == null) throw new IllegalStateException("Dim parent unavailable");
                    Class<?> builderType = Class.forName("android.view.SurfaceControl$Builder");
                    Object builder;
                    if (Build.VERSION.SDK_INT == 28) {
                        Class<?> sessionType = Class.forName("android.view.SurfaceSession");
                        surfaceSession = sessionType.getConstructor().newInstance();
                        builder = builderType.getConstructor(sessionType).newInstance(surfaceSession);
                        Reflection.call(builder, "setSize", new Class<?>[]{int.class, int.class}, target.bounds.width(), target.bounds.height());
                        Reflection.call(builder, "setColorLayer", new Class<?>[]{boolean.class}, true);
                    } else {
                        builder = builderType.getConstructor().newInstance();
                        Reflection.call(builder, "setColorLayer");
                    }
                    Reflection.call(builder, "setName", new Class<?>[]{String.class}, "FingerprintPay - Payment dim");
                    Reflection.call(builder, "setParent", new Class<?>[]{control}, target.parent);
                    surface = Reflection.call(builder, "build");
                    transaction = Class.forName("android.view.SurfaceControl$Transaction").getConstructor().newInstance();
                    transaction.getClass().getMethod(Build.VERSION.SDK_INT == 28 ? "destroy" : "remove", control);
                    transaction.getClass().getMethod("close");
                    Reflection.call(transaction, "setColor", new Class<?>[]{control, float[].class}, surface, new float[]{0, 0, 0});
                    if (Build.VERSION.SDK_INT >= 31)
                        Reflection.call(transaction, "setTrustedOverlay", new Class<?>[]{control, boolean.class}, surface, true);
                    Reflection.call(transaction, "setAlpha", new Class<?>[]{control, float.class}, surface, 0f);
                    Reflection.call(transaction, "setLayer", new Class<?>[]{control, int.class}, surface, Integer.MAX_VALUE);
                    Reflection.call(transaction, "setWindowCrop", new Class<?>[]{control, Rect.class}, surface,
                            new Rect(0, 0, target.bounds.width(), target.bounds.height()));
                    Reflection.call(transaction, "show", new Class<?>[]{control}, surface);
                    Reflection.call(transaction, "apply");
                } else {
                    Class<?> sessionType = Class.forName("android.view.SurfaceSession");
                    surfaceSession = sessionType.getConstructor().newInstance();
                    int flags = control.getField("HIDDEN").getInt(null) | control.getField("FX_SURFACE_DIM").getInt(null);
                    surface = control.getConstructor(sessionType, String.class, int.class, int.class, int.class, int.class)
                            .newInstance(surfaceSession, "FingerprintPay - Payment dim", target.bounds.width(), target.bounds.height(), -1, flags);
                    control.getMethod("openTransaction").invoke(null);
                    try {
                        Reflection.call(surface, "setLayerStack", new Class<?>[]{int.class}, target.layerStack);
                        Reflection.call(surface, "setLayer", new Class<?>[]{int.class}, target.layer);
                        Reflection.call(surface, "setPosition", new Class<?>[]{float.class, float.class}, (float) target.bounds.left, (float) target.bounds.top);
                        Reflection.call(surface, "setAlpha", new Class<?>[]{float.class}, 0f);
                        Reflection.call(surface, "show");
                    } finally { control.getMethod("closeTransaction").invoke(null); }
                }
            } catch (Exception failure) { close(); throw failure; }
        }
        @Override public void setAlpha(float alpha) throws Exception {
            if (surface == null) throw new IllegalStateException("Dim surface removed");
            if (transaction != null) {
                Reflection.call(transaction, "setAlpha", new Class<?>[]{control, float.class}, surface, alpha);
                Reflection.call(transaction, "apply");
            } else {
                control.getMethod("openTransaction").invoke(null);
                try { Reflection.call(surface, "setAlpha", new Class<?>[]{float.class}, alpha); }
                finally { control.getMethod("closeTransaction").invoke(null); }
            }
        }
        @Override public void close() {
            Object previous = surface; surface = null;
            try {
                if (previous != null) {
                    if (transaction != null) {
                        Reflection.call(transaction, "hide", new Class<?>[]{control}, previous);
                        try { Reflection.call(transaction, Build.VERSION.SDK_INT == 28 ? "destroy" : "remove", new Class<?>[]{control}, previous); }
                        finally { Reflection.call(transaction, "apply"); }
                    } else Reflection.call(previous, "destroy");
                }
            } catch (Exception failure) { SystemBootstrap.reportUnavailable("dim-remove", failure); }
            finally {
                if (previous != null) try { Reflection.call(previous, "release"); } catch (Exception ignored) { }
                if (transaction != null) try { Reflection.call(transaction, "close"); } catch (Exception ignored) { }
                transaction = null;
                if (surfaceSession != null) try { Reflection.call(surfaceSession, "kill"); } catch (Exception ignored) { }
                surfaceSession = null;
            }
        }
    }
}
