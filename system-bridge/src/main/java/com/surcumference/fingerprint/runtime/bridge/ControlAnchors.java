package com.surcumference.fingerprint.runtime.bridge;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

public final class ControlAnchors {
    public static final int MAX_ANCHORS = 16;
    private static final Pattern ENTRY = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,79}");
    private static final Pattern NAMESPACE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*");
    private static final Pattern ANTUI_DIGIT = Pattern.compile("au_num_[0-9]");

    private ControlAnchors() { }

    public static boolean unionPayCashier(String pkg, String activity) {
        String cashier = "com.unionpay.mobile.pay.activity.PayWalletActivity";
        return "com.unionpay".equals(pkg) && (cashier.equals(activity) || ("com.unionpay/" + cashier).equals(activity));
    }

    public static boolean isSelector(String title) {
        return "选择付款方式".equals(title) || "選擇付款方式".equals(title) || "Select payment method".equals(title)
                || "请选择优惠".equals(title) || "請選擇優惠".equals(title) || "Select discount".equals(title);
    }

    public static boolean unionPaySelector(String title) {
        return isSelector(title) || "优惠信息".equals(title) || "優惠資訊".equals(title);
    }

    public static boolean backspace(String id) {
        return "tenpay_keyboard_d".equals(id) || "au_key_delete".equals(id) || "key_del".equals(id)
                || "delete_item".equals(id) || "delete_key".equals(id);
    }

    public static String qualified(String resource, String pkg) {
        if (resource == null) return null;
        int namespaceEnd = resource.indexOf(":id/");
        String namespace;
        if (namespaceEnd >= 0) {
            namespace = resource.substring(0, namespaceEnd);
            resource = resource.substring(namespaceEnd + 4);
        } else {
            if (resource.startsWith("id/")) resource = resource.substring(3);
            namespace = "com.eg.android.AlipayGphone".equals(pkg) && ANTUI_DIGIT.matcher(resource).matches()
                    ? "com.alipay.mobile.antui" : pkg;
        }
        if ("NO_ID".equals(resource) || "null".equals(resource)) return null;
        if (namespace == null || namespace.length() > 120 || !NAMESPACE.matcher(namespace).matches()
                || !ENTRY.matcher(resource).matches()) return null;
        return namespace + ":id/" + resource;
    }

    public static String[] normalize(String[] resources, String pkg) {
        if (resources == null || resources.length > MAX_ANCHORS) return new String[0];
        Set<String> entries = new LinkedHashSet<>();
        for (String resource : resources) {
            String name = qualified(resource, pkg);
            if (name != null) entries.add(name);
        }
        return entries.toArray(new String[0]);
    }

}
