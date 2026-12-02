package com.surcumference.fingerprint.xposed;

import androidx.annotation.Keep;
import com.surcumference.fingerprint.BuildConfig;
import com.surcumference.fingerprint.runtime.bridge.SystemBootstrap;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

@Keep
public final class XposedInit implements IXposedHookLoadPackage {
    @Override public void handleLoadPackage(LoadPackageParam param) {
        if ("android".equals(param.packageName) && "android".equals(param.processName)) {
            try { SystemBootstrap.start("Xposed"); }
            catch (Throwable failure) { android.util.Log.e("FingerprintPay", "System bridge unavailable"); }
        } else if (BuildConfig.APPLICATION_ID.equals(param.packageName)) {
            XposedHelpers.findAndHookMethod("com.surcumference.fingerprint.storage.XposedActivation", param.classLoader,
                    "frameworkVersion", XC_MethodReplacement.returnConstant(XposedBridge.getXposedVersion()));
            String tag = String.valueOf(XposedHelpers.getStaticObjectField(XposedBridge.class, "TAG"));
            String framework = tag.contains("Vector") ? "Vector" : tag.contains("LSPosed") ? "LSPosed" : "Xposed";
            XposedHelpers.findAndHookMethod("com.surcumference.fingerprint.storage.XposedActivation", param.classLoader,
                    "frameworkName", XC_MethodReplacement.returnConstant(framework));
            if (android.os.Build.VERSION.SDK_INT >= 28 && android.os.Build.VERSION.SDK_INT < 35) {
                try {
                    Class<?> runtime = XposedHelpers.findClass("dalvik.system.VMRuntime", null);
                    Object instance = XposedHelpers.callStaticMethod(runtime, "getRuntime");
                    XposedHelpers.callMethod(instance, "setHiddenApiExemptions",
                            (Object) new String[]{"Landroid/hardware/biometrics/CryptoObject;->getOpId()J"});
                } catch (Throwable failure) {
                    android.util.Log.w("FingerprintPay", "Legacy biometric operation handle unavailable", failure);
                }
            }
        } else if (param.isFirstApplication && com.surcumference.fingerprint.storage.ConfigContract.usesHostPlugin(param.packageName)) {
            XposedHost.initialize(param.packageName);
        }
    }
}
