package com.surcumference.fingerprint.runtime.bridge;

import android.view.KeyCharacterMap;

public final class PrintableKey {
    private static final KeyCharacterMap MAP = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
    private PrintableKey() { }
    public static boolean accepts(int code, int meta) {
        if (code <= 0 || code > 288 || (meta & ~1) != 0) return false;
        int character = MAP.get(code, meta);
        return character >= 32 && character <= 126;
    }
}
