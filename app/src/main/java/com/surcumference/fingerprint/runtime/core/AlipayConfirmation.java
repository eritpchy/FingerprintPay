package com.surcumference.fingerprint.runtime.core;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

public final class AlipayConfirmation {
    private AlipayConfirmation() { }

    public static PaymentSnapshot.Key resolve(ViewTree tree, String input, String keyboard, byte[] text, boolean enabled)
            throws IOException {
        if (text == null) return null;
        java.util.Set<String> labels = new java.util.HashSet<>();
        ExportedViewReader.read(text, null, Collections.singleton("text:mText"), (depth, address, fields) -> {
            if (isLabel(fields.get("text:mText"))) labels.add(address);
        });
        return resolve(tree, input, keyboard, labels, enabled);
    }

    static boolean isLabel(String title) {
        return "确定".equals(title) || "確定".equals(title) || "确认".equals(title) || "確認".equals(title)
                || "OK".equals(title) || "付款".equals(title) || "Pay".equals(title);
    }

    public static PaymentSnapshot.Key resolve(ViewTree tree, String input, String keyboard, java.util.Set<String> confirmedLabels, boolean enabled) {
        int field = -1, keys = -1;
        for (int i = 0; i < tree.nodes.size(); i++) {
            if (tree.nodes.get(i).address.equals(input)) field = i;
            if (tree.nodes.get(i).address.equals(keyboard)) keys = i;
        }
        if (field < 0 || keys < 0 || confirmedLabels == null) return null;
        PaymentSnapshot.Key inputBounds = tree.bounds(field);
        if (inputBounds == null) return null;
        Map<String, PaymentSnapshot.Key> labels = new HashMap<>();
        for (int i = 0; i < tree.nodes.size(); i++) {
            ViewTree.Node node = tree.nodes.get(i);
            if (!confirmedLabels.contains(node.address)) continue;
            if (!(node.type.endsWith("TextView") || node.type.endsWith(".Button") || node.type.equals("com.flybird.FBBorderText"))
                    || node.type.endsWith("EditText") || tree.descendant(i, keys) || tree.descendant(i, field)) continue;
            int target = i;
            while (target > 0 && !tree.nodes.get(target).flag("misc:clickable")) target = tree.nodes.get(target).parent;
            if (target <= 0 || tree.descendant(target, keys)) continue;
            PaymentSnapshot.Key button = tree.bounds(target, enabled);
            if (button == null || button.overlaps(inputBounds)) continue;
            int form = tree.nodes.get(field).parent;
            while (form > 0 && !tree.descendant(target, form)) form = tree.nodes.get(form).parent;
            if (form <= 0) continue;
            String id = tree.nodes.get(target).resource;
            boolean knownId = id.endsWith("/button_ok");
            if (!knownId && !(button.left >= inputBounds.right && button.top < inputBounds.bottom && button.bottom > inputBounds.top)) continue;
            labels.put(node.address, button);
        }
        Map<String, PaymentSnapshot.Key> matches = new HashMap<>();
        for (PaymentSnapshot.Key button : labels.values()) matches.put(button.view, button);
        return matches.size() == 1 ? matches.values().iterator().next() : null;
    }
}
