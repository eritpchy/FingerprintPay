package com.surcumference.fingerprint.runtime.storage;

import com.surcumference.fingerprint.storage.ConfigContract;
import java.util.Arrays;
import org.json.JSONObject;

public final class RuntimeConfigEndpoint {
    public interface Status { JSONObject read() throws Exception; }
    private final WorkerIdentity owner;
    private final RuntimeSettings settings;
    private final CredentialStore credentials;
    private final EnrollmentSession enrollment;
    private final EnrollmentEnvelope envelopes;
    private final Status status;

    public RuntimeConfigEndpoint(WorkerIdentity owner, RuntimeSettings settings, CredentialStore credentials,
                                 EnrollmentSession enrollment, EnrollmentEnvelope envelopes, Status status) {
        this.owner = owner; this.settings = settings; this.credentials = credentials;
        this.enrollment = enrollment; this.envelopes = envelopes; this.status = status;
    }

    public JSONObject seal(String application, long version, char[] password) throws Exception {
        if (!settings.enabled(application)) throw new IllegalStateException("Enable this application and accept the license first");
        return envelopes.seal(application, version, password);
    }

    public JSONObject sealShared(String application, long version, org.json.JSONArray values, char[] password) throws Exception {
        java.util.Map<String, Long> targets = EnrollmentTargets.parse(values);
        if (!Long.valueOf(version).equals(targets.get(application))) throw new SecurityException("Wrong enrollment anchor");
        for (String pkg : targets.keySet()) if (!settings.enabled(pkg)) throw new IllegalStateException("Enable this application and accept the license first");
        return envelopes.seal(application, version, password, targets);
    }

    public synchronized JSONObject request(JSONObject request, boolean rootTransport) throws Exception {
        if (request.toString().length() > 65536 || request.getInt("user") != owner.userId)
            throw new SecurityException("Wrong enrollment user or request size");
        String operation = request.getString("op"), application = request.getString("package");
        if (!ConfigContract.PACKAGES.contains(application)) throw new SecurityException("Unsupported settings target");
        switch (operation) {
            case "read": return settings.read(application);
            case "runtimeStatus":
                JSONObject runtime = status.read();
                runtime.put("normalPrompt", true);
                boolean xposed = owner.backend == com.surcumference.fingerprint.runtime.core.WindowIdentity.Backend.Xposed;
                JSONObject scope = new JSONObject().put("kind", "system").put("backend", owner.backend.name())
                        .put("connected", runtime.optBoolean("connected"));
                org.json.JSONArray required = new org.json.JSONArray().put(xposed ? "system" : "system_server");
                if (xposed) {
                    scope.put("apkActive", com.surcumference.fingerprint.storage.XposedRuntime.active())
                            .put("framework", com.surcumference.fingerprint.storage.XposedRuntime.framework());
                }
                runtime.put("scope", scope.put("required", required)).put("target", new JSONObject()
                        .put("package", application).put("user", owner.userId)
                        .put("scope", settings.inScope(application)));
                return new JSONObject().put("ok", true).put("runtime", runtime);
            case "patch":
                JSONObject result = settings.patch(application, request.getLong("revision"), request.getJSONObject("values"));
                enrollment.cancelActive();
                return result;
            case "cancelPassword":
                enrollment.cancel(application, request.getString("id"));
                return new JSONObject().put("ok", true);
            case "passwordStatus":
                return new JSONObject().put("ok", true).put("pending", enrollment.status(application, request.getString("id")));
            case "password":
                JSONObject current = settings.read(application);
                settings.checkRevision(request.getLong("revision"));
                long version = request.getLong("credentialVersion");
                java.util.Map<String, Long> targets = request.has("targets") ? EnrollmentTargets.parse(request.getJSONArray("targets")) : null;
                if (targets != null && !Long.valueOf(version).equals(targets.get(application))) throw new SecurityException("Wrong enrollment anchor");
                if (request.has("password") && request.getString("password").isEmpty()) {
                    enrollment.cancelActive();
                    credentials.clear(application, version);
                    return settings.read(application);
                }
                JSONObject pending;
                if (rootTransport) {
                    char[] password = request.getString("password").toCharArray();
                    try { pending = targets == null ? enrollment.begin(application, password, version, request.getString("transaction"))
                            : enrollment.beginShared(application, targets, password, request.getString("transaction")); }
                    finally { Arrays.fill(password, '\0'); request.remove("password"); }
                } else {
                    try (EnrollmentEnvelope.Opened opened = envelopes.open(application, request.getJSONObject("sealed"))) {
                        if (opened.credentialVersion != version) throw new SecurityException("Enrollment version mismatch");
                        if (!java.util.Objects.equals(targets, opened.targets)) throw new SecurityException("Enrollment scope mismatch");
                        pending = targets == null ? enrollment.begin(application, opened.password, version, opened.transaction)
                                : enrollment.beginShared(application, targets, opened.password, opened.transaction);
                    }
                }
                return current.put("pending", pending);
            default: throw new SecurityException("Management operation unavailable");
        }
    }
}
