package com.surcumference.fingerprint.runtime.worker;

import com.surcumference.fingerprint.runtime.bridge.WeChatParallelCapture;
import com.surcumference.fingerprint.runtime.core.JdPaymentAdapter;

final class PaymentResourceAnchors {
    private static final String[] NONE = {};
    private static final String[] WECHAT = {"tenpay_num_keyboard"};
    private static final String[] WECHAT_LITE = {"tenpay_keyboard_0", "tenpay_keyboard_1", "tenpay_keyboard_2",
            "tenpay_keyboard_3", "tenpay_keyboard_4", "tenpay_keyboard_5", "tenpay_keyboard_6", "tenpay_keyboard_7",
            "tenpay_keyboard_8", "tenpay_keyboard_9", "tenpay_keyboard_d"};
    private static final String[] TAOBAO = {"flybird_main_layout", "au_num_1", "ll_key_area"};
    private static final String ALIPAY_WIDGETS = "com.alipay.mobile.antui:id/";
    private static final String[] ALIPAY = {
            ALIPAY_WIDGETS + "flybird_main_layout", ALIPAY_WIDGETS + "au_num_1", ALIPAY_WIDGETS + "ll_key_area"};
    private static final String[] UNIONPAY = {"edit_pay_pwd", "keyBoard_pay_pwd", "digital_item", "delete_item"};
    private static final String[] JD = {"jp_verifier_secure_pwd_input", "jp_verifier_password_title", "keyboard_buttons"};
    private static final String UNIONPAY_CASHIER = "com.unionpay.mobile.pay.activity.PayWalletActivity";

    private PaymentResourceAnchors() { }

    static boolean preferForTarget(WorkerBridge.Target target) {
        String pkg = target.identity.packageName;
        return "com.tencent.mobileqq".equals(pkg) || unionPay(target)
                || JdPaymentAdapter.textSnapshot(pkg, target.activity);
    }

    static boolean unionPay(WorkerBridge.Target target) {
        String pkg = target.identity.packageName;
        return "com.unionpay".equals(pkg) && (UNIONPAY_CASHIER.equals(target.activity)
                || (pkg + "/" + UNIONPAY_CASHIER).equals(target.activity));
    }

    static boolean weChatLite(WorkerBridge.Target target) {
        return "com.tencent.mm".equals(target.identity.packageName) && WeChatParallelCapture.litePayment(target.activity);
    }

    static String[] forTarget(WorkerBridge.Target target) {
        String pkg = target.identity.packageName;
        switch (pkg) {
            case "com.tencent.mm": return weChatLite(target) ? WECHAT_LITE : WECHAT;
            case "com.taobao.taobao": return TAOBAO;
            case "com.eg.android.AlipayGphone": return ALIPAY;
            case "com.unionpay": return unionPay(target) ? UNIONPAY : NONE;
            case "com.jingdong.app.mall": return JdPaymentAdapter.textSnapshot(pkg, target.activity) ? JD : NONE;
            default: return NONE;
        }
    }
}
