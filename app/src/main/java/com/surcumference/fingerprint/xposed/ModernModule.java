package com.surcumference.fingerprint.xposed;

import androidx.annotation.Keep;
import com.surcumference.fingerprint.runtime.bridge.SystemBootstrap;
import io.github.libxposed.api.XposedModule;

@Keep
public final class ModernModule extends XposedModule {
    @Override public void onSystemServerStarting(SystemServerStartingParam param) {
        SystemBootstrap.start("Xposed");
    }
}
