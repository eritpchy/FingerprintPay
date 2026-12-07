package com.surcumference.fingerprint.runtime.worker;

import android.util.AtomicFile;
import com.surcumference.fingerprint.runtime.bridge.ControlAnchors;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class PaymentControlCache {
    private static final int SCHEMA = 1;
    private static final int CAPACITY = 64;
    private static final int VARIANTS = 2;
    private static final int MAX_BYTES = 128 * 1024;
    private final AtomicFile file;
    private final Map<String, List<String[]>> entries = new LinkedHashMap<>(16, 0.75f, true);

    PaymentControlCache(File directory) {
        file = new AtomicFile(new File(directory, "payment-control-anchors.json"));
        load();
    }

    synchronized String[][] lookup(WorkerBridge.Target target, long version) {
        if (version <= 0) return new String[0][];
        List<String[]> variants = entries.get(key(target, version));
        if (variants == null) return new String[0][];
        String[][] result = new String[variants.size()][];
        for (int i = 0; i < result.length; i++) result[i] = variants.get(i).clone();
        return result;
    }

    synchronized void remember(WorkerBridge.Target target, long version, String[] sources) {
        if (version <= 0 || sources == null) return;
        String[] anchors = ControlAnchors.normalize(sources, target.identity.packageName);
        if (anchors.length == 0) return;
        Arrays.sort(anchors);
        String key = key(target, version);
        List<String[]> variants = entries.get(key);
        if (variants == null) {
            variants = new ArrayList<>();
            entries.put(key, variants);
        }
        for (String[] existing : variants) if (Arrays.equals(existing, anchors)) return;
        variants.add(0, anchors);
        if (variants.size() > VARIANTS) variants.remove(VARIANTS);
        if (entries.size() > CAPACITY) entries.remove(entries.keySet().iterator().next());
        save();
    }

    private static String key(WorkerBridge.Target target, long version) {
        return target.identity.backend + ":" + target.identity.userId + ":" + target.identity.packageName
                + ":" + version + ":" + target.activity;
    }

    private void load() {
        try (FileInputStream in = file.openRead()) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int read; (read = in.read(buffer)) != -1;) {
                if (bytes.size() + read > MAX_BYTES) return;
                bytes.write(buffer, 0, read);
            }
            JSONObject data = new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
            if (data.getInt("schema") != SCHEMA) return;
            JSONArray records = data.getJSONArray("entries");
            for (int i = 0; i < Math.min(records.length(), CAPACITY); i++) {
                JSONObject record = records.getJSONObject(i);
                String key = record.getString("key");
                String[] scope = key.split(":", 5);
                if (key.length() > 512 || scope.length != 5) continue;
                JSONArray variants = record.getJSONArray("variants");
                List<String[]> usable = new ArrayList<>();
                for (int j = 0; j < Math.min(variants.length(), VARIANTS); j++) {
                    JSONArray resources = variants.getJSONArray(j);
                    if (resources.length() > ControlAnchors.MAX_ANCHORS) continue;
                    String[] values = new String[resources.length()];
                    for (int k = 0; k < values.length; k++) values[k] = resources.getString(k);
                    String[] names = ControlAnchors.normalize(values, scope[2]);
                    if (names.length != 0) usable.add(names);
                }
                if (!usable.isEmpty()) entries.put(key, usable);
            }
        } catch (IOException | JSONException unavailable) {
            entries.clear();
        }
    }

    private void save() {
        FileOutputStream out = null;
        try {
            JSONArray records = new JSONArray();
            for (Map.Entry<String, List<String[]>> entry : entries.entrySet()) {
                JSONArray variants = new JSONArray();
                for (String[] anchors : entry.getValue()) {
                    JSONArray names = new JSONArray();
                    for (String anchor : anchors) names.put(anchor);
                    variants.put(names);
                }
                records.put(new JSONObject().put("key", entry.getKey()).put("variants", variants));
            }
            byte[] data = new JSONObject().put("schema", SCHEMA).put("entries", records)
                    .toString().getBytes(StandardCharsets.UTF_8);
            if (data.length > MAX_BYTES) return;
            out = file.startWrite();
            out.write(data);
            file.finishWrite(out);
        } catch (IOException | JSONException unavailable) {
            if (out != null) file.failWrite(out);
        }
    }
}
