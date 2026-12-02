package com.surcumference.fingerprint.xposed;

import androidx.annotation.Keep;
import com.surcumference.fingerprint.runtime.bridge.SystemBootstrap;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

@Keep
public final class XposedInit implements IXposedHookLoadPackage {
    @Override public void handleLoadPackage(LoadPackageParam param) {
        if ("android".equals(param.packageName) && "android".equals(param.processName))
            SystemBootstrap.start("Xposed");
    }
}
