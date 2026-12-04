package com.surcumference.fingerprint.runtime.core;

import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public final class PaymentPresentation {
    private final Set<String> nodes = new HashSet<>(), hidden = new HashSet<>(), visible = new HashSet<>();
    private final Set<String> titles = new HashSet<>();

    public PaymentPresentation(Set<String> visibleControls) {
        nodes.addAll(visibleControls);
        visible.addAll(visibleControls);
    }

    public PaymentPresentation(ViewTree tree) {
        int[] state = new int[tree.nodes.size()];
        for (int i = 0; i < state.length; i++) {
            ViewTree.Node node = tree.nodes.get(i);
            int parent = node.parent < 0 ? 1 : state[node.parent];
            double visibility = node.number("misc:visibility", Double.NaN);
            double alpha = node.number("drawing:alpha", Double.NaN);
            int value = parent == -1 || visibility == 4 || visibility == 8 || alpha == 0 ? -1
                    : parent == 0 || visibility != 0 || Double.isNaN(alpha) || alpha < 0 ? 0 : 1;
            state[i] = value; nodes.add(node.address);
            if (value == -1) hidden.add(node.address);
            if (value == 1) visible.add(node.address);
            if (value == 1 && (node.type.endsWith("TextView") || node.type.equals("com.flybird.FBBorderText"))
                    && !node.type.endsWith("EditText")) titles.add(node.address);
        }
    }

    public boolean withdrawn(Set<String> controls) {
        for (String address : controls) if (!nodes.contains(address) || hidden.contains(address)) return true;
        return false;
    }

    public boolean showsAny(Set<String> controls) {
        for (String address : controls) if (visible.contains(address)) return true;
        return false;
    }

    public boolean sameStructure(PaymentPresentation other) {
        return other != null && nodes.equals(other.nodes) && hidden.equals(other.hidden) && visible.equals(other.visible);
    }

    static boolean isSelector(String title) {
        return "选择付款方式".equals(title) || "選擇付款方式".equals(title) || "Select payment method".equals(title)
                || "请选择优惠".equals(title) || "請選擇優惠".equals(title) || "Select discount".equals(title);
    }

    public Set<String> selectors(byte[] text) throws IOException {
        Set<String> result = new HashSet<>();
        ExportedViewReader.read(text, titles, Collections.singleton("text:mText"), (depth, address, fields) -> {
            String title = fields.get("text:mText");
            if (isSelector(title)) result.add(address);
        });
        return Collections.unmodifiableSet(result);
    }
}
