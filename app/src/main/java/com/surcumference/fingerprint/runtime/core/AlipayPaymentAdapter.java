package com.surcumference.fingerprint.runtime.core;

import com.surcumference.fingerprint.runtime.bridge.AlipayWindow;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public final class AlipayPaymentAdapter implements PaymentAdapter {
    @Override public Candidate recognize(String pkg, long version, String activity, ViewTree tree, Map<String, Character> labels) {
        if (!AlipayWindow.matches(pkg, activity) || tree == null || labels == null) return null;
        int keyboard = -1, numbers = -1;
        for (int i = 0; i < tree.nodes.size(); i++) {
            ViewTree.Node node = tree.nodes.get(i);
            if (tree.bounds(i) == null) continue;
            if (node.type.equals("com.alipay.android.app.safepaybase.alikeyboard.AlipayKeyboard")) {
                if (keyboard >= 0) return null;
                keyboard = i;
            }
            if (node.type.endsWith(".AUNumberKeyboardView")) {
                if (numbers >= 0) return null;
                numbers = i;
            }
        }
        if (keyboard < 0) keyboard = numbers;
        if (keyboard < 0 || numbers >= 0 && !tree.descendant(numbers, keyboard)) return null;
        Set<String> controls = new HashSet<>();
        for (int i = 0; i < tree.nodes.size(); i++) if (tree.descendant(i, keyboard) && tree.key(i) != null)
            controls.add(id(tree.nodes.get(i)));
        boolean longForm = controls.contains("key_enter") && (controls.contains("key_123") || controls.contains("key_ABC"));
        if (longForm) {
            String input = null;
            for (int i = 0; i < tree.nodes.size(); i++) {
                ViewTree.Node node = tree.nodes.get(i);
                if (!tree.visible(i) || !(node.type.equals("com.flybird.FBBorderInput")
                        || "input_et_password".equals(id(node)) && node.type.equals("android.widget.EditText"))) continue;
                if (input != null || !node.flag("focus:isFocused") || tree.key(i) == null) return null;
                input = node.address;
            }
            return input == null || !controls.contains("key_del1") ? null : new Candidate(input,
                    tree.nodes.get(keyboard).address, Collections.emptyMap(), Collections.emptySet(), false, input, tree.bounds(keyboard));
        }
        Map<Character, PaymentSnapshot.Key> keys = new HashMap<>();
        for (String prefix : new String[]{"au_num_", "key_num_"}) {
            Map<Character, PaymentSnapshot.Key> observed = new HashMap<>();
            for (int i = 0; i < tree.nodes.size(); i++) {
                ViewTree.Node node = tree.nodes.get(i);
                String id = id(node);
                if (!tree.descendant(i, keyboard) || !id.startsWith(prefix) || id.length() != prefix.length() + 1) continue;
                char character = id.charAt(prefix.length());
                if (character < '0' || character > '9') continue;
                PaymentSnapshot.Key key = tree.key(i);
                if (key != null && observed.put(character, key) != null) return null;
            }
            if (!observed.isEmpty()) {
                if (!keys.isEmpty() || observed.size() != 10) return null;
                keys = observed;
            }
        }
        if (keys.size() != 10) return null;
        boolean hasLabels = false;
        for (PaymentSnapshot.Key key : keys.values()) hasLabels |= labels.containsKey(key.view);
        // This ID contract belongs to the sampled Alipay release, not to unrelated host version numbers.
        if ("com.eg.android.AlipayGphone".equals(pkg) && version == 212310 && !hasLabels)
            return candidate(tree, keyboard, keys, Collections.emptySet());
        Map<Character, PaymentSnapshot.Key> mapped = new HashMap<>();
        Set<String> missing = new HashSet<>();
        for (PaymentSnapshot.Key key : keys.values()) {
            if (!labels.containsKey(key.view)) { missing.add(key.view); continue; }
            Character character = labels.get(key.view);
            if (character == null || character < '0' || character > '9' || mapped.put(character, key) != null) return null;
        }
        return candidate(tree, keyboard, mapped, missing);
    }

    private static String id(ViewTree.Node node) { return node.resource.substring(node.resource.lastIndexOf('/') + 1); }
    private static Candidate candidate(ViewTree tree, int keyboard, Map<Character, PaymentSnapshot.Key> keys, Set<String> missing) {
        return new Candidate(tree.nodes.get(0).address, tree.nodes.get(keyboard).address, keys, missing);
    }
}
