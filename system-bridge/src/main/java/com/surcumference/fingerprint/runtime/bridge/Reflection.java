package com.surcumference.fingerprint.runtime.bridge;

import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

final class Reflection {
    private static final Class<?>[] NONE = new Class<?>[0];
    private static final Map<Key, AccessibleObject> MEMBERS = new LinkedHashMap<Key, AccessibleObject>(128, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Key, AccessibleObject> entry) { return size() > 128; }
    };
    private static final class Key {
        final Class<?> owner;
        final String name;
        final Class<?>[] arguments;
        Key(Class<?> owner, String name, Class<?>[] arguments) {
            this.owner = owner; this.name = name; this.arguments = arguments == null ? null : arguments.clone();
        }
        @Override public int hashCode() { return 31 * (31 * owner.hashCode() + name.hashCode()) + Arrays.hashCode(arguments); }
        @Override public boolean equals(Object other) {
            if (!(other instanceof Key)) return false;
            Key key = (Key) other;
            return owner == key.owner && name.equals(key.name) && Arrays.equals(arguments, key.arguments);
        }
    }
    private static synchronized AccessibleObject member(Class<?> owner, String name, Class<?>[] arguments)
            throws ReflectiveOperationException {
        Key key = new Key(owner, name, arguments);
        if (MEMBERS.containsKey(key)) return MEMBERS.get(key);
        for (Class<?> type = owner; type != null; type = type.getSuperclass()) {
            AccessibleObject result;
            try { result = arguments == null ? type.getDeclaredField(name) : type.getDeclaredMethod(name, arguments); }
            catch (NoSuchFieldException | NoSuchMethodException missing) { continue; }
            result.setAccessible(true); MEMBERS.put(key, result); return result;
        }
        MEMBERS.put(key, null);
        return null;
    }
    private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
        Field field = (Field) member(owner, name, null);
        if (field == null) throw new NoSuchFieldException(owner.getName() + "." + name);
        return field;
    }
    static void set(Object target, String name, Object value) throws ReflectiveOperationException {
        field(target.getClass(), name).set(target, value);
    }
    static Object field(Object target, String name) throws ReflectiveOperationException {
        return field(target.getClass(), name).get(target);
    }
    static Object call(Object target, String name, Class<?>[] arguments, Object... values)
            throws ReflectiveOperationException {
        Method method = (Method) member(target.getClass(), name, arguments);
        if (method == null) throw new NoSuchMethodException(target.getClass().getName() + "." + name);
        return method.invoke(target, values);
    }
    static Object call(Object target, String name) throws ReflectiveOperationException {
        return call(target, name, NONE);
    }
}
