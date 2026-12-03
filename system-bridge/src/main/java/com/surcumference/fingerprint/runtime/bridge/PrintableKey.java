package com.surcumference.fingerprint.runtime.bridge;

import android.os.Binder;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;

public final class PrintableKey {
    private static KeyCharacterMap keyboard;

    private PrintableKey() { }

    public static synchronized KeyCharacterMap virtualKeyboard() {
        if (keyboard == null) {
            // InputManager registers its device listener under the calling process on first lookup.
            long identity = Binder.clearCallingIdentity();
            try {
                keyboard = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
        return keyboard;
    }

    public static boolean accepts(int code, int meta) {
        if (code <= 0 || code > 288 || (meta & ~KeyEvent.META_SHIFT_ON) != 0) return false;
        int character = virtualKeyboard().get(code, meta);
        return character >= 32 && character <= 126;
    }
}
