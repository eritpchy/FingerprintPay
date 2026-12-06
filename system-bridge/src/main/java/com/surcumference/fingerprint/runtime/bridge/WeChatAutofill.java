package com.surcumference.fingerprint.runtime.bridge;

import android.app.ActivityManager;
import android.app.assist.AssistStructure;
import android.content.ComponentName;
import android.graphics.Rect;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.service.autofill.FillRequest;
import android.text.InputType;
import android.util.Log;
import android.view.View;
import android.view.autofill.AutofillValue;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class WeChatAutofill {
    private static final String PACKAGE = WeChatParallelCapture.PACKAGE;
    private static final String PAYMENT_ACTIVITY = "com.tencent.mm.framework.app.UIPageFragmentActivity";
    private static final String KEY_PREFIX = "tenpay_keyboard_";
    private static final int MAX_CAPTURE_MILLIS = 2500;
    private static final ThreadPoolExecutor CAPTURE = new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> new Thread(task, "FingerprintPay-autofill"));

    private WeChatAutofill() { }

    static final class Capture {
        final SystemWindowAccess.Window target;
        final long generation;
        private final long started = SystemClock.elapsedRealtime();
        private final CaptureProgress progress = new CaptureProgress();
        private final FutureTask<Bundle> task;

        Capture(SystemWindowAccess windows, SystemWindowAccess.Window target, long generation) {
            this.target = target;
            this.generation = generation;
            task = new FutureTask<>(() -> capture(windows, target, progress, started));
        }

        Bundle await() throws InterruptedException {
            try {
                if (task.isCancelled()) throw new CancellationException();
                CAPTURE.execute(task);
                long remaining = MAX_CAPTURE_MILLIS - (SystemClock.elapsedRealtime() - started);
                if (remaining <= 0) throw new TimeoutException();
                Bundle result = task.get(remaining, TimeUnit.MILLISECONDS);
                if (SystemClock.elapsedRealtime() - started >= MAX_CAPTURE_MILLIS) throw new TimeoutException();
                return result;
            } catch (RejectedExecutionException busy) {
                logUnavailable("busy", progress, started);
            } catch (CancellationException canceled) {
                logUnavailable("canceled", progress, started);
            } catch (TimeoutException deadline) {
                logUnavailable("deadline", progress, started);
            } catch (ExecutionException failed) {
                logUnavailable(failed.getCause().getClass().getSimpleName(), progress, started);
            } finally {
                cancel();
            }
            return null;
        }

        void cancel() { task.cancel(true); }
    }

    private static Bundle capture(SystemWindowAccess windows, SystemWindowAccess.Window target,
                                  CaptureProgress progress, long started) throws Exception {
        CompletableFuture<Bundle> data = new CompletableFuture<>();
        try {
            IBinder token = windows.activityToken(target);
            if (token == null) {
                logUnavailable("missing-token", progress, started);
                return null;
            }
            progress.step = "request";
            if (!request(token, data)) {
                logUnavailable("rejected", progress, started);
                return null;
            }
            progress.step = "callback";
            Bundle extras = data.get();
            boolean hasStructure = extras != null && extras.containsKey("structure");
            Log.d("FingerprintPay", "FP320-AUTOFILL-CALLBACK structure=" + hasStructure
                    + " elapsedMs=" + (SystemClock.elapsedRealtime() - started));
            if (!hasStructure) {
                logUnavailable("no-structure", progress, started);
                return null;
            }
            progress.step = "structure";
            Bundle result = decode(windows, target, token, extras, progress);
            if (result == null) logUnavailable("incomplete", progress, started);
            return result;
        } finally {
            data.cancel(false);
        }
    }

    private static final class CaptureProgress {
        volatile String step = "activity-token";
    }

    private static void logUnavailable(String result, CaptureProgress progress, long started) {
        Log.i("FingerprintPay", "FP320-AUTOFILL-UNAVAILABLE result=" + result + " step=" + progress.step
                + " elapsedMs=" + (SystemClock.elapsedRealtime() - started));
    }

    private static boolean request(IBinder token, CompletableFuture<Bundle> data) throws ReflectiveOperationException {
        boolean oreo = Build.VERSION.SDK_INT < 28;
        boolean legacyManager = Build.VERSION.SDK_INT < 29;
        Class<?> receiverType = Class.forName(oreo ? "com.android.internal.os.IResultReceiver" : "android.app.IAssistDataReceiver");
        Class<?> contract = Class.forName(legacyManager ? "android.app.IActivityManager" : "android.app.IActivityTaskManager");
        Class<?> manager = legacyManager ? ActivityManager.class : Class.forName("android.app.ActivityTaskManager");
        Object service = manager.getMethod("getService").invoke(null);
        Object callback = oreo ? resultReceiver(receiverType, data) : receiver(receiverType, data);
        return Boolean.TRUE.equals(contract.getMethod("requestAutofillData", receiverType, Bundle.class, IBinder.class, int.class)
                .invoke(service, callback, Bundle.EMPTY, token, FillRequest.FLAG_MANUAL_REQUEST));
    }

    private static Object resultReceiver(Class<?> type, CompletableFuture<Bundle> data) throws ReflectiveOperationException {
        ResultReceiver receiver = new ResultReceiver(null) {
            @Override protected void onReceiveResult(int resultCode, Bundle extras) { data.complete(extras); }
        };
        Parcel parcel = Parcel.obtain();
        try {
            receiver.writeToParcel(parcel, 0);
            parcel.setDataPosition(0);
            return Class.forName(type.getName() + "$Stub").getMethod("asInterface", IBinder.class)
                    .invoke(null, parcel.readStrongBinder());
        } finally {
            parcel.recycle();
        }
    }

    private static Bundle decode(SystemWindowAccess windows, SystemWindowAccess.Window target, IBinder token,
                                 Bundle extras, CaptureProgress progress) throws ReflectiveOperationException {
        AssistStructure structure = extras == null ? null : extras.getParcelable("structure");
        ComponentName activity = target.activity.contains("/") ? ComponentName.unflattenFromString(target.activity)
                : new ComponentName(PACKAGE, target.activity);
        if (structure == null || activity == null || !activity.equals(structure.getActivityComponent())) return null;
        boolean compatibleActivity = PAYMENT_ACTIVITY.equals(activity.getClassName());
        Summary summary = new Summary(target.frame(), compatibleActivity);
        int windowsCount = structure.getWindowNodeCount();
        if (windowsCount > 16) return null;
        progress.step = "controls";
        for (int i = 0; i < windowsCount; i++) {
            AssistStructure.WindowNode window = structure.getWindowNodeAt(i);
            if (window.getDisplayId() == target.displayId)
                summary.visit(window.getRootViewNode(), window.getLeft(), window.getTop(), false, false, true, 0);
        }
        Bundle result = summary.result();
        if (result == null) return null;
        progress.step = "activity-after";
        if (!token.equals(windows.activityToken(target))) return null;
        return result;
    }

    private static IInterface receiver(Class<?> type, CompletableFuture<Bundle> data) {
        String descriptor = type.getName();
        Binder endpoint = new Binder() {
            @Override protected boolean onTransact(int code, Parcel parcel, Parcel reply, int flags)
                    throws android.os.RemoteException {
                if (code != IBinder.FIRST_CALL_TRANSACTION) return super.onTransact(code, parcel, reply, flags);
                parcel.enforceInterface(descriptor);
                if (!data.isDone()) data.complete(parcel.readInt() == 0 ? null : Bundle.CREATOR.createFromParcel(parcel));
                return true;
            }
        };
        IInterface callback = (IInterface) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "asBinder": return endpoint;
                        case "onHandleAssistData": data.complete((Bundle) args[0]); return null;
                        case "onHandleAssistScreenshot": return null;
                        case "equals": return proxy == args[0];
                        case "hashCode": return System.identityHashCode(proxy);
                        case "toString": return descriptor;
                        default: throw new UnsupportedOperationException(method.getName());
                    }
                });
        endpoint.attachInterface(callback, descriptor);
        return callback;
    }

    private static final class PasswordCandidate {
        final AssistStructure.ViewNode node;
        final int window;

        PasswordCandidate(AssistStructure.ViewNode node, int window) {
            this.node = node;
            this.window = window;
        }
    }

    private static final class Summary {
        private final Rect frame;
        private final boolean compatibleActivity;
        private final Rect[] digits = new Rect[10];
        private final boolean[] resources = new boolean[10];
        private final ArrayList<PasswordCandidate> candidates = new ArrayList<>();
        private Rect keyboard;
        private String keyboardId;
        private int window, keyboardWindow;
        private boolean keyboardUntransformed, keysUntransformed = true;
        private int visited;
        private boolean ambiguous;

        Summary(Rect frame, boolean compatibleActivity) {
            this.frame = frame;
            this.compatibleActivity = compatibleActivity;
        }

        void visit(AssistStructure.ViewNode node, int left, int top, boolean insideKeyboard,
                   boolean insidePasswordForm, boolean untransformed, int depth) {
            if (node == null || depth > 64 || ++visited > 8192) throw new IllegalArgumentException("Invalid Autofill tree");
            if (node.getVisibility() != View.VISIBLE) return;
            if (depth == 0) window++;
            if (compatibleActivity && untransformed) {
                android.graphics.Matrix transform = node.getTransformation();
                untransformed = transform == null || transform.isIdentity();
            }
            int x = Math.addExact(left, node.getLeft()), y = Math.addExact(top, node.getTop());
            String id = node.getIdEntry();
            String type = node.getClassName();
            insidePasswordForm |= type != null && type.endsWith(".EditHintPasswdView");
            if ("tenpay_num_keyboard".equals(id)) {
                if (keyboard != null) ambiguous = true;
                keyboard = bounds(node, x, y);
                keyboardId = identity(node);
                keyboardWindow = window;
                keyboardUntransformed = untransformed;
                insideKeyboard = true;
            } else if (insideKeyboard && id != null && id.startsWith(KEY_PREFIX) && id.length() == KEY_PREFIX.length() + 1) {
                int resourceDigit = id.charAt(KEY_PREFIX.length()) - '0';
                if (resourceDigit >= 0 && resourceDigit < 10 && node.isEnabled() && node.isClickable()) {
                    int label = digitLabel(node, 0);
                    if (label < 0 || resources[resourceDigit] || digits[label] != null) ambiguous = true;
                    else {
                        resources[resourceDigit] = true;
                        digits[label] = bounds(node, x, y);
                        keysUntransformed &= untransformed;
                    }
                }
            } else if (!insideKeyboard && node.isEnabled() && !node.isAssistBlocked()) {
                recordPasswordCandidate(node, type, insidePasswordForm);
            }
            int childLeft = Math.subtractExact(x, node.getScrollX()), childTop = Math.subtractExact(y, node.getScrollY());
            for (int i = 0; i < node.getChildCount(); i++)
                visit(node.getChildAt(i), childLeft, childTop, insideKeyboard, insidePasswordForm, untransformed, depth + 1);
        }

        private void recordPasswordCandidate(AssistStructure.ViewNode node, String type, boolean insidePasswordForm) {
            int inputType = node.getInputType();
            boolean editText = "android.widget.EditText".equals(type) && passwordType(inputType);
            boolean nativeForm = insidePasswordForm && (editText
                    || type != null && type.endsWith(".TenpaySecureEditText"));
            boolean autofillField = compatibleActivity && editText && node.getAutofillType() == View.AUTOFILL_TYPE_TEXT;
            if (nativeForm || autofillField)
                candidates.add(new PasswordCandidate(node, window));
        }

        private PasswordCandidate selectPasswordCandidate() {
            for (PasswordCandidate candidate : candidates) {
                if (candidate.window == keyboardWindow && candidate.node.getAutofillId() != null) return candidate;
            }
            return null;
        }

        Bundle result() {
            if (ambiguous || keyboard == null || keyboard.isEmpty() || !frame.contains(keyboard) || keyboardId == null)
                return null;
            Bundle result = new Bundle();
            for (int i = 0; i < digits.length; i++) {
                Rect digit = digits[i];
                if (digit == null || digit.isEmpty() || !keyboard.contains(digit)) return null;
                for (int j = 0; j < i; j++) if (Rect.intersects(digit, digits[j])) return null;
                result.putParcelable(Integer.toString(i), digit);
            }
            if (!keyboardUntransformed || !keysUntransformed) return null;
            PasswordCandidate selected = selectPasswordCandidate();
            if (selected == null) return null;
            String inputId = identity(selected.node);
            int inputLength = textLength(selected.node);
            if (inputId == null || inputLength < 0 || inputLength > 6) return null;
            result.putString("keyboardId", keyboardId);
            result.putParcelable("keyboard", keyboard);
            result.putString("inputId", inputId);
            result.putInt("length", inputLength);
            return result;
        }

        private static int textLength(AssistStructure.ViewNode node) {
            AutofillValue value = node.getAutofillValue();
            return value != null && value.isText() ? value.getTextValue().length() : -1;
        }

        private static int digitLabel(AssistStructure.ViewNode node, int depth) {
            if (node == null || node.getVisibility() != View.VISIBLE) return -1;
            if (depth > 8) return -2;
            int found = digit(node.getText());
            int description = digit(node.getContentDescription());
            if (found >= 0 && description >= 0 && found != description) return -2;
            if (found < 0) found = description;
            for (int i = 0; i < node.getChildCount(); i++) {
                int child = digitLabel(node.getChildAt(i), depth + 1);
                if (child == -2 || child >= 0 && found >= 0 && child != found) return -2;
                if (child >= 0) found = child;
            }
            return found;
        }

        private static int digit(CharSequence label) {
            if (label == null || label.length() != 1) return -1;
            int value = label.charAt(0) - '0';
            return value >= 0 && value < 10 ? value : -1;
        }

        private static boolean passwordType(int inputType) {
            int type = inputType & (InputType.TYPE_MASK_CLASS | InputType.TYPE_MASK_VARIATION);
            return type == (InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD)
                    || type == (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD)
                    || type == InputType.TYPE_TEXT_VARIATION_PASSWORD;
        }

        private static Rect bounds(AssistStructure.ViewNode node, int x, int y) {
            return new Rect(x, y, Math.addExact(x, node.getWidth()), Math.addExact(y, node.getHeight()));
        }

        private static String identity(AssistStructure.ViewNode node) {
            return node.getAutofillId() == null ? null : node.getAutofillId().toString();
        }
    }
}
