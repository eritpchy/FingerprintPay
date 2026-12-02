package com.surcumference.fingerprint.runtime.core;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class EncodedViewDecoder {
    public static final int MAX_BYTES = 4 * 1024 * 1024;
    public static final int MAX_NODES = 8192;
    private static final int MAX_DEPTH = 96;
    private final DataInputStream input;
    private int values;

    private EncodedViewDecoder(byte[] bytes) {
        input = new DataInputStream(new ByteArrayInputStream(bytes));
    }

    public static ViewTree decode(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES) throw invalid();
        return new EncodedViewDecoder(bytes).read();
    }

    private ViewTree read() throws IOException {
        List<Object> stream = new ArrayList<>();
        while (input.available() > 0) stream.add(value(0));
        if (stream.size() < 2 || !(stream.get(stream.size() - 1) instanceof Map)) throw invalid();
        Map<?, ?> index = (Map<?, ?>) stream.remove(stream.size() - 1);
        Map<Short, String> names = new HashMap<>();
        for (Map.Entry<?, ?> entry : index.entrySet()) {
            if (!(entry.getKey() instanceof Short) || !(entry.getValue() instanceof String)) throw invalid();
            names.put((Short) entry.getKey(), (String) entry.getValue());
        }
        if (!names.containsValue("meta:__name__") || !names.containsValue("meta:__hash__")) throw invalid();
        int left = 0, top = 0;
        List<ViewTree.Node> nodes = new ArrayList<>();
        for (int i = 0; i < stream.size(); i++) {
            Object object = stream.get(i);
            if (object instanceof Map) {
                append((Map<?, ?>) object, names, nodes, -1, 0);
            } else {
                if (!nodes.isEmpty() || !(object instanceof Short) || ++i >= stream.size()
                        || !(stream.get(i) instanceof Integer)) throw invalid();
                String name = names.get(object);
                if ("window:left".equals(name)) left = (Integer) stream.get(i);
                else if ("window:top".equals(name)) top = (Integer) stream.get(i);
                else throw invalid();
            }
        }
        if (nodes.isEmpty()) throw invalid();
        return new ViewTree(nodes, left, top);
    }

    private void append(Map<?, ?> source, Map<Short, String> names, List<ViewTree.Node> nodes,
                        int parent, int depth) throws IOException {
        if (depth > MAX_DEPTH || nodes.size() >= MAX_NODES) throw invalid();
        Map<String, Object> properties = new LinkedHashMap<>();
        Map<Integer, Map<?, ?>> children = new java.util.TreeMap<>();
        String type = "", resource = "";
        Integer hash = null;
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            String name = names.get(entry.getKey());
            if (name == null) throw invalid();
            Object v = entry.getValue();
            if (name.startsWith("meta:__child__")) {
                try {
                    int child = Integer.parseInt(name.substring("meta:__child__".length()));
                    if (child < 0 || !(v instanceof Map) || children.put(child, (Map<?, ?>) v) != null) throw invalid();
                } catch (NumberFormatException error) { throw invalid(); }
            } else if ("meta:__name__".equals(name) && v instanceof String) type = (String) v;
            else if ("meta:__hash__".equals(name) && v instanceof Integer) hash = (Integer) v;
            else if ("id".equals(name) && v instanceof String) resource = (String) v;
            else if ((name.startsWith("layout:") || name.startsWith("drawing:")
                    || name.startsWith("scrolling:") || name.startsWith("misc:") || "focus:isFocused".equals(name))
                    && (v instanceof Number || v instanceof Boolean)) properties.put(name, v);
        }
        if (type.isEmpty() || hash == null || !properties.containsKey("layout:left")) throw invalid();
        int position = nodes.size();
        nodes.add(new ViewTree.Node(parent, type, type + "@" + Integer.toHexString(hash), resource, properties));
        for (Map<?, ?> child : children.values()) append(child, names, nodes, position, depth + 1);
    }

    private Object value(int depth) throws IOException {
        if (depth > MAX_DEPTH || ++values > 1000000) throw invalid();
        switch (input.readUnsignedByte()) {
            case 'M': {
                Map<Short, Object> map = new LinkedHashMap<>();
                while (true) {
                    Object key = value(depth + 1);
                    if (!(key instanceof Short)) throw invalid();
                    if ((Short) key == 0) return map;
                    Object v = value(depth + 1);
                    Object old = map.put((Short) key, v);
                    // The encoder's final name table repeats its own "propertyIndex" slot.
                    if (old != null && !(!(old instanceof Map) && old.equals(v))
                            && !("propertyIndex".equals(old) && "__name__".equals(v))) throw invalid();
                    if (map.size() > 16384) throw invalid();
                }
            }
            case 'R': {
                int length = input.readUnsignedShort();
                if (length > 32767) throw invalid();
                byte[] bytes = new byte[length]; input.readFully(bytes);
                try {
                    return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(bytes)).toString();
                } catch (CharacterCodingException error) { throw invalid(); }
            }
            case 'Z': {
                int value = input.readUnsignedByte();
                if (value > 1) throw invalid();
                return value != 0;
            }
            case 'B': return input.readByte();
            case 'S': return input.readShort();
            case 'I': return input.readInt();
            case 'J': return input.readLong();
            case 'F': { float v = input.readFloat(); if ((Float.isNaN(v) || Float.isInfinite(v))) throw invalid(); return v; }
            case 'D': { double v = input.readDouble(); if ((Double.isNaN(v) || Double.isInfinite(v))) throw invalid(); return v; }
            default: throw invalid();
        }
    }

    private static IOException invalid() { return new IOException("Invalid or unsupported view snapshot"); }
}
