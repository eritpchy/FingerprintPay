package com.surcumference.fingerprint.runtime.storage;

import android.util.AtomicFile;
import com.surcumference.fingerprint.storage.ConfigContract;
import com.surcumference.fingerprint.storage.SharedPasswordRecord;
import com.surcumference.fingerprint.storage.TeePasswordCipher;
import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;

final class SharedCredentialStore {
    private final WorkerIdentity owner;
    private final File directory;
    private final AtomicFile file;

    SharedCredentialStore(WorkerIdentity owner, File directory) {
        this.owner = owner; this.directory = directory;
        file = new AtomicFile(new File(directory, "shared.json"));
    }

    JSONObject read(String pkg) throws Exception {
        try (RandomAccessFile lockFile = new RandomAccessFile(new File(directory, "shared.lock"), "rw");
             FileLock lock = lockFile.getChannel().lock()) {
            JSONObject index = load(), head = index.getJSONObject("apps").optJSONObject(pkg);
            if (head == null) return null;
            if (head.has("record")) return new JSONObject(head.getJSONObject("record").toString());
            String id = head.getString("transaction");
            JSONObject group = index.getJSONObject("groups").getJSONObject(id);
            JSONObject encrypted = new JSONObject(group.getJSONObject("credential").toString());
            ConfigContract.validatePasswordRecord(encrypted, owner.keyNamespace(), owner.userId, pkg, id);
            org.json.JSONArray member = SharedPasswordRecord.member(encrypted, pkg);
            if (member.getLong(1) != head.getLong("version")) throw new SecurityException("Shared credential version mismatch");
            encrypted.put("host", SharedPasswordRecord.host(member));
            return new JSONObject().put("schema", 1).put("backend", owner.backend.name())
                    .put("user", owner.userId).put("uid", owner.uid).put("package", pkg)
                    .put("version", head.getLong("version")).put("transaction", id)
                    .put("protection", group.getString("protection")).put("credential", encrypted);
        }
    }

    void commit(Map<String, Long> versions, String id, JSONObject encrypted, CredentialStore.Protection protection) throws Exception {
        try (RandomAccessFile lockFile = new RandomAccessFile(new File(directory, "shared.lock"), "rw");
             FileLock lock = lockFile.getChannel().lock()) {
            JSONObject index = load(), apps = index.getJSONObject("apps"), groups = index.getJSONObject("groups");
            if (groups.has(id)) throw new SecurityException("Shared enrollment transaction already committed");
            groups.put(id, new JSONObject().put("credential", new JSONObject(encrypted.toString())).put("protection", protection.name()));
            for (Map.Entry<String, Long> target : versions.entrySet())
                apps.put(target.getKey(), new JSONObject().put("version", target.getValue() + 1).put("transaction", id));
            ArrayList<JSONObject> retired = prune(index);
            save(index);
            discard(retired);
        }
    }

    boolean replace(String pkg, JSONObject record) throws Exception {
        try (RandomAccessFile lockFile = new RandomAccessFile(new File(directory, "shared.lock"), "rw");
             FileLock lock = lockFile.getChannel().lock()) {
            JSONObject index = load();
            if (!index.getJSONObject("apps").has(pkg)) return false;
            index.getJSONObject("apps").put(pkg, new JSONObject().put("record", new JSONObject(record.toString())));
            ArrayList<JSONObject> retired = prune(index);
            save(index);
            discard(retired);
            return true;
        }
    }

    private JSONObject load() throws Exception {
        if (!file.getBaseFile().exists() && !new File(file.getBaseFile().getPath() + ".bak").exists())
            return new JSONObject().put("schema", 1).put("backend", owner.backend.name()).put("user", owner.userId)
                    .put("uid", owner.uid).put("apps", new JSONObject()).put("groups", new JSONObject());
        if (file.getBaseFile().length() > 65536 || new File(file.getBaseFile().getPath() + ".bak").length() > 65536)
            throw new SecurityException("Shared credential index exceeds limit");
        byte[] bytes = file.readFully();
        if (bytes.length > 65536) throw new SecurityException("Shared credential index exceeds limit");
        JSONObject result = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        if (result.getInt("schema") != 1 || !owner.backend.name().equals(result.getString("backend"))
                || result.getInt("user") != owner.userId || result.getInt("uid") != owner.uid
                || result.getJSONObject("apps").length() > ConfigContract.PACKAGES.size()
                || result.getJSONObject("groups").length() > ConfigContract.PACKAGES.size())
            throw new SecurityException("Shared credential owner mismatch");
        return result;
    }

    private ArrayList<JSONObject> prune(JSONObject index) throws Exception {
        Set<String> live = new HashSet<>();
        JSONObject apps = index.getJSONObject("apps"), groups = index.getJSONObject("groups");
        for (Iterator<String> names = apps.keys(); names.hasNext();) {
            JSONObject head = apps.getJSONObject(names.next());
            if (!head.has("record")) live.add(head.getString("transaction"));
        }
        ArrayList<JSONObject> retired = new ArrayList<>();
        ArrayList<String> ids = new ArrayList<>();
        for (Iterator<String> names = groups.keys(); names.hasNext();) ids.add(names.next());
        for (String id : ids) if (!live.contains(id)) retired.add(((JSONObject) groups.remove(id)).getJSONObject("credential"));
        return retired;
    }

    private void save(JSONObject value) throws Exception {
        byte[] bytes = value.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 65536) throw new SecurityException("Shared credential index exceeds limit");
        FileOutputStream output = null;
        try { output = file.startWrite(); output.write(bytes); file.finishWrite(output); }
        catch (Exception failure) { file.failWrite(output); throw failure; }
    }

    private void discard(ArrayList<JSONObject> records) {
        for (JSONObject record : records) try {
            if (ConfigContract.SOFTWARE_FORMAT.equals(record.getString("format")))
                new com.surcumference.fingerprint.storage.SoftwarePasswordCipher(directory).discard(record.getString("keyAlias"));
            else TeePasswordCipher.discard(record.getString("keyAlias"));
        } catch (Exception ignored) { }
    }
}
