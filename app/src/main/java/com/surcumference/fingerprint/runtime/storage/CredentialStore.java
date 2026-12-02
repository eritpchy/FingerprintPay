package com.surcumference.fingerprint.runtime.storage;

import android.system.Os;
import android.system.StructStat;
import android.util.AtomicFile;
import com.surcumference.fingerprint.storage.ConfigContract;
import com.surcumference.fingerprint.storage.TeePasswordCipher;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

public final class CredentialStore {
    public enum Protection { HARDWARE_AUTH_BOUND, KEYSTORE_AUTH_BOUND, SOFTWARE }
    private final WorkerIdentity owner;
    private final File directory;
    private SharedCredentialStore shared;

    private SharedCredentialStore shared() {
        if (shared == null) shared = new SharedCredentialStore(owner, directory);
        return shared;
    }

    public CredentialStore(WorkerIdentity owner, File userDirectory) throws Exception {
        if (owner == null || owner.uid != android.os.Process.myUid()) throw new SecurityException("Wrong worker process");
        this.owner = owner;
        File parent = userDirectory.getCanonicalFile();
        if (!parent.equals(userDirectory.getAbsoluteFile())) throw new SecurityException("Credential path must be canonical");
        StructStat stat = Os.stat(parent.getPath());
        if (stat.st_uid != owner.uid || (stat.st_mode & 0077) != 0)
            throw new SecurityException("Private user-owned storage required");
        directory = new File(parent, "runtime-v1-" + owner.backend.name());
        if (!directory.isDirectory() && !directory.mkdir()) throw new IOException("Cannot create credential store");
        if (!directory.getCanonicalFile().equals(directory)) throw new SecurityException("Credential store must not be a link");
        Os.chmod(directory.getPath(), 0700);
    }

    public synchronized JSONObject read(String pkg) throws Exception {
        validatePackage(pkg);
        try (RandomAccessFile file = new RandomAccessFile(new File(directory, pkg + ".lock"), "rw");
             FileLock lock = file.getChannel().lock()) {
            return readLocked(pkg);
        }
    }

    public com.surcumference.fingerprint.storage.SoftwarePasswordCipher softwareCipher() throws Exception {
        return new com.surcumference.fingerprint.storage.SoftwarePasswordCipher(directory);
    }

    public synchronized long commit(String pkg, long expectedVersion, String transaction,
                                    JSONObject encrypted, Protection protection) throws Exception {
        validatePackage(pkg);
        if (expectedVersion < 0 || expectedVersion == Long.MAX_VALUE || protection == null)
            throw new IllegalArgumentException("Invalid credential version");
        if (com.surcumference.fingerprint.storage.SharedPasswordRecord.shared(encrypted))
            throw new SecurityException("Shared credentials require an atomic batch");
        ConfigContract.validatePasswordRecord(encrypted, owner.keyNamespace(), owner.userId, pkg, transaction);
        boolean software = ConfigContract.SOFTWARE_FORMAT.equals(encrypted.getString("format"));
        if (software != (protection == Protection.SOFTWARE)) throw new SecurityException("Protection format mismatch");
        if (!software && (protection == Protection.HARDWARE_AUTH_BOUND)
                != TeePasswordCipher.hardwareProtected(encrypted.getString("keyAlias")))
            throw new SecurityException("Keystore protection mismatch");
        try (RandomAccessFile file = new RandomAccessFile(new File(directory, pkg + ".lock"), "rw");
             FileLock lock = file.getChannel().lock()) {
            JSONObject current = readLocked(pkg);
            long previous = current == null ? 0 : current.getLong("version");
            if (previous != expectedVersion) throw new IllegalStateException("Credential changed during enrollment");
            if (current != null && transaction.equals(current.optString("transaction")))
                throw new SecurityException("Enrollment transaction already committed");
            long version = previous + 1;
            JSONObject value = new JSONObject().put("schema", 1).put("backend", owner.backend.name())
                    .put("user", owner.userId).put("uid", owner.uid).put("package", pkg).put("version", version)
                    .put("transaction", transaction).put("protection", protection.name())
                    .put("credential", new JSONObject(encrypted.toString()));
            if (!shared().replace(pkg, value)) save(pkg, value);
            discardPrevious(current);
            return version;
        }
    }

    public synchronized long clear(String pkg, long expectedVersion) throws Exception {
        validatePackage(pkg);
        if (expectedVersion < 0 || expectedVersion == Long.MAX_VALUE) throw new IllegalArgumentException("Invalid credential version");
        try (RandomAccessFile file = new RandomAccessFile(new File(directory, pkg + ".lock"), "rw");
             FileLock lock = file.getChannel().lock()) {
            JSONObject current = readLocked(pkg);
            long version = current == null ? 0 : current.getLong("version");
            if (version != expectedVersion) throw new IllegalStateException("Credential changed during removal");
            JSONObject tombstone = new JSONObject().put("schema", 1).put("backend", owner.backend.name())
                    .put("user", owner.userId).put("uid", owner.uid).put("package", pkg)
                    .put("version", version + 1).put("deleted", true);
            if (!shared().replace(pkg, tombstone)) save(pkg, tombstone);
            discardPrevious(current);
            return version + 1;
        }
    }

