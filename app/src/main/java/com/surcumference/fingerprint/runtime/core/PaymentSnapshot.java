package com.surcumference.fingerprint.runtime.core;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public final class PaymentSnapshot {
    public enum KeyCadence {
        CONSERVATIVE(60, 65), VERIFIED_NATIVE(4, 8), EDITABLE(8, 12);
        public final int minimumMillis, maximumMillis;
        KeyCadence(int minimum, int maximum) { minimumMillis = minimum; maximumMillis = maximum; }
    }
    public enum InputState { EMPTY, NONEMPTY, UNKNOWN }

    public static final class Key {
        public final String view;
        public final int left, top, right, bottom, keyCode, metaState;

        public Key(String view, int left, int top, int right, int bottom) {
            if (view == null || view.isEmpty() || left < 0 || top < 0 || right <= left || bottom <= top)
                throw new IllegalArgumentException("Invalid key bounds");
            this.view = view;
            this.left = left; this.top = top; this.right = right; this.bottom = bottom;
            keyCode = metaState = 0;
        }

        private Key(String view, int keyCode, int metaState) {
            if (view == null || view.isEmpty() || keyCode < 1 || keyCode > 288 || (metaState & ~1) != 0)
                throw new IllegalArgumentException("Invalid character key");
            this.view = view; this.keyCode = keyCode; this.metaState = metaState;
            left = top = right = bottom = 0;
        }

        public static Key character(String view, int keyCode, int metaState) { return new Key(view, keyCode, metaState); }
        public boolean editable() { return keyCode != 0; }

        public boolean overlaps(Key other) {
            if (editable() || other.editable()) return false;
            return left < other.right && other.left < right && top < other.bottom && other.top < bottom;
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Key)) return false;
            Key key = (Key) other;
            return view.equals(key.view) && left == key.left && top == key.top
                    && right == key.right && bottom == key.bottom && keyCode == key.keyCode && metaState == key.metaState;
        }

        @Override public int hashCode() { return 31 * (31 * view.hashCode() + keyCode) + metaState; }
    }

    public final WindowIdentity window;
    public final String container;
    public final long capturedAt, inputRevision, credentialVersion;
    public final InputState input;
    public final int inputLength;
    public final KeyCadence cadence;
    public final Key keyboard, confirmation, backspace;
    public final Map<Character, Key> keys;
    public final boolean inputIdentified;
    public final boolean portrait, floating;

    public PaymentSnapshot(WindowIdentity window, String container, long capturedAt,
                           long inputRevision, long credentialVersion, InputState input,
                           Map<Character, Key> keys, boolean portrait, boolean floating) {
        this(window, container, capturedAt, inputRevision, credentialVersion, input, keys, portrait, floating, -1);
    }
    public PaymentSnapshot(WindowIdentity window, String container, long capturedAt,
                           long inputRevision, long credentialVersion, InputState input,
                           Map<Character, Key> keys, boolean portrait, boolean floating, int inputLength) {
        this(window, container, capturedAt, inputRevision, credentialVersion, input, keys, portrait, floating,
                inputLength, KeyCadence.CONSERVATIVE);
    }
    public PaymentSnapshot(WindowIdentity window, String container, long capturedAt,
                           long inputRevision, long credentialVersion, InputState input,
                           Map<Character, Key> keys, boolean portrait, boolean floating, int inputLength, KeyCadence cadence) {
        this(window, container, capturedAt, inputRevision, credentialVersion, input, keys, portrait, floating, inputLength, cadence, null);
    }
    public PaymentSnapshot(WindowIdentity window, String container, long capturedAt,
                           long inputRevision, long credentialVersion, InputState input,
                           Map<Character, Key> keys, boolean portrait, boolean floating, int inputLength, KeyCadence cadence, Key keyboard) {
        this(window, container, capturedAt, inputRevision, credentialVersion, input, keys, portrait, floating, inputLength, cadence, keyboard, null);
    }
    public PaymentSnapshot(WindowIdentity window, String container, long capturedAt,
                           long inputRevision, long credentialVersion, InputState input,
                           Map<Character, Key> keys, boolean portrait, boolean floating, int inputLength, KeyCadence cadence, Key keyboard, Key confirmation) {
        this(window, container, capturedAt, inputRevision, credentialVersion, input, keys, portrait, floating,
                inputLength, cadence, keyboard, confirmation, null);
    }

    public PaymentSnapshot(WindowIdentity window, String container, long capturedAt,
                           long inputRevision, long credentialVersion, InputState input,
                           Map<Character, Key> keys, boolean portrait, boolean floating, int inputLength,
                           KeyCadence cadence, Key keyboard, Key confirmation, Key backspace) {
        this(window, container, capturedAt, inputRevision, credentialVersion, input, keys, portrait, floating,
                inputLength, cadence, keyboard, confirmation, backspace, inputLength >= 0 || input == InputState.NONEMPTY);
    }

    public PaymentSnapshot(WindowIdentity window, String container, long capturedAt,
                           long inputRevision, long credentialVersion, InputState input,
                           Map<Character, Key> keys, boolean portrait, boolean floating, int inputLength,
                           KeyCadence cadence, Key keyboard, Key confirmation, Key backspace, boolean inputIdentified) {
        if (window == null || container == null || container.isEmpty() || capturedAt < 0
                || inputRevision < 0 || credentialVersion < 0 || input == null || keys == null || inputLength < -1
                || cadence == null || confirmation != null && (cadence != KeyCadence.EDITABLE || confirmation.editable())
                || inputLength >= 0 && (input == InputState.UNKNOWN || (input == InputState.EMPTY) != (inputLength == 0)))
            throw new IllegalArgumentException("Invalid payment snapshot");
        Set<String> views = new HashSet<>();
        Set<Key> events = new HashSet<>();
        String editable = null;
        Map<Character, Key> copy = new HashMap<>();
        for (Map.Entry<Character, Key> entry : keys.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null
                    || (entry.getValue().editable() ? !events.add(entry.getValue()) : !views.add(entry.getValue().view)))
                throw new IllegalArgumentException("Ambiguous character mapping");
            Key key = entry.getValue();
            if (key.editable()) {
                if (cadence != KeyCadence.EDITABLE || keyboard == null || keyboard.editable()
                        || editable != null && !editable.equals(key.view)) throw new IllegalArgumentException("Invalid editable input");
                editable = key.view;
            } else if (cadence == KeyCadence.EDITABLE) throw new IllegalArgumentException("Mixed input channels");
            for (Key existing : copy.values()) if (existing.overlaps(entry.getValue()))
                throw new IllegalArgumentException("Overlapping character mapping");
            copy.put(entry.getKey(), entry.getValue());
        }
        this.window = window;
        this.container = container;
        this.capturedAt = capturedAt;
        this.inputRevision = inputRevision;
        this.credentialVersion = credentialVersion;
        this.input = input; this.inputLength = inputLength;
        this.inputIdentified = inputIdentified;
        this.cadence = cadence; this.keyboard = keyboard; this.confirmation = confirmation;
        if (backspace != null && (backspace.editable()
                || keyboard == null || !within(backspace, keyboard))) backspace = null;
        for (Key key : copy.values()) {
            if (backspace != null && backspace.overlaps(key)) backspace = null;
        }
        this.backspace = backspace;
        this.keys = Collections.unmodifiableMap(copy);
        this.portrait = portrait;
        this.floating = floating;
    }

    public boolean samePage(PaymentSnapshot other) {
        return other != null && window.equals(other.window) && container.equals(other.container)
                && credentialVersion == other.credentialVersion && inputRevision == other.inputRevision
                && cadence == other.cadence;
    }

    public boolean stableWith(PaymentSnapshot other) {
        return samePage(other) && java.util.Objects.equals(keyboard, other.keyboard)
                && java.util.Objects.equals(confirmation, other.confirmation) && keys.equals(other.keys)
                && (cadence != KeyCadence.EDITABLE || input == other.input && inputLength == other.inputLength)
                && portrait == other.portrait && floating == other.floating;
    }

    int backspacePresses(int passwordLength) {
        int limit = cadence == KeyCadence.EDITABLE ? 64 : 6;
        if (backspace == null || !inputIdentified || input == InputState.EMPTY) return 0;
        int count = inputLength >= 0 ? inputLength : cadence == KeyCadence.EDITABLE ? passwordLength : limit;
        return Math.min(count, Math.min(limit, 256 - passwordLength));
    }

    public boolean canRefreshAfterAuthentication(PaymentSnapshot other) {
        if (other == null || !window.equals(other.window) || credentialVersion != other.credentialVersion
                || portrait != other.portrait || floating != other.floating)
            return false;
        if (cadence == KeyCadence.EDITABLE || other.cadence == KeyCadence.EDITABLE) {
            return samePage(other) && keyboard != null && other.keyboard != null && keyboard.view.equals(other.keyboard.view)
                    && confirmation != null && other.confirmation != null && confirmation.view.equals(other.confirmation.view)
                    && keys.equals(other.keys) && !other.confirmation.overlaps(other.keyboard)
                    && sameOrder(confirmation, keyboard, other.confirmation, other.keyboard);
        }
        return completeNumericKeypad() && other.completeNumericKeypad();
    }

    private boolean completeNumericKeypad() {
        if (keys.size() != 10) return false;
        for (char digit = '0'; digit <= '9'; digit++) {
            Key key = keys.get(digit);
            if (key == null || keyboard != null && !within(key, keyboard)) return false;
        }
        return true;
    }

    private static boolean within(Key key, Key keyboard) {
        return key.left >= keyboard.left && key.right <= keyboard.right
                && key.top >= keyboard.top && key.bottom <= keyboard.bottom;
    }

    public boolean sameRelativePaymentLayout(PaymentSnapshot other) {
        if (!canRefreshAfterAuthentication(other)) return false;
        if (cadence == KeyCadence.EDITABLE) return true;
        for (char digit = '0'; digit <= '9'; digit++) {
            Key before = keys.get(digit), after = other.keys.get(digit);
            for (char next = (char)(digit + 1); next <= '9'; next++) {
                if (!sameOrder(before, keys.get(next), after, other.keys.get(next))) return false;
            }
        }
        return true;
    }

    public boolean stillCoversControlCenters(PaymentSnapshot latest) {
        if (!sameRelativePaymentLayout(latest)) return false;
        if (cadence == KeyCadence.EDITABLE) return coversCenter(confirmation, latest.confirmation);
        for (Map.Entry<Character, Key> entry : keys.entrySet()) {
            if (!coversCenter(entry.getValue(), latest.keys.get(entry.getKey()))) return false;
        }
        return true;
    }

    private static boolean coversCenter(Key before, Key after) {
        int x = after.left + (after.right - after.left) / 2, y = after.top + (after.bottom - after.top) / 2;
        return x >= before.left && x < before.right && y >= before.top && y < before.bottom;
    }

    private static boolean sameOrder(Key first, Key next, Key current, Key currentNext) {
        return !reversed(first.left, first.right, next.left, next.right,
                         current.left, current.right, currentNext.left, currentNext.right)
                && !reversed(first.top, first.bottom, next.top, next.bottom,
                             current.top, current.bottom, currentNext.top, currentNext.bottom);
    }

    private static boolean reversed(int left, int right, int nextLeft, int nextRight,
                                    int currentLeft, int currentRight, int currentNextLeft, int currentNextRight) {
        return right <= nextLeft && currentNextRight <= currentLeft
                || nextRight <= left && currentRight <= currentNextLeft;
    }
}
