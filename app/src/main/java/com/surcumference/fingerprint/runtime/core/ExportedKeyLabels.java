package com.surcumference.fingerprint.runtime.core;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

public final class ExportedKeyLabels {
    private ExportedKeyLabels() { }

    public static Map<String, Character> read(byte[] bytes, Set<String> keyboardLabels) throws IOException {
        if (keyboardLabels == null || keyboardLabels.size() > 256) throw ExportedViewReader.invalid();
        Map<String, Character> result = new HashMap<>();
        ExportedViewReader.read(bytes, keyboardLabels, Collections.singleton("text:mText"), (depth, address, fields) -> {
            if (address.contains("EditText") || address.contains("Password") || address.contains("Passwd"))
                throw ExportedViewReader.invalid();
            String value = fields.get("text:mText");
            if (value == null) return;
            Character label = null;
            if (value.length() == 1 && !Character.isISOControl(value.charAt(0)) && !Character.isSurrogate(value.charAt(0)))
                label = value.charAt(0);
            result.put(address, label);
        });
        return Collections.unmodifiableMap(result);
    }
}
