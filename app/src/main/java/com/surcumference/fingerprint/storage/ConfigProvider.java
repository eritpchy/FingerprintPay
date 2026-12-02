package com.surcumference.fingerprint.storage;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import org.json.JSONObject;

public final class ConfigProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        if (!"request".equals(method) || extras == null || Binder.getCallingUid() != android.os.Process.myUid())
            throw new SecurityException("Management access required");
        Bundle result = new Bundle();
        try {
            String raw = extras.getString("request", "");
            if (raw.length() > 65536) throw new IllegalArgumentException("Request too large");
            JSONObject request = new JSONObject(raw);
            if (request.getInt("user") != android.os.Process.myUid() / 100000)
                throw new SecurityException("Wrong management user");
            JSONObject response = com.surcumference.fingerprint.runtime.worker.RuntimeWorker.apk(getContext()).request(request, false);
            if ("patch".equals(request.optString("op")) && request.getJSONObject("values").has("show_icon"))
                LauncherIcon.setVisible(getContext(), response.getJSONObject("globals").getBoolean("show_icon"));
            result.putString("response", response.toString());
        } catch (Exception failure) {
            try { result.putString("response", com.surcumference.fingerprint.runtime.worker.RuntimeWorker.failure(failure).toString()); }
            catch (Exception ignored) { result.putString("response", "{\"ok\":false}"); }
        }
        return result;
    }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { throw new SecurityException("Use the configuration protocol"); }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { throw new SecurityException("Use the configuration protocol"); }
    @Override public int delete(Uri u, String s, String[] a) { throw new SecurityException("Use the configuration protocol"); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new SecurityException("Use the configuration protocol"); }
}
