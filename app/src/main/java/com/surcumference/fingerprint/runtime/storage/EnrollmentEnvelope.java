package com.surcumference.fingerprint.runtime.storage;

import android.os.SystemClock;
import android.util.Base64;
import com.surcumference.fingerprint.storage.ConfigContract;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONObject;

public final class EnrollmentEnvelope implements AutoCloseable {
    private final WorkerIdentity owner;
    private final byte[] key = new byte[32];
    private final Map<String, String> pending = new HashMap<>();
    private boolean closed;

    public static final class Opened implements AutoCloseable {
        public final String transaction;
        public final long credentialVersion;
        public final char[] password;
        public final Map<String, Long> targets;
        private Opened(String transaction, long version, char[] password, Map<String, Long> targets) {
            this.transaction = transaction; credentialVersion = version; this.password = password;
            this.targets = targets;
        }
        @Override public void close() { Arrays.fill(password, '\0'); }
    }

    public EnrollmentEnvelope(WorkerIdentity owner) {
        if (owner == null || owner.uid != android.os.Process.myUid()) throw new SecurityException("Enrollment owner required");
        this.owner = owner; new SecureRandom().nextBytes(key);
    }

    public synchronized JSONObject seal(String pkg, long version, char[] password) throws Exception {
        return seal(pkg, version, password, null);
    }

    public synchronized JSONObject seal(String pkg, long version, char[] password, Map<String, Long> targets) throws Exception {
        if (closed || !ConfigContract.PACKAGES.contains(pkg) || version < 0 || password == null
                || password.length == 0 || password.length > 256) throw new IllegalArgumentException("Invalid enrollment envelope");
        String id = UUID.randomUUID().toString().replace("-", "");
        long deadline = SystemClock.elapsedRealtime() + 120000;
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
        cipher.updateAAD(aad(pkg, id, version, deadline, targets));
        byte[] plain = new String(password).getBytes(StandardCharsets.UTF_8);
        try {
            JSONObject result = new JSONObject().put("id", id).put("version", version).put("expires", deadline)
                    .put("iv", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                    .put("data", Base64.encodeToString(cipher.doFinal(plain), Base64.NO_WRAP));
            if (targets != null) result.put("targets", EnrollmentTargets.json(targets));
            pending.put(pkg, id);
            return result;
        } finally { Arrays.fill(plain, (byte) 0); }
    }

    public synchronized Opened open(String pkg, JSONObject envelope) throws Exception {
        if (closed || !ConfigContract.PACKAGES.contains(pkg) || envelope == null || envelope.toString().length() > 4096)
            throw new SecurityException("Invalid enrollment envelope");
        String id = envelope.getString("id");
        long version = envelope.getLong("version"), deadline = envelope.getLong("expires");
        Map<String, Long> targets = envelope.has("targets") ? EnrollmentTargets.parse(envelope.getJSONArray("targets")) : null;
        if (!id.equals(pending.remove(pkg)) || SystemClock.elapsedRealtime() >= deadline)
            throw new SecurityException("Enrollment envelope expired or consumed");
        byte[] iv = Base64.decode(envelope.getString("iv"), Base64.NO_WRAP);
        if (iv.length != 12) throw new SecurityException("Invalid enrollment nonce");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        cipher.updateAAD(aad(pkg, id, version, deadline, targets));
        byte[] plain = cipher.doFinal(Base64.decode(envelope.getString("data"), Base64.NO_WRAP));
        try { return new Opened(id, version, new String(plain, StandardCharsets.UTF_8).toCharArray(), targets); }
        finally { Arrays.fill(plain, (byte) 0); }
    }

    private byte[] aad(String pkg, String id, long version, long deadline, Map<String, Long> targets) {
        return ("FingerprintPay enrollment v1:" + owner.backend.name() + ":" + owner.uid + ":" + pkg
                + ":" + id + ":" + version + ":" + deadline + EnrollmentTargets.binding(targets)).getBytes(StandardCharsets.UTF_8);
    }
    @Override public synchronized void close() { closed = true; pending.clear(); Arrays.fill(key, (byte) 0); }
}
