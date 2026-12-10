package com.surcumference.fingerprint.runtime.storage;

import android.util.AtomicFile;
import android.util.Log;
import com.surcumference.fingerprint.storage.ConfigContract;
import com.surcumference.fingerprint.storage.LegacySkippedVersion;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import org.json.JSONObject;

public final class RuntimeSettings {
    private android.content.Context context;
    public void sensorContext(android.content.Context context) { this.context = context; com.surcumference.fingerprint.sensor.SensorLocation.underDisplay(context); }
    private final WorkerIdentity owner;
    private final CredentialStore credentials;
    private final AtomicFile file;
    private JSONObject document;

    public RuntimeSettings(WorkerIdentity owner, CredentialStore credentials, File directory) throws Exception {
        this.owner = owner; this.credentials = credentials;
        if (owner.uid != android.os.Process.myUid() || !directory.getCanonicalFile().equals(directory.getAbsoluteFile())
                || android.system.Os.stat(directory.getPath()).st_uid != owner.uid
                || (android.system.Os.stat(directory.getPath()).st_mode & 0077) != 0)
            throw new SecurityException("Private worker settings required");
        file = new AtomicFile(new File(directory, "settings-" + owner.backend.name() + ".json"));
        if (file.getBaseFile().exists() || new File(file.getBaseFile().getPath() + ".bak").exists()) {
            if (file.getBaseFile().length() > 65536 || new File(file.getBaseFile().getPath() + ".bak").length() > 65536)
                throw new IllegalStateException("Settings exceed limit");
            document = new JSONObject(new String(file.readFully(), StandardCharsets.UTF_8));
            if (document.getInt("schema") != 1 || document.getInt("uid") != owner.uid
                    || !owner.backend.name().equals(document.getString("backend")))
                throw new SecurityException("Settings owner mismatch");
        } else {
            JSONObject apps = new JSONObject(), globals = new JSONObject().put("license_agree", false)
                    .put("auto_update", true).put("show_icon", true);
            document = new JSONObject().put("schema", 1).put("backend", owner.backend.name()).put("uid", owner.uid)
                    .put("revision", 0).put("apps", apps).put("globals", globals);
            save(document);
        }
    }

    public synchronized void restoreSkippedVersion(android.content.Context context) throws Exception {
        JSONObject globals = document.getJSONObject("globals");
        if (globals.has("skip_xposed")) return;
        String version = LegacySkippedVersion.read(context);
        if (version.isEmpty()) return;
        JSONObject next = new JSONObject(document.toString());
        next.getJSONObject("globals").put("skip_xposed", version);
        next.put("revision", document.getLong("revision") + 1);
        save(next);
        document = next;
    }

    public synchronized JSONObject read(String pkg) throws Exception {
        validatePackage(pkg);
        JSONObject credential = credentials.read(pkg);
        JSONObject settings = appSettings(pkg, credential);
        return new JSONObject().put("ok", true).put("revision", document.getLong("revision"))
                .put("passwordProtection", ConfigContract.TEE_FORMAT).put("settings", settings)
                .put("globals", new JSONObject(document.getJSONObject("globals").toString()))
                .put("applications", ConfigContract.applications()).put("runtimeEnrollment", true).put("runtimeSharedEnrollment", true)
                .put("protection", settings.getBoolean("hasPassword") ? credential.getString("protection") : "NONE");
    }

    public synchronized JSONObject frameworkSnapshot() throws Exception {
        JSONObject copy = new JSONObject(document.toString());
        JSONObject apps = copy.getJSONObject("apps");
        boolean licensed = copy.getJSONObject("globals").optBoolean("license_agree");
        for (String pkg : ConfigContract.PACKAGES) {
            try {
                JSONObject credential = credentials.read(pkg);
                JSONObject state = appSettings(pkg, credential);
                if (licensed && state.optBoolean("scope") && state.optBoolean("switch_on1") && state.optBoolean("hasPassword"))
                    state.put("credential", credential);
                apps.put(pkg, state);
            } catch (Exception failure) {
                apps.remove(pkg);
                reportUnavailable(pkg, failure);
            }
        }
        return copy;
    }

