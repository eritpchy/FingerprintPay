package com.surcumference.fingerprint.activity;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Toast;
import com.surcumference.fingerprint.storage.ConfigContract;
import com.surcumference.fingerprint.util.Config;
import com.surcumference.fingerprint.util.Task;

public final class SkipVersionActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        String version = getIntent().getStringExtra("version");
        if (!ConfigContract.PACKAGES.contains(getCallingPackage()) || !Config.validSkipVersion(version)) {
            finish();
            return;
        }
        Task.onBackground(() -> {
            boolean saved;
            try {
                com.surcumference.fingerprint.storage.FrameworkSettings.awaitPreviouslyPublishedService(this);
                Config.from(this).setSkipVersion(version);
                saved = true;
            } catch (Exception unavailable) {
                saved = false;
            }
            String message = saved ? "已跳过该版本" : "未能保存跳过版本";
            Task.onMain(() -> {
                if (isDestroyed()) return;
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
                finish();
            });
        });
    }
}
