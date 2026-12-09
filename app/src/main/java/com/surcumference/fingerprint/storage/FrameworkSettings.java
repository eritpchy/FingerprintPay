package com.surcumference.fingerprint.storage;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import org.json.JSONObject;
import com.surcumference.fingerprint.sensor.SensorProperties;

public final class FrameworkSettings {
    public interface Reader {
        SharedPreferences settings(String group);
        ParcelFileDescriptor open(String name) throws IOException;
    }
    public static volatile Reader reader;
    private static volatile XposedService service;
    private static final String FENCE = "settings-revision";
    private static long published = -1;
    private static long logged = -1;
    private static String group(String pkg) { return "settings." + pkg; }

    public static void listen(Context app) {
        XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
            @Override public void onServiceBind(XposedService connected) {
                synchronized (FrameworkSettings.class) {
                    service = connected;
                    FrameworkSettings.class.notifyAll();
                    published = -1;
                }
                com.surcumference.fingerprint.util.Task.onBackground(() -> ConfigEndpoint.get(app).restoreLauncher());
            }
            @Override public void onServiceDied(XposedService disconnected) {
                synchronized (FrameworkSettings.class) {
                    if (service == disconnected) { service = null; published = -1; }
                }
            }
        });
    }
    static int api() { XposedService s = service; return s == null ? 0 : s.getApiVersion(); }
    static String framework() { XposedService s = service; return s == null ? "Xposed" : s.getFrameworkName(); }

    private static File publicationMarker(Context c) { return new File(c.getNoBackupFilesDir(), "remote-settings-published"); }
    public static synchronized void awaitPreviouslyPublishedService(Context c) throws InterruptedException {
        if (!publicationMarker(c).exists() || XposedActivation.frameworkVersion() > 0) return;
        long deadline = android.os.SystemClock.elapsedRealtime() + 2500;
        while (service == null) {
            long remaining = deadline - android.os.SystemClock.elapsedRealtime();
            if (remaining <= 0) return;
            FrameworkSettings.class.wait(remaining);
        }
    }
    private static int boot(Context c) {
        return android.provider.Settings.Global.getInt(c.getContentResolver(), "boot_count", -1);
    }
    private static void fence(long revision) throws IOException {
        try (DataOutputStream out = new DataOutputStream(new ParcelFileDescriptor.AutoCloseOutputStream(service.openRemoteFile(FENCE)))) {
            out.writeLong(revision);
        }
    }
    static synchronized void invalidate(Context c) throws IOException {
        if (service == null) {
            try { awaitPreviouslyPublishedService(c); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while connecting to framework settings", interrupted);
            }
        }
        if (service == null) {
            if (publicationMarker(c).exists() && XposedActivation.frameworkVersion() == 0)
                throw new IOException("Framework settings service disconnected");
            return;
        }
        fence(-1);
        published = -1;
    }
    static synchronized boolean publish(Context c, JSONObject document, boolean force) throws Exception {
        long revision = document.getLong("revision");
        if (service == null) return false;
        if (!force && published == revision) return true;
        published = -1;
        File marker = publicationMarker(c);
        if (!marker.isFile() && !marker.createNewFile()) throw new IOException("Cannot track remote settings");
        fence(-1);
        int publishedBoot = boot(c);
        if (publishedBoot < 0) throw new IOException("Cannot identify current boot");
        JSONObject properties = SensorProperties.snapshot(c);
        for (String pkg : ConfigContract.PACKAGES) {
            JSONObject source = document.getJSONObject("apps").optJSONObject(pkg);
            JSONObject settings = source == null ? ConfigContract.defaults() : new JSONObject(source.toString());
            try { ConfigContract.credential(settings, document.getJSONObject("globals"), settings.optLong("credentialVersion")); }
            catch (SecurityException disabled) { settings.remove("secret"); }
            settings.remove("legacySecret");
            JSONObject record = new JSONObject().put("settings",settings).put("revision",revision)
                    .put("package",pkg).put("boot",publishedBoot).put("user",Process.myUid()/100000).put("ok",true)
                    .put("globals",document.getJSONObject("globals")).put("sensorProperties",properties)
                    .put("passwordProtection",ConfigContract.TEE_FORMAT).put("pending",new JSONObject());
            if (!service.getRemotePreferences(group(pkg)).edit().putString("record",record.toString()).commit())
                throw new IOException("Remote settings commit failed");
        }
        fence(revision);
        published = revision;
        return true;
    }
    static synchronized void notifyPending(String pkg, String op) throws IOException {
        if (service != null && !service.getRemotePreferences(group(pkg)).edit()
                .putLong(op, System.currentTimeMillis()+120000).commit())
            throw new IOException("Cannot notify the host");
    }

    static JSONObject read(Context c, JSONObject request) throws Exception {
        String pkg = c.getPackageName(), op = request.optString("op");
        if (!ConfigContract.PACKAGES.contains(pkg) || !pkg.equals(request.optString("package"))
                || request.optInt("user",Process.myUid()/100000) != Process.myUid()/100000)
            throw new SecurityException("Wrong settings owner");
        if (!"read".equals(op) && !"credential".equals(op) && !"sensorProperties".equals(op)
                && !"pendingPassword".equals(op) && !"pendingDonation".equals(op)) return null;
        SharedPreferences prefs = reader.settings(group(pkg));
        String raw = prefs.getString("record",null);
        if (raw == null) return null;
        JSONObject record = new JSONObject(raw);
        if (!current(record.getLong("revision"))) {
            if ("credential".equals(op)) throw new SecurityException("Framework credential revoked or not synchronized");
            return null;
        }
        if (!pkg.equals(record.getString("package")) || record.getInt("user") != Process.myUid()/100000)
            throw new SecurityException("Incorrect framework settings");
        if (op.startsWith("pending")) {
            long remaining = prefs.getLong(op,0) - System.currentTimeMillis();
            return remaining > 0 && remaining <= 120000 ? null : new JSONObject().put("ok",true).put("pending",new JSONObject());
        }
        if ("sensorProperties".equals(op)) return SensorProperties.fromSnapshot(c,record.getJSONObject("sensorProperties"));
        if ("credential".equals(op)) {
            JSONObject result = ConfigContract.credential(record.getJSONObject("settings"), record.getJSONObject("globals"),
                    request.getLong("credentialVersion"));
            if (!current(record.getLong("revision"))) throw new SecurityException("Framework credential changed while reading");
            android.util.Log.i("FingerprintPay", "Remote credential " + pkg + " revision " + record.getLong("revision")
                    + " version " + request.getLong("credentialVersion"));
            return result;
        }
        record.getJSONObject("settings").remove("secret");
        record.getJSONObject("settings").remove("legacySecret");
        record.remove("sensorProperties");
        if (logged != record.getLong("revision")) {
            logged = record.getLong("revision");
            android.util.Log.i("FingerprintPay","Remote Preferences " + pkg + " revision " + logged
                    + " hideDialog " + record.getJSONObject("settings").optBoolean("hide_fingerprint_dialog"));
        }
        return record;
    }
    private static boolean current(long revision) throws IOException {
        if (revision < 0) return false;
        try (DataInputStream in = new DataInputStream(new ParcelFileDescriptor.AutoCloseInputStream(reader.open(FENCE)))) {
            return in.readLong() == revision;
        }
    }
    private FrameworkSettings() {}
}
