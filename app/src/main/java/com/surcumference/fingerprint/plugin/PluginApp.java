package com.surcumference.fingerprint.plugin;

import com.surcumference.fingerprint.bean.PluginType;

public class PluginApp {

    private static final String ACTIVE_BACKEND = "fingerprintpay.active.backend";
    private static PluginType sPluginType = null;

    public static boolean useXposed() {
        if (trySetup(PluginType.Xposed)) return true;
        android.util.Log.i("FingerprintPay", "Xposed skipped: native backend selected");
        return false;
    }

    public static void setup(PluginType pluginType) {
        if (!trySetup(pluginType)) throw new IllegalStateException("Another FingerprintPay backend is active");
    }

    private static boolean trySetup(PluginType pluginType) {
        java.util.Properties properties = System.getProperties();
        synchronized (properties) {
            String active = properties.getProperty(ACTIVE_BACKEND);
            if (active != null && !active.equals(pluginType.name())) return false;
            properties.setProperty(ACTIVE_BACKEND, pluginType.name());
            sPluginType = pluginType;
            return true;
        }
    }

    public static void setup(String pluginTypeName) {
        for (PluginType pluginType: PluginType.values()) {
            if (pluginType.name().equalsIgnoreCase(pluginTypeName)) {
                setup(pluginType);
                return;
            }
        }
        throw new RuntimeException("Unsupported plugin type:" + pluginTypeName);
    }

    public static PluginType getCurrentType() {
        if (sPluginType == null) {
            throw new NullPointerException("PluginApp not initial yet");
        }
        return sPluginType;
    }

}
