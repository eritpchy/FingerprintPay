package com.surcumference.fingerprint.runtime.core;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class UnionPayKeyLabels {
    public static final class Label {
        public final char digit;
        public final int left, top, right, bottom;
        public Label(char digit, int left, int top, int right, int bottom) {
            this.digit = digit; this.left = left; this.top = top; this.right = right; this.bottom = bottom;
        }
    }

    private UnionPayKeyLabels() { }

    public static Map<String, Character> match(ViewTree tree, List<Label> labels) throws IOException {
        if (tree == null || labels == null || labels.size() != 10) throw invalid();
        List<PaymentSnapshot.Key> keys = new ArrayList<>();
        for (int i = 0; i < tree.nodes.size(); i++) {
            ViewTree.Node node = tree.nodes.get(i);
            if (!tree.visible(i) || !"androidx.appcompat.widget.AppCompatTextView".equals(node.type)
                    || !node.resource.endsWith("/digital_item")) continue;
            boolean keyboard = false;
            for (int at = node.parent; at >= 0; at = tree.nodes.get(at).parent)
                if ("com.unionpay.widget.UPSecretKeyBoard".equals(tree.nodes.get(at).type)) keyboard = true;
            if (!keyboard) continue;
            PaymentSnapshot.Key key = tree.key(i);
            if (key == null) throw invalid();
            keys.add(key);
        }
        if (keys.size() != 10) throw invalid();
        Map<String, Character> matched = new HashMap<>();
        Set<Character> digits = new HashSet<>();
        Set<String> bounds = new HashSet<>();
        for (Label label : labels) {
            if (label.digit < '0' || label.digit > '9' || !digits.add(label.digit)
                    || label.right <= label.left || label.bottom <= label.top) throw invalid();
            String rectangle = label.left + ":" + label.top + ":" + label.right + ":" + label.bottom;
            if (!bounds.add(rectangle)) throw invalid();
            PaymentSnapshot.Key found = null;
            for (PaymentSnapshot.Key key : keys)
                if (key.left == label.left && key.top == label.top && key.right == label.right && key.bottom == label.bottom) {
                    if (found != null) throw invalid();
                    found = key;
                }
            if (found == null || matched.put(found.view, label.digit) != null) throw invalid();
        }
        if (matched.size() != 10) throw invalid();
        return Collections.unmodifiableMap(matched);
    }

    private static IOException invalid() { return new IOException("UnionPay accessibility keys do not match the native window"); }
}
