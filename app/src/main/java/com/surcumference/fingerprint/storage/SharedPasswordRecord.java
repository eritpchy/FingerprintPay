package com.surcumference.fingerprint.storage;

import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

public final class SharedPasswordRecord {
    public static boolean shared(JSONObject record) { return record.has("members"); }

    public static JSONArray member(JSONObject record, String pkg) throws Exception {
        JSONArray members = record.getJSONArray("members"), found = null;
        if (members.length() < 1 || members.length() > ConfigContract.PACKAGES.size())
            throw new SecurityException("Invalid shared credential scope");
        String previous = "";
        for (int i = 0; i < members.length(); i++) {
            JSONArray value = members.getJSONArray(i);
            String application = value.getString(0);
            if (value.length() != 5 || !ConfigContract.PACKAGES.contains(application)
                    || application.compareTo(previous) <= 0 || value.getLong(1) <= 0
                    || value.getInt(2) < 10000 || value.getLong(3) <= 0)
                throw new SecurityException("Invalid shared credential member");
            previous = application;
            JSONArray signers = value.getJSONArray(4);
            String last = "";
            if (signers.length() < 1 || signers.length() > 8) throw new SecurityException("Invalid application signers");
            for (int j = 0; j < signers.length(); j++) {
                String signer = signers.getString(j);
                if (!signer.matches("[0-9a-f]{64}") || signer.compareTo(last) <= 0)
                    throw new SecurityException("Invalid application signer");
                last = signer;
            }
            if (application.equals(pkg)) found = value;
        }
        if (found == null) throw new SecurityException("Application outside shared credential scope");
        return found;
    }

    public static JSONObject host(JSONArray member) throws Exception {
        return new JSONObject().put("uid", member.getInt(2)).put("installed", member.getLong(3))
                .put("signers", new JSONArray(member.getJSONArray(4).toString()));
    }

    public static byte[] aad(JSONObject record) throws Exception {
        String alias = record.getString("keyAlias");
        return (shared(record) ? alias + ":shared:" + record.getJSONArray("members").toString() : alias)
                .getBytes(StandardCharsets.UTF_8);
    }

    private SharedPasswordRecord() { }
}
