package com.surcumference.fingerprint.runtime.core;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class TextViewDecoder {
    private static final java.util.Set<String> STRUCTURE = java.util.Collections.unmodifiableSet(new java.util.HashSet<>(java.util.Arrays.asList(
            "layout:mLeft", "layout:mTop", "layout:mRight", "layout:mBottom", "layout:getWidth()", "layout:getHeight()",
            "scrolling:mScrollX", "scrolling:mScrollY", "drawing:getAlpha()", "drawing:getScaleX()", "drawing:getScaleY()",
            "drawing:getRotation()", "drawing:getRotationX()", "drawing:getRotationY()", "drawing:getTranslationX()", "drawing:getTranslationY()",
            "isEnabled()", "isClickable()", "focus:isFocused()", "getVisibility()", "mID", "text:mText", "getTag()")));
    private TextViewDecoder() { }

    public static final class Snapshot {
        public final ViewTree tree;
        public final Map<String, Integer> inputLengths;
        public final Map<String, Character> labels;
        public final java.util.Set<String> confirmations, selectors;
        private Snapshot(ViewTree tree, Map<String, Integer> lengths, Map<String, Character> labels,
                         java.util.Set<String> confirmations, java.util.Set<String> selectors) {
            this.tree = tree; this.inputLengths = java.util.Collections.unmodifiableMap(lengths);
            this.labels = java.util.Collections.unmodifiableMap(labels);
            this.confirmations = java.util.Collections.unmodifiableSet(confirmations);
            this.selectors = java.util.Collections.unmodifiableSet(selectors);
        }
    }

    public static ViewTree decode(byte[] bytes, int windowLeft, int windowTop) throws IOException {
        return inspect(bytes, windowLeft, windowTop).tree;
    }

    public static Snapshot inspect(byte[] bytes, int windowLeft, int windowTop) throws IOException {
        List<ViewTree.Node> nodes = new ArrayList<>();
        Map<String, Integer> lengths = new HashMap<>();
        Map<String, Character> labels = new HashMap<>();
        java.util.Set<String> confirmations = new java.util.HashSet<>(), selectors = new java.util.HashSet<>();
        int[] parents = new int[97];
        ExportedViewReader.read(bytes, null, STRUCTURE, (depth, address, fields) -> {
            Map<String, Object> safe = new HashMap<>();
            for (String name : new String[]{"Left", "Top", "Right", "Bottom"})
                number(fields, safe, "layout:m" + name, "layout:" + lower(name));
            for (String name : new String[]{"Width", "Height"})
                number(fields, safe, "layout:get" + name + "()", "layout:" + lower(name));
            for (String name : new String[]{"ScrollX", "ScrollY"})
                number(fields, safe, "scrolling:m" + name, "scrolling:" + lower(name));
            for (String name : new String[]{"Alpha", "ScaleX", "ScaleY", "Rotation", "RotationX", "RotationY", "TranslationX", "TranslationY"})
                number(fields, safe, "drawing:get" + name + "()", "drawing:" + lower(name));
            bool(fields, safe, "isEnabled()", "misc:enabled");
            bool(fields, safe, "isClickable()", "misc:clickable");
            if (fields.containsKey("focus:isFocused()")) bool(fields, safe, "focus:isFocused()", "focus:isFocused");
            String visibility = fields.get("getVisibility()");
            if (visibility == null) throw ExportedViewReader.invalid();
            safe.put("misc:visibility", "VISIBLE".equals(visibility) ? 0 : "INVISIBLE".equals(visibility) ? 4 : "GONE".equals(visibility) ? 8 : -1);
            String type = address.substring(0, address.indexOf('@'));
            String value = fields.get("text:mText");
            String resource = fields.get("mID");
            if ("com.jdjr.generalKeyboard.views.NumberKeyView".equals(type)) {
                String tag = fields.get("getTag()");
                labels.put(address, tag != null && tag.length() == 1 && tag.charAt(0) >= '0'
                        && tag.charAt(0) <= '9' ? tag.charAt(0) : null);
            }
            if (resource != null && resource.endsWith("/jp_verifier_password_title")
                    && type.endsWith("TextView") && "请输入支付密码".equals(value)) safe.put("jd:paymentPrompt", true);
            if (value != null) {
                if (!"null".equals(value)) lengths.put(address, value.length());
                if (!address.contains("EditText") && !address.contains("Password") && !address.contains("Passwd")
                        && !type.endsWith(".FBBorderInput")) {
                    Character label = value.length() == 1 && !Character.isISOControl(value.charAt(0))
                            && !Character.isSurrogate(value.charAt(0)) ? value.charAt(0) : null;
                    labels.put(address, label);
                    if (AlipayConfirmation.isLabel(value)) confirmations.add(address);
                    if (PaymentPresentation.isSelector(value)) selectors.add(address);
                }
            }
            parents[depth] = nodes.size();
            nodes.add(new ViewTree.Node(depth == 0 ? -1 : parents[depth - 1], type, address,
                    resource == null ? "" : resource, safe));
        });
        return new Snapshot(new ViewTree(nodes, windowLeft, windowTop), lengths, labels, confirmations, selectors);
    }

    private static String lower(String value) { return Character.toLowerCase(value.charAt(0)) + value.substring(1); }

    private static void number(Map<String, String> fields, Map<String, Object> out, String source, String target) throws IOException {
        String raw = fields.get(source);
        if (raw == null) throw ExportedViewReader.invalid();
        try {
            double value = "0".equals(raw) || "0.0".equals(raw) ? 0 : "1".equals(raw) || "1.0".equals(raw) ? 1
                    : raw.indexOf('.') < 0 && raw.indexOf('e') < 0 && raw.indexOf('E') < 0 ? Long.parseLong(raw) : Double.parseDouble(raw);
            if (Double.isNaN(value) || Double.isInfinite(value)) throw ExportedViewReader.invalid();
            out.put(target, value);
        } catch (NumberFormatException error) { throw ExportedViewReader.invalid(); }
    }

    private static void bool(Map<String, String> fields, Map<String, Object> out, String source, String target) throws IOException {
        String value = fields.get(source);
        if (!"true".equals(value) && !"false".equals(value)) throw ExportedViewReader.invalid();
        out.put(target, Boolean.parseBoolean(value));
    }
}
