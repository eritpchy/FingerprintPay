package com.surcumference.fingerprint.runtime.core;

import com.surcumference.fingerprint.runtime.bridge.AlipayWindow;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public final class AlipayPaymentAdapter implements PaymentAdapter {
    private static final String KEYBOARD = "com.alipay.android.app.safepaybase.alikeyboard.AlipayKeyboard";

    static boolean longPasswordStageHidden(ViewTree tree) {
        int keyboard = -1;
        boolean retainedInput = false;
        for (int i = 0; i < tree.nodes.size(); i++) {
            ViewTree.Node node = tree.nodes.get(i);
            if (KEYBOARD.equals(node.type)) {
                if (keyboard >= 0 || !explicitlyHidden(node)) return false;
                keyboard = i;
            }
            if (passwordField(node) && node.number("layout:width", 0) > 0 && node.number("layout:height", 0) > 0) {
                if (node.flag("focus:isFocused")) return false;
                retainedInput = true;
            }
        }
        if (!retainedInput || keyboard < 0) return false;
        Set<String> keys = new HashSet<>();
        for (int i = keyboard + 1; i < tree.nodes.size() && tree.descendant(i, keyboard); i++)
            keys.add(id(tree.nodes.get(i)));
        return longForm(keys) && keys.contains("key_del1");
    }

    private static boolean explicitlyHidden(ViewTree.Node node) {
        double visibility = node.number("misc:visibility", -1);
        return visibility == 4 || visibility == 8 || node.number("drawing:alpha", -1) == 0;
    }

    @Override public Candidate recognize(String pkg, long version, String activity, ViewTree tree, Map<String, Character> labels) {
        if (!AlipayWindow.matches(pkg, activity) || tree == null || labels == null) return null;
        int keyboard = -1, numbers = -1;
        for (int i = 0; i < tree.nodes.size(); i++) {
            ViewTree.Node node = tree.nodes.get(i);
            if (tree.bounds(i) == null) continue;
            if (KEYBOARD.equals(node.type)) {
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
        if (longForm(controls)) {
            String input = null;
            for (int i = 0; i < tree.nodes.size(); i++) {
                ViewTree.Node node = tree.nodes.get(i);
                if (!tree.visible(i) || !passwordField(node)) continue;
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

    private static boolean longForm(Set<String> controls) {
        return controls.contains("key_enter") && (controls.contains("key_123") || controls.contains("key_ABC"));
    }

    private static boolean passwordField(ViewTree.Node node) {
        return "com.flybird.FBBorderInput".equals(node.type)
                || "android.widget.EditText".equals(node.type) && "input_et_password".equals(id(node));
    }

    private static String id(ViewTree.Node node) { return node.resource.substring(node.resource.lastIndexOf('/') + 1); }
    private static Candidate candidate(ViewTree tree, int keyboard, Map<Character, PaymentSnapshot.Key> keys, Set<String> missing) {
        return new Candidate(tree.nodes.get(0).address, tree.nodes.get(keyboard).address, keys, missing);
    }
}
