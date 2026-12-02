package com.surcumference.fingerprint.runtime.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ViewTree {
    public static final class Node {
        public final int parent;
        public final String type, address, resource;
        public final Map<String, Object> properties;

        Node(int parent, String type, String address, String resource, Map<String, Object> properties) {
            this.parent = parent; this.type = type; this.address = address; this.resource = resource;
            this.properties = Collections.unmodifiableMap(new LinkedHashMap<>(properties));
        }

        public double number(String name, double fallback) {
            Object value = properties.get(name);
            return value instanceof Number ? ((Number) value).doubleValue() : fallback;
        }

        public boolean flag(String name) { return Boolean.TRUE.equals(properties.get(name)); }
    }

    public final List<Node> nodes;
    public final int windowLeft, windowTop;

    ViewTree(List<Node> nodes, int windowLeft, int windowTop) {
        this.nodes = Collections.unmodifiableList(new ArrayList<>(nodes));
        this.windowLeft = windowLeft; this.windowTop = windowTop;
    }

    public boolean visible(int index) {
        for (int at = index; at >= 0; at = nodes.get(at).parent)
            if (nodes.get(at).number("misc:visibility", -1) != 0) return false;
        return true;
    }

    public boolean descendant(int index, int parent) {
        for (int at = index; at >= 0; at = nodes.get(at).parent) if (at == parent) return true;
        return false;
    }

    public PaymentSnapshot.Key key(int index) {
        if (!nodes.get(index).flag("misc:clickable")) return null;
        return bounds(index);
    }

    public PaymentSnapshot.Key bounds(int index) {
        return bounds(index, true);
    }

    PaymentSnapshot.Key bounds(int index, boolean requireEnabled) {
        Node target = nodes.get(index);
        if (requireEnabled && !target.flag("misc:enabled")) return null;
        double width = target.number("layout:width", 0), height = target.number("layout:height", 0);
        if (width <= 0 || height <= 0) return null;
        List<Node> path = new ArrayList<>();
        for (int i = index; i >= 0; i = nodes.get(i).parent) path.add(nodes.get(i));
        double x = windowLeft, y = windowTop, scrollX = 0, scrollY = 0;
        double clipLeft = 0, clipTop = 0, clipRight = 32768, clipBottom = 32768;
        for (int i = path.size() - 1; i >= 0; i--) {
            Node node = path.get(i);
            if (node.number("misc:visibility", -1) != 0 || node.number("drawing:alpha", Double.NaN) != 1
                    || node.number("drawing:scaleX", Double.NaN) != 1 || node.number("drawing:scaleY", Double.NaN) != 1
                    || node.number("drawing:rotation", Double.NaN) != 0 || node.number("drawing:rotationX", Double.NaN) != 0
                    || node.number("drawing:rotationY", Double.NaN) != 0) return null;
            x += node.number("layout:left", Double.NaN) + node.number("drawing:translationX", Double.NaN) - scrollX;
            y += node.number("layout:top", Double.NaN) + node.number("drawing:translationY", Double.NaN) - scrollY;
            double right = x + node.number("layout:width", Double.NaN);
            double bottom = y + node.number("layout:height", Double.NaN);
            if (Double.isNaN(x) || Double.isNaN(y) || Double.isNaN(right) || Double.isNaN(bottom)
                    || right <= x || bottom <= y) return null;
            if (i == 0 && (x < clipLeft || y < clipTop || right > clipRight || bottom > clipBottom)) return null;
            clipLeft = Math.max(clipLeft, x); clipTop = Math.max(clipTop, y);
            clipRight = Math.min(clipRight, right); clipBottom = Math.min(clipBottom, bottom);
            scrollX = node.number("scrolling:scrollX", Double.NaN);
            scrollY = node.number("scrolling:scrollY", Double.NaN);
        }
        if (x < 0 || y < 0 || x + width > 32768 || y + height > 32768
                || Math.floor(x + width) <= Math.ceil(x) || Math.floor(y + height) <= Math.ceil(y)) return null;
        return new PaymentSnapshot.Key(target.address, (int) Math.ceil(x), (int) Math.ceil(y),
                (int) Math.floor(x + width), (int) Math.floor(y + height));
    }
}
