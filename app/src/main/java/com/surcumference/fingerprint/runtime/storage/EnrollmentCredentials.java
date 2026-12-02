package com.surcumference.fingerprint.runtime.storage;

import android.content.Context;
import com.surcumference.fingerprint.storage.ConfigContract;
import com.surcumference.fingerprint.storage.SoftwarePasswordCipher;
import com.surcumference.fingerprint.storage.TeePasswordCipher;
import java.security.GeneralSecurityException;
import java.security.ProviderException;
import javax.crypto.Cipher;
import org.json.JSONObject;

public final class EnrollmentCredentials implements EnrollmentSession.Credentials {
    public interface Settings { boolean enabled(String application) throws Exception; }
    private final Context context;
    private JSONObject host;
    private String preparedApplication, preparedTransaction;
    private final WorkerIdentity owner;
    private final CredentialStore store;
    private final SoftwarePasswordCipher software;
    private final Settings settings;
    private final boolean allowSoftware;
    private CredentialStore.Protection protection;
    private org.json.JSONArray sharedMembers;

    public EnrollmentCredentials(Context context, WorkerIdentity owner, CredentialStore store,
                                 Settings settings, boolean allowSoftware) throws Exception {
        if (owner == null || owner.uid != android.os.Process.myUid() || store == null || settings == null)
            throw new SecurityException("Enrollment worker required");
        this.context = context; this.owner = owner; this.store = store; this.settings = settings; this.allowSoftware = allowSoftware;
        software = store.softwareCipher();
    }

    @Override public boolean enabled(String application) throws Exception { return settings.enabled(application); }
    @Override public long version(String application) throws Exception {
        JSONObject record = store.read(application);
        return record == null ? 0 : record.getLong("version");
    }
    @Override public Cipher prepare(String application, String transaction) throws Exception {
        sharedMembers = null;
        preparedApplication = null; preparedTransaction = null;
        JSONObject current = store.read(application);
        if (current != null && transaction.equals(current.optString("transaction")))
            throw new SecurityException("Enrollment transaction already committed");
        protection = null; host = ApplicationIdentity.read(context, application);
        preparedApplication = application; preparedTransaction = transaction;
        try {
            return TeePasswordCipher.encryption(alias(application, transaction, false), hardware -> protection = hardware
                    ? CredentialStore.Protection.HARDWARE_AUTH_BOUND : CredentialStore.Protection.KEYSTORE_AUTH_BOUND);
        } catch (GeneralSecurityException | ProviderException | SecurityException failure) {
            TeePasswordCipher.discard(alias(application, transaction, false));
            if (!allowSoftware) throw failure;
            protection = CredentialStore.Protection.SOFTWARE;
            return null;
        }
    }
    @Override public CredentialStore.Protection protection() { return protection; }
    @Override public JSONObject encrypt(String application, String transaction, Cipher cipher, char[] password) throws Exception {
        String alias = alias(application, transaction, protection == CredentialStore.Protection.SOFTWARE);
        return protection == CredentialStore.Protection.SOFTWARE
                ? software.encrypt(alias, new String(password)) : TeePasswordCipher.encrypt(cipher, alias, new String(password));
    }
    @Override public void commit(String application, String transaction, long expectedVersion, JSONObject record) throws Exception {
        if (!ApplicationIdentity.matches(host, ApplicationIdentity.read(context, application)))
            throw new SecurityException("Application changed during enrollment");
        store.commit(application, expectedVersion, transaction, record.put("host", host), protection);
        preparedApplication = null; preparedTransaction = null;
    }
    @Override public void discard(String application, String transaction) {
        if (!application.equals(preparedApplication) || !transaction.equals(preparedTransaction)) return;
        try {
            if ("shared".equals(application) && sharedMembers != null) {
                for (int i = 0; i < sharedMembers.length(); i++) {
                    JSONObject saved = store.read(sharedMembers.getJSONArray(i).getString(0));
                    if (saved != null && transaction.equals(saved.optString("transaction"))) return;
                }
            } else {
                JSONObject saved = store.read(application);
                if (saved != null && transaction.equals(saved.optString("transaction"))) return;
            }
        } catch (Exception uncertain) { return; }
        preparedApplication = null; preparedTransaction = null;
        TeePasswordCipher.discard(alias(application, transaction, false));
        software.discard(alias(application, transaction, true));
    }
    private String alias(String application, String transaction, boolean fallback) {
        return fallback ? ConfigContract.softwareAlias(owner.keyNamespace(), owner.userId, application, transaction)
                : ConfigContract.teeAlias(owner.keyNamespace(), owner.userId, application, transaction);
    }

    @Override public Cipher prepareShared(java.util.Map<String, Long> targets, String transaction) throws Exception {
        preparedApplication = null; preparedTransaction = null; protection = null;
        sharedMembers = new org.json.JSONArray();
        for (java.util.Map.Entry<String, Long> target : new java.util.TreeMap<>(targets).entrySet()) {
            JSONObject current = store.read(target.getKey());
            if (current != null && transaction.equals(current.optString("transaction")))
                throw new SecurityException("Enrollment transaction already committed");
            JSONObject identity = ApplicationIdentity.read(context, target.getKey());
            sharedMembers.put(new org.json.JSONArray().put(target.getKey()).put(target.getValue() + 1)
                    .put(identity.getInt("uid")).put(identity.getLong("installed")).put(identity.getJSONArray("signers")));
        }
        preparedApplication = "shared"; preparedTransaction = transaction;
        try {
            return TeePasswordCipher.encryption(alias("shared", transaction, false), hardware -> protection = hardware
                    ? CredentialStore.Protection.HARDWARE_AUTH_BOUND : CredentialStore.Protection.KEYSTORE_AUTH_BOUND);
        } catch (GeneralSecurityException | ProviderException | SecurityException failure) {
            TeePasswordCipher.discard(alias("shared", transaction, false));
            if (!allowSoftware) throw failure;
            protection = CredentialStore.Protection.SOFTWARE;
            return null;
        }
    }

    @Override public JSONObject encryptShared(String transaction, Cipher cipher, char[] password) throws Exception {
        if (!"shared".equals(preparedApplication) || !transaction.equals(preparedTransaction) || sharedMembers == null)
            throw new SecurityException("Shared enrollment unavailable");
        String alias = alias("shared", transaction, protection == CredentialStore.Protection.SOFTWARE);
        return protection == CredentialStore.Protection.SOFTWARE ? software.encrypt(alias, new String(password), sharedMembers)
                : TeePasswordCipher.encrypt(cipher, alias, new String(password), sharedMembers);
    }

    @Override public void commitShared(java.util.Map<String, Long> targets, String transaction, JSONObject record) throws Exception {
        if (sharedMembers == null || !sharedMembers.toString().equals(record.getJSONArray("members").toString()))
            throw new SecurityException("Shared enrollment scope changed");
        for (String pkg : targets.keySet())
            if (!ApplicationIdentity.matches(com.surcumference.fingerprint.storage.SharedPasswordRecord.host(
                    com.surcumference.fingerprint.storage.SharedPasswordRecord.member(record, pkg)), ApplicationIdentity.read(context, pkg)))
                throw new SecurityException("Application changed during enrollment");
        store.commitShared(targets, transaction, record, protection);
        preparedApplication = null; preparedTransaction = null; sharedMembers = null;
    }

    @Override public void discardShared(String transaction) { discard("shared", transaction); sharedMembers = null; }
}
