package com.surcumference.fingerprint.storage;

import android.content.Context;
import org.json.JSONObject;

public final class XposedRuntime {
    public static boolean active() { return XposedActivation.frameworkVersion() > 0 || FrameworkSettings.api() > 0; }
    public static String framework() { return FrameworkSettings.api() > 0 ? FrameworkSettings.framework() : XposedActivation.frameworkName(); }
    public static JSONObject read(Context context, String pkg) throws Exception {
        if (!ConfigContract.PACKAGES.contains(pkg)) throw new IllegalArgumentException("Unknown application");
        int api = XposedActivation.frameworkVersion();
        if (api == 0) api = FrameworkSettings.api();
        JSONObject module = new JSONObject().put("active", api > 0).put("frameworkVersion", api)
                .put("framework", FrameworkSettings.api() > 0 ? FrameworkSettings.framework() : XposedActivation.frameworkName());
        return new JSONObject().put("module", module);
    }

    private XposedRuntime() {}
}
