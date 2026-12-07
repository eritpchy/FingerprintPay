package com.surcumference.fingerprint.runtime.bridge;

import android.graphics.Rect;
import android.os.IBinder;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

final class SystemPromptDim {
    private static final String DISPLAY_DIM = "Dim Layer for - Display ";
    private static final long FALLBACK_SETTLE_MS = 300;

    enum State { CLEAR, BLOCKING, UNAVAILABLE }

    private SystemPromptDim() { }

    static boolean mustWait(State state, long restoredMillis) {
        return state == State.BLOCKING || state == State.UNAVAILABLE && restoredMillis < FALLBACK_SETTLE_MS;
    }

    static State inspect(SystemWindowAccess.Window payment) {
        final Rect frame = payment.frame();
        AtomicReference<State> result = new AtomicReference<>();
        Consumer<List<?>> listener = layers -> {
            if (result.get() != null) return;
            try {
                result.compareAndSet(null, classify(layers, payment.token, payment.displayId, frame));
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                result.compareAndSet(null, State.UNAVAILABLE);
            }
        };
        try {
            Object windows = Class.forName("android.window.WindowInfosListenerForTest").getConstructor().newInstance();
            Class<?>[] signature = {Consumer.class};
            try {
                // Registration supplies the current input-window stack before returning.
                Reflection.call(windows, "addWindowInfosListener", signature, listener);
            } finally {
                Reflection.call(windows, "removeWindowInfosListener", signature, listener);
            }
            State state = result.get();
            return state == null ? State.UNAVAILABLE : state;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return State.UNAVAILABLE;
        }
    }

    static State classify(List<?> layers, IBinder token, int display, Rect frame)
            throws ReflectiveOperationException {
        boolean dimAbove = false;
        for (Object layer : layers) {
            if (!Integer.valueOf(display).equals(Reflection.field(layer, "displayId"))) continue;
            if (!Boolean.TRUE.equals(Reflection.field(layer, "isVisible"))) continue;
            if (token.equals(Reflection.field(layer, "windowToken"))) {
                return dimAbove ? State.BLOCKING : State.CLEAR;
            }
            Object name = Reflection.field(layer, "name");
            if (name instanceof String && ((String) name).startsWith(DISPLAY_DIM)
                    && !Boolean.TRUE.equals(Reflection.field(layer, "isTrustedOverlay"))
                    && Rect.intersects(frame, (Rect) Reflection.field(layer, "bounds"))) {
                dimAbove = true;
            }
        }
        return State.UNAVAILABLE;
    }
}
