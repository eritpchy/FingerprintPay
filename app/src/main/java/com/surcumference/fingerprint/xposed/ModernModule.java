package com.surcumference.fingerprint.xposed;

import android.content.SharedPreferences;
import android.os.ParcelFileDescriptor;
import androidx.annotation.Keep;
import com.surcumference.fingerprint.runtime.bridge.SystemBootstrap;
import com.surcumference.fingerprint.storage.ConfigContract;
import com.surcumference.fingerprint.storage.FrameworkSettings;
import io.github.libxposed.api.XposedModule;

@Keep
public final class ModernModule extends XposedModule implements FrameworkSettings.Reader {
    @Override public SharedPreferences settings(String group) { return getRemotePreferences(group); }
    @Override public ParcelFileDescriptor open(String name) throws java.io.IOException { return openRemoteFile(name); }

    @Override public void onSystemServerStarting(SystemServerStartingParam param) {
        SystemBootstrap.start("Xposed");
    }

    @Override public void onPackageReady(PackageReadyParam param) {
        if (!param.isFirstPackage() || !ConfigContract.usesHostPlugin(param.getPackageName())) return;
        FrameworkSettings.reader = this;
        XposedHost.initialize(param.getPackageName());
    }
}
