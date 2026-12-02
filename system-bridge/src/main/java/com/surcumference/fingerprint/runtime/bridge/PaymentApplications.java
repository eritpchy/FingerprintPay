package com.surcumference.fingerprint.runtime.bridge;

import com.surcumference.fingerprint.bridge.BuildConfig;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class PaymentApplications {
    public static final List<String> PACKAGES = Collections.unmodifiableList(Arrays.asList(BuildConfig.PAYMENT_PACKAGE.clone()));
    public static final Set<String> TARGETS = Collections.unmodifiableSet(new HashSet<>(PACKAGES));
    public static final int MASK = (1 << PACKAGES.size()) - 1;
    public static String name(int index) { return BuildConfig.PAYMENT_NAME[index]; }
    public static String icon(int index) { return BuildConfig.PAYMENT_ICON[index]; }
    public static boolean alipay(String pkg) {
        int index = PACKAGES.indexOf(pkg);
        return index >= 0 && "alipay".equals(BuildConfig.PAYMENT_FAMILY[index]);
    }
    private PaymentApplications() { }
}
