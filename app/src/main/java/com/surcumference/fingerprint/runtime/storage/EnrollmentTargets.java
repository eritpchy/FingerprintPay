package com.surcumference.fingerprint.runtime.storage;

import com.surcumference.fingerprint.storage.ConfigContract;
import java.util.Map;
import java.util.TreeMap;
import org.json.JSONArray;
import org.json.JSONObject;

public final class EnrollmentTargets {
    public static Map<String, Long> parse(JSONArray values) throws Exception {
        if (values == null || values.length() < 1 || values.length() > ConfigContract.PACKAGES.size())
            throw new SecurityException("Invalid enrollment scope");
        Map<String, Long> result = new TreeMap<>();
        for (int i = 0; i < values.length(); i++) {
            JSONObject value = values.getJSONObject(i);
            String pkg = value.getString("package"); long version = value.getLong("credentialVersion");
            if (value.length() != 2 || !ConfigContract.PACKAGES.contains(pkg) || version < 0 || version == Long.MAX_VALUE
                    || result.put(pkg, version) != null) throw new SecurityException("Invalid enrollment target");
        }
        return result;
    }

    static JSONArray json(Map<String, Long> targets) throws Exception {
        JSONArray result = new JSONArray();
        for (Map.Entry<String, Long> target : new TreeMap<>(targets).entrySet())
            result.put(new JSONObject().put("package", target.getKey()).put("credentialVersion", target.getValue()));
        return result;
    }

    static String binding(Map<String, Long> targets) {
        if (targets == null) return "";
        JSONArray result = new JSONArray();
        for (Map.Entry<String, Long> target : new TreeMap<>(targets).entrySet())
            result.put(new JSONArray().put(target.getKey()).put(target.getValue()));
        return result.toString();
    }

    private EnrollmentTargets() { }
}
