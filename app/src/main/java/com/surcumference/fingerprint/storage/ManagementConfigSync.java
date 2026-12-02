package com.surcumference.fingerprint.storage;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.util.Log;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class ManagementConfigSync implements Application.ActivityLifecycleCallbacks {
    private final Application app;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private int started;

    public ManagementConfigSync(Application app) { this.app = app; }

    @Override public void onActivityStarted(Activity activity) {
        if (started++ == 0) schedule("foreground");
    }

    @Override public void onActivityStopped(Activity activity) {
        if (--started == 0) schedule("background");
    }

    private void schedule(String transition) {
        worker.execute(() -> {
            try {
                FrameworkSettings.awaitPreviouslyPublishedService(app);
                ConfigEndpoint.get(app).syncSettings(transition);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception failure) {
                Log.w("FingerprintPay", "Settings sync failed on " + transition, failure);
            }
        });
    }

    @Override public void onActivityCreated(Activity activity, Bundle state) {}
    @Override public void onActivityResumed(Activity activity) {}
    @Override public void onActivityPaused(Activity activity) {}
    @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
    @Override public void onActivityDestroyed(Activity activity) {}
}
