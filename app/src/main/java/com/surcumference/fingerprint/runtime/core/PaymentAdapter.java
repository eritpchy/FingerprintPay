package com.surcumference.fingerprint.runtime.core;

import java.util.Map;
import java.util.Set;

public interface PaymentAdapter {
    final class Candidate {
        public final String container, keyboard, editable;
        public final PaymentSnapshot.Key keyboardBounds;
        public final Map<Character, PaymentSnapshot.Key> keys;
        public final Set<String> missingLabels;
        public final boolean stableIds;

        public Candidate(String container, String keyboard, Map<Character, PaymentSnapshot.Key> keys, Set<String> missingLabels) {
            this(container, keyboard, keys, missingLabels, false);
        }

        public Candidate(String container, String keyboard, Map<Character, PaymentSnapshot.Key> keys, Set<String> missingLabels, boolean stableIds) {
            this(container, keyboard, keys, missingLabels, stableIds, null, null);
        }

        public Candidate(String container, String keyboard, Map<Character, PaymentSnapshot.Key> keys,
                         Set<String> missingLabels, boolean stableIds, String editable, PaymentSnapshot.Key keyboardBounds) {
            this.container = container; this.editable = editable; this.keyboardBounds = keyboardBounds;
            this.keyboard = keyboard;
            this.keys = java.util.Collections.unmodifiableMap(new java.util.HashMap<>(keys));
            this.missingLabels = java.util.Collections.unmodifiableSet(new java.util.HashSet<>(missingLabels));
            this.stableIds = stableIds;
        }

        public boolean mapped() { return editable != null && keyboardBounds != null || missingLabels.isEmpty() && !keys.isEmpty(); }
        public PaymentSnapshot.KeyCadence keyCadence() {
            if (editable != null) return PaymentSnapshot.KeyCadence.EDITABLE;
            if (stableIds) return PaymentSnapshot.KeyCadence.VERIFIED_NATIVE;
            if (keys.size() != 10 || !missingLabels.isEmpty()) return PaymentSnapshot.KeyCadence.CONSERVATIVE;
            for (char digit = '0'; digit <= '9'; digit++) if (!keys.containsKey(digit)) return PaymentSnapshot.KeyCadence.CONSERVATIVE;
            return PaymentSnapshot.KeyCadence.VERIFIED_NATIVE;
        }
    }

    Candidate recognize(String packageName, long versionCode, String activity, ViewTree tree,
                        Map<String, Character> labels);
}
