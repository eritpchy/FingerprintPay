package com.surcumference.fingerprint.xposed;

import android.app.Application;
import android.os.ParcelFileDescriptor;
import android.content.SharedPreferences;
import androidx.annotation.Keep;
import com.hjq.toast.Toaster;
import com.surcumference.fingerprint.bean.PluginType;
import com.surcumference.fingerprint.plugin.PluginApp;
import com.surcumference.fingerprint.plugin.PluginFactory;
import com.surcumference.fingerprint.storage.ConfigContract;
import com.surcumference.fingerprint.storage.FrameworkSettings;
import com.surcumference.fingerprint.util.ApplicationUtils;
import com.surcumference.fingerprint.util.Task;
import com.surcumference.fingerprint.util.Umeng;
import com.surcumference.fingerprint.network.update.UpdateFactory;
import io.github.libxposed.api.XposedModule;

@Keep
public final class ModernModule extends XposedModule implements FrameworkSettings.Reader {
    @Override public SharedPreferences settings(String group) { return getRemotePreferences(group); }
    @Override public ParcelFileDescriptor open(String name) throws java.io.IOException { return openRemoteFile(name); }

    @Override public void onPackageReady(PackageReadyParam param) {
        String pkg = param.getPackageName();
        if (!param.isFirstPackage() || !ConfigContract.PACKAGES.contains(pkg)) return;
        String active = System.getProperty("fingerprintpay.active.backend");
        if (active != null && !PluginType.Xposed.name().equals(active)) return;
        PluginApp.setup(PluginType.Xposed);
        FrameworkSettings.reader = this;
        Task.onApplicationReady(() -> {
            Application app = ApplicationUtils.getApplication();
            if (!pkg.equals(app.getPackageName())) return;
            Toaster.init(app);
            Task.onMain(1000, () -> Umeng.init(app));
            UpdateFactory.lazyUpdateWhenActivityAlive();
            PluginFactory.register(app, PluginFactory.loadPlugin(app, pkg));
        });
    }
}
