package com.surcumference.fingerprint.runtime.storage;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import org.json.JSONArray;
import org.json.JSONObject;

final class ApplicationIdentity {
    static JSONObject read(Context context, String pkg) throws Exception {
        PackageInfo info = context.getPackageManager().getPackageInfo(pkg,
                Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES);
        Signature[] signatures = Build.VERSION.SDK_INT >= 28 && info.signingInfo != null
                ? info.signingInfo.getApkContentsSigners() : info.signatures;
        if (info.applicationInfo == null || info.applicationInfo.uid / 100000 != android.os.Process.myUid() / 100000
                || signatures == null || signatures.length == 0 || info.firstInstallTime <= 0)
            throw new SecurityException("Application identity unavailable");
        ArrayList<String> hashes = new ArrayList<>();
        for (Signature signature : signatures) {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray());
            StringBuilder hash = new StringBuilder();
            for (byte value : digest) hash.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
            hashes.add(hash.toString());
        }
        Collections.sort(hashes);
        return new JSONObject().put("uid", info.applicationInfo.uid).put("installed", info.firstInstallTime)
                .put("signers", new JSONArray(hashes));
    }
    static boolean matches(JSONObject first, JSONObject second) throws Exception {
        return first != null && second != null && first.getInt("uid") == second.getInt("uid")
                && first.getLong("installed") == second.getLong("installed")
                && first.getJSONArray("signers").toString().equals(second.getJSONArray("signers").toString());
    }
    private ApplicationIdentity() { }
}
