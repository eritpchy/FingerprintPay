package com.surcumference.fingerprint.runtime.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

final class ExportedViewReader {
    private static final java.util.regex.Pattern ADDRESS = java.util.regex.Pattern.compile("[A-Za-z0-9_.$]+@[0-9a-fA-F]{1,8}");
    interface Visitor { void node(int depth, String address, Map<String, String> fields) throws IOException; }

    static void read(byte[] bytes, Visitor visitor) throws IOException {
        read(bytes, null, null, visitor);
    }

    static void read(byte[] bytes, Set<String> views, Set<String> properties, Visitor visitor) throws IOException {
        if (bytes == null || bytes.length == 0 || bytes.length > EncodedViewDecoder.MAX_BYTES) throw invalid();
        String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString();
        Set<String> seen = new HashSet<>();
        int at = 0, nodes = 0, previousDepth = -1;
        while (at < text.length()) {
            int end = text.indexOf('\n', at);
            if (end < 0) throw invalid();
            String line = text.substring(at, end);
            at = end + 1;
            if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
            if ("DONE.".equals(line)) {
                if (at != text.length() || nodes == 0) throw invalid();
                return;
            }
            if (++nodes > EncodedViewDecoder.MAX_NODES) throw invalid();
            int depth = 0;
            while (depth < line.length() && line.charAt(depth) == ' ') depth++;
            if (depth > 96 || depth > previousDepth + 1 || nodes > 1 && depth == 0) throw invalid();
            previousDepth = depth;
            int space = line.indexOf(' ', depth);
            if (space < 0) throw invalid();
            String address = line.substring(depth, space);
            if (!ADDRESS.matcher(address).matches() || !seen.add(address)) throw invalid();
            boolean selected = views == null || views.contains(address);
            int pos = space + 1, count = 0;
            Map<String, String> fields = new HashMap<>();
            while (pos < line.length()) {
                if (++count > 16384) throw invalid();
                int equals = line.indexOf('=', pos), comma = line.indexOf(',', equals + 1);
                if (equals <= pos || comma < 0 || comma - equals > 8) throw invalid();
                String name = line.substring(pos, equals);
                int length;
                try { length = Integer.parseInt(line.substring(equals + 1, comma)); }
                catch (NumberFormatException error) { throw invalid(); }
                int valueStart = comma + 1;
                if (length < 0 || length > line.length() - valueStart) throw invalid();
                if (selected && (properties == null || properties.contains(name))) {
                    String value = line.substring(valueStart, valueStart + length);
                    String old = fields.put(name, value);
                    if (old != null && !old.equals(value)) throw invalid();
                }
                pos = valueStart + length;
                if (pos >= line.length() || line.charAt(pos) != ' ') throw invalid();
                pos++;
            }
            if (selected) visitor.node(depth, address, fields);
        }
        throw invalid();
    }

    static IOException invalid() { return new IOException("Invalid exported view snapshot"); }
}
