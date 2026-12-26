package com.surcumference.fingerprint.runtime.core;

import com.surcumference.fingerprint.runtime.bridge.ControlAnchors;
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
        return ControlAnchors.isSelector(title);
    }

    public static String unionPaySheetTitle(ViewTree tree) {
        String title = null;
        for (int i = 0; i < tree.nodes.size(); i++) {
            ViewTree.Node node = tree.nodes.get(i);
            if (node.resource.endsWith("/keyBoard_pay_pwd") && tree.bounds(i, false) != null) return null;
            if (!node.resource.endsWith("/tv_title") || !node.type.endsWith("TextView")
                    || tree.bounds(i, false) == null) continue;
            if (title != null) return null;
            title = node.address;
        }
        return title;
    }

    public static boolean unionPaySelector(byte[] text, String title) throws IOException {
        boolean[] selected = {false};
        ExportedViewReader.read(text, Collections.singleton(title), Collections.singleton("text:mText"),
                (depth, address, fields) -> {
                    String value = fields.get("text:mText");
                    selected[0] = value != null && ControlAnchors.unionPaySelector(value.trim());
                });
        return selected[0];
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
