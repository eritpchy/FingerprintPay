package com.surcumference.fingerprint.storage;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Uri;
import android.os.Bundle;
import com.surcumference.fingerprint.bean.PluginType;
import com.surcumference.fingerprint.plugin.PluginApp;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

public final class ConfigStores {
    public static ConfigStore forContext(Context context) {
        if (!com.surcumference.fingerprint.BuildConfig.APPLICATION_ID.equals(context.getPackageName()))
            throw new SecurityException("Host configuration access is unavailable");
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        return request -> {
            Bundle args = new Bundle(); args.putString("request", request.toString());
            Bundle result = app.getContentResolver().call(Uri.parse("content://" + ConfigContract.AUTHORITY), "request", null, args);
            if (result == null) throw new IllegalStateException("Configuration provider unavailable");
            return checked(new JSONObject(result.getString("response", "{}")));
        };
    }
    public static JSONObject checked(JSONObject response) {
        if (!response.optBoolean("ok")) throw new IllegalStateException(response.optString("error", "Configuration unavailable"));
        return response;
    }
    @androidx.annotation.Keep
    public static JSONObject socketRequest(JSONObject request) throws Exception {
        try (LocalSocket socket = new LocalSocket()) {
            socket.connect(new LocalSocketAddress(ConfigContract.SOCKET, LocalSocketAddress.Namespace.ABSTRACT));
            socket.setSoTimeout(1500);
            if (socket.getPeerCredentials().getUid() != 0) throw new SecurityException("Untrusted configuration service");
            byte[] data = request.toString().getBytes(StandardCharsets.UTF_8);
            if (data.length > 65536) throw new IllegalArgumentException("Request too large");
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            out.writeInt(data.length);
            out.write(data);
            out.flush();
            DataInputStream in = new DataInputStream(socket.getInputStream());
            int size = in.readInt();
            if (size < 1 || size > 65536) throw new IllegalStateException("Invalid response length");
            byte[] response = new byte[size];
            in.readFully(response);
            return checked(new JSONObject(new String(response, StandardCharsets.UTF_8)));
        }
    }
    private ConfigStores() {}
}