    public synchronized int enabledPaymentMask() throws Exception {
        if (!document.getJSONObject("globals").optBoolean("license_agree")) return 0;
        int mask = 0;
        for (int i = 0; i < ConfigContract.PACKAGES.size(); i++) {
            String pkg = ConfigContract.PACKAGES.get(i);
            try {
                if (!inScope(pkg)) continue;
                JSONObject state = appSettings(pkg, credentials.read(pkg));
                if (!state.optBoolean("hasPassword") || state.optBoolean("switch_on1")) mask |= 1 << i;
            } catch (Exception failure) {
                reportUnavailable(pkg, failure);
            }
        }
        return mask;
    }

    public synchronized boolean inScope(String pkg) throws Exception {
        validatePackage(pkg);
        JSONObject settings = document.getJSONObject("apps").optJSONObject(pkg);
        return (settings == null ? ConfigContract.defaults() : settings).optBoolean("scope");
    }

    public synchronized boolean enabled(String pkg) throws Exception {
        return inScope(pkg) && document.getJSONObject("globals").optBoolean("license_agree");
    }

    private JSONObject appSettings(String pkg, JSONObject credential) throws Exception {
        JSONObject settings = document.getJSONObject("apps").optJSONObject(pkg);
        settings = settings == null ? ConfigContract.defaults() : new JSONObject(settings.toString());
        if (context != null) com.surcumference.fingerprint.sensor.SensorLocation.applyDefault(context, settings);
        boolean present = credential != null && !credential.optBoolean("deleted");
        settings.put("hasPassword", present).put("credentialVersion", credential == null ? 0 : credential.getLong("version"));
        if (credential != null) settings.put("requiresReentry", false);
        if (!present) settings.put("switch_on1", false);
        return settings;
    }

    private static void reportUnavailable(String pkg, Exception failure) {
        Log.w("FingerprintPay", "Payment settings unavailable for " + pkg + ": " + failure.getClass().getSimpleName());
    }

    public synchronized void checkRevision(long expected) throws Exception {
        if (document.getLong("revision") != expected) throw new IllegalStateException("Configuration changed; refresh and retry");
    }

    public synchronized JSONObject patch(String pkg, long expected, JSONObject values) throws Exception {
        validatePackage(pkg); checkRevision(expected);
        JSONObject next = new JSONObject(document.toString()), globals = next.getJSONObject("globals");
        JSONObject settings = next.getJSONObject("apps").optJSONObject(pkg);
        if (settings == null) settings = ConfigContract.defaults();
        for (Iterator<String> names = values.keys(); names.hasNext();) {
            String key = names.next(); Object value = values.get(key); ConfigContract.validate(key, value);
            if (ConfigContract.global(key)) globals.put(key, value); else settings.put(key, value);
        }
        if (values.has("fingerprint_icon")) settings.put("fingerprint_icon_auto", false);
        if (settings.optBoolean("biometric_api")) settings.put("volume_down_monitor_enabled", false);
        JSONObject credential = credentials.read(pkg);
        if (settings.optBoolean("switch_on1") && (!globals.optBoolean("license_agree")
                || credential == null || credential.optBoolean("deleted")))
            throw new IllegalStateException("Accept the license and set a password first");
        if (expected >= 9007199254740990L) throw new IllegalStateException("Configuration version exhausted");
        next.getJSONObject("apps").put(pkg, settings); next.put("revision", expected + 1);
        save(next); document = next;
        return read(pkg);
    }

    private void save(JSONObject value) throws Exception {
        FileOutputStream output = null;
        try { output = file.startWrite(); output.write(value.toString().getBytes(StandardCharsets.UTF_8)); file.finishWrite(output); }
        catch (Exception failure) { file.failWrite(output); throw failure; }
    }
    private static void validatePackage(String pkg) {
        if (!ConfigContract.PACKAGES.contains(pkg)) throw new SecurityException("Unsupported settings target");
    }
}