    public synchronized void commitShared(java.util.Map<String, Long> versions, String transaction,
                                          JSONObject encrypted, Protection protection) throws Exception {
        if (versions.isEmpty() || versions.size() > ConfigContract.PACKAGES.size() || !encrypted.has("members")
                || encrypted.getJSONArray("members").length() != versions.size())
            throw new SecurityException("Invalid shared credential scope");
        java.util.ArrayList<String> packages = new java.util.ArrayList<>(versions.keySet());
        java.util.Collections.sort(packages);
        java.util.ArrayList<RandomAccessFile> files = new java.util.ArrayList<>();
        java.util.ArrayList<FileLock> locks = new java.util.ArrayList<>();
        java.util.ArrayList<JSONObject> previous = new java.util.ArrayList<>();
        try {
            for (String pkg : packages) {
                validatePackage(pkg);
                long expected = versions.get(pkg);
                if (expected < 0 || expected == Long.MAX_VALUE) throw new SecurityException("Invalid shared credential version");
                ConfigContract.validatePasswordRecord(encrypted, owner.keyNamespace(), owner.userId, pkg, transaction);
                if (com.surcumference.fingerprint.storage.SharedPasswordRecord.member(encrypted, pkg).getLong(1) != expected + 1)
                    throw new SecurityException("Shared credential version mismatch");
                RandomAccessFile file = new RandomAccessFile(new File(directory, pkg + ".lock"), "rw"); files.add(file);
                locks.add(file.getChannel().lock());
                JSONObject current = readLocked(pkg);
                if ((current == null ? 0 : current.getLong("version")) != expected)
                    throw new IllegalStateException("Credential changed during enrollment");
                if (current != null && transaction.equals(current.optString("transaction")))
                    throw new SecurityException("Enrollment transaction already committed");
                previous.add(current);
            }
            boolean software = ConfigContract.SOFTWARE_FORMAT.equals(encrypted.getString("format"));
            if (protection == null || software != (protection == Protection.SOFTWARE)
                    || !software && (protection == Protection.HARDWARE_AUTH_BOUND) != TeePasswordCipher.hardwareProtected(encrypted.getString("keyAlias")))
                throw new SecurityException("Shared credential protection mismatch");
            shared().commit(versions, transaction, encrypted, protection);
            for (JSONObject old : previous) if (old != null && !old.optBoolean("deleted")
                    && !com.surcumference.fingerprint.storage.SharedPasswordRecord.shared(old.getJSONObject("credential"))) discardPrevious(old);
        } finally {
            for (int i = locks.size() - 1; i >= 0; i--) try { locks.get(i).close(); } catch (IOException ignored) { }
            for (int i = files.size() - 1; i >= 0; i--) try { files.get(i).close(); } catch (IOException ignored) { }
        }
    }

    public synchronized JSONObject forPayment(android.content.Context context, String pkg, int uid) throws Exception {
        JSONObject record = read(pkg);
        if (record == null || record.optBoolean("deleted")) throw new IllegalStateException("Credential unavailable");
        JSONObject host = record.getJSONObject("credential").optJSONObject("host");
        if (host == null || host.getInt("uid") != uid || !ApplicationIdentity.matches(host, ApplicationIdentity.read(context, pkg)))
            throw new SecurityException("Application identity changed; enroll again");
        return record;
    }

    private JSONObject readLocked(String pkg) throws Exception {
        AtomicFile file = target(pkg);
        boolean exists = file.getBaseFile().exists() || new File(file.getBaseFile().getPath() + ".bak").exists();
        if (file.getBaseFile().length() > 8192 || new File(file.getBaseFile().getPath() + ".bak").length() > 8192)
            throw new IOException("Credential record exceeds limit");
        byte[] bytes = exists ? file.readFully() : null;
        if (bytes != null && bytes.length > 8192) throw new IOException("Credential record exceeds limit");
        JSONObject result = bytes == null ? null : new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        JSONObject common = shared().read(pkg);
        if (common != null && (result == null || common.getLong("version") > result.getLong("version"))) result = common;
        if (result == null) return null;
        if (result.getInt("schema") != 1 || !owner.backend.name().equals(result.getString("backend"))
                || result.getInt("user") != owner.userId || result.getInt("uid") != owner.uid
                || !pkg.equals(result.getString("package")) || result.getLong("version") <= 0)
            throw new SecurityException("Credential owner mismatch");
        if (result.optBoolean("deleted")) return result;
        Protection protection = Protection.valueOf(result.getString("protection"));
        JSONObject record = result.getJSONObject("credential");
        ConfigContract.validatePasswordRecord(record, owner.keyNamespace(), owner.userId, pkg, result.getString("transaction"));
        if (com.surcumference.fingerprint.storage.SharedPasswordRecord.shared(record)
                && com.surcumference.fingerprint.storage.SharedPasswordRecord.member(record, pkg).getLong(1) != result.getLong("version"))
            throw new SecurityException("Shared credential version mismatch");
        if ((protection == Protection.SOFTWARE) != ConfigContract.SOFTWARE_FORMAT.equals(record.getString("format")))
            throw new SecurityException("Credential protection mismatch");
        return result;
    }

    private AtomicFile target(String pkg) { return new AtomicFile(new File(directory, pkg + ".json")); }

    private void save(String pkg, JSONObject record) throws Exception {
        AtomicFile target = target(pkg);
        FileOutputStream output = null;
        try {
            output = target.startWrite(); output.write(record.toString().getBytes(StandardCharsets.UTF_8));
            target.finishWrite(output);
        } catch (Exception failure) { target.failWrite(output); throw failure; }
    }

    private void discardPrevious(JSONObject previous) {
        if (previous == null || previous.optBoolean("deleted")) return;
        try {
            JSONObject record = previous.getJSONObject("credential");
            if (com.surcumference.fingerprint.storage.SharedPasswordRecord.shared(record)) return;
            String alias = record.getString("keyAlias");
            if (ConfigContract.SOFTWARE_FORMAT.equals(record.getString("format"))) softwareCipher().discard(alias);
            else TeePasswordCipher.discard(alias);
        } catch (Exception ignored) { }
    }

    private static void validatePackage(String pkg) {
        if (!ConfigContract.PACKAGES.contains(pkg)) throw new SecurityException("Unsupported credential target");
    }
}
