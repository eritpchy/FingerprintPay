package com.surcumference.fingerprint.xposed;

import android.app.Application;
import com.hjq.toast.Toaster;
import com.surcumference.fingerprint.bean.PluginType;
import com.surcumference.fingerprint.plugin.PluginApp;
import com.surcumference.fingerprint.plugin.PluginFactory;
import com.surcumference.fingerprint.util.ApplicationUtils;
import com.surcumference.fingerprint.util.Task;
import com.surcumference.fingerprint.util.Umeng;
import com.surcumference.fingerprint.network.update.UpdateFactory;

final class XposedHost {
    static void initialize(String pkg) {
        String active = System.getProperty("fingerprintpay.active.backend");
        if (active != null && !PluginType.Xposed.name().equals(active)) return;
        PluginApp.setup(PluginType.Xposed);
        com.surcumference.fingerprint.sensor.SensorLocation.setPropertySource(context ->
                com.surcumference.fingerprint.storage.ConfigStores.forContext(context)
                        .request(new org.json.JSONObject().put("op", "sensorProperties")
                                .put("package", pkg).put("user", android.os.Process.myUid() / 100000))
                        .getJSONObject("properties"));
        Task.onApplicationReady(() -> {
            Application app = ApplicationUtils.getApplication();
            if (!pkg.equals(app.getPackageName())) return;
            Toaster.init(app);
            Task.onMain(1000, () -> Umeng.init(app));
            UpdateFactory.lazyUpdateWhenActivityAlive();
            PluginFactory.register(app, PluginFactory.loadPlugin(app, pkg));
        });
    }
    private XposedHost() {}
}
