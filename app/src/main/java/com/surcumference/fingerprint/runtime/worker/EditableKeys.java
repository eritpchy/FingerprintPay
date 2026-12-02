package com.surcumference.fingerprint.runtime.worker;

import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import com.surcumference.fingerprint.runtime.bridge.PrintableKey;
import com.surcumference.fingerprint.runtime.core.PaymentSnapshot;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

final class EditableKeys {
    private static final Map<Character, int[]> CODES = codes();
    private EditableKeys() { }
    static Map<Character, PaymentSnapshot.Key> mapping(String view) {
        Map<Character, PaymentSnapshot.Key> result = new HashMap<>();
        for (Map.Entry<Character, int[]> entry : CODES.entrySet())
            result.put(entry.getKey(), PaymentSnapshot.Key.character(view, entry.getValue()[0], entry.getValue()[1]));
        return result;
    }
    private static Map<Character, int[]> codes() {
        KeyCharacterMap map = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
        Map<Character, int[]> result = new HashMap<>();
        for (char character = 32; character <= 126; character++) {
            KeyEvent[] events = map.getEvents(new char[]{character});
            if (events == null) continue;
            for (KeyEvent event : events) {
                int code = event.getKeyCode(), meta = event.getMetaState() & KeyEvent.META_SHIFT_ON;
                if (event.getAction() == KeyEvent.ACTION_DOWN && PrintableKey.accepts(code, meta)
                        && map.get(code, meta) == character) {
                    result.put(character, new int[]{code, meta}); break;
                }
            }
        }
        return Collections.unmodifiableMap(result);
    }
}
