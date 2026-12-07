package com.surcumference.fingerprint.runtime.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class JdPaymentAdapter implements PaymentAdapter {
    private static final String COUNTER = "com.wangyin.payment.jdpaysdk.counter.ui.pay.CounterActivity";
    public static final String VERIFICATION = "com.jdpay.verification.ContainerActivity";
    public static boolean password(String type) {
        return type.equals("com.jdpay.widget.password.NormalShortPasswordView")
                || type.equals("com.jdpay.widget.password.SecureShortPasswordView");
    }

    public static boolean textSnapshot(String pkg, String activity) {
        return "com.jingdong.app.mall".equals(pkg)
                && (VERIFICATION.equals(activity) || (pkg + "/" + VERIFICATION).equals(activity));
    }

    public static boolean accepts(String pkg, String activity) {
        if (!"com.jingdong.app.mall".equals(pkg) || activity == null) return false;
        if (activity.startsWith(pkg + "/")) activity = activity.substring(pkg.length() + 1);
        return activity.equals(VERIFICATION)
                || activity.equals(COUNTER)
                || activity.equals("com.jdpaysdk.payment.generalflow.counter.ui.pay.GeneralFlowActivity")
                || activity.equals("com.jd.cashier.app.cashier.tn.view.CashierTnPayActivity")
                || activity.equals("com.jd.cashier.app.cashier.tn.view.CashierTnPayPopActivity")
                || activity.equals("com.jd.lib.cashier.sdk.pay.view.CashierPayActivity")
                || activity.equals("com.jd.lib.cashier.sdk.pay.view.CashierPayPopActivity")
                || activity.equals("com.jd.lib.cashier.pay.view.CashierPayActivity")
                || activity.equals("com.jd.lib.cashier.sdk.quickpay.view.CashierQuickPayActivity")
                || activity.equals("com.jd.lib.cashier.quickpay.view.CashierQuickPayActivity");
    }

    public static boolean embeddedCashier(String pkg, String activity) {
        return "com.jingdong.app.mall".equals(pkg)
                && (COUNTER.equals(activity) || (pkg + "/" + COUNTER).equals(activity));
    }

    public static boolean prefersTextSnapshot(String pkg, String activity) {
        return textSnapshot(pkg, activity) || embeddedCashier(pkg, activity);
    }

    private static String id(ViewTree.Node node) {
        return node.resource.substring(node.resource.lastIndexOf('/') + 1);
    }

    private static int uniqueVisible(ViewTree tree, String resource, int root) {
        int result = -1;
        for (int i = 0; i < tree.nodes.size(); i++) {
            if (i == root || !id(tree.nodes.get(i)).equals(resource)
                    || root >= 0 && !tree.descendant(i, root) || tree.bounds(i) == null) continue;
            if (result >= 0) return -1;
            result = i;
        }
        return result;
    }

    private static Candidate embeddedCandidate(ViewTree tree, Map<String, Character> labels) {
        int keyboard = uniqueVisible(tree, "ll_basic_keyboard", -1);
        if (keyboard < 0) return null;
        int buttons = uniqueVisible(tree, "keyboard_buttons", keyboard);
        if (buttons < 0) return null;

        PaymentSnapshot.Key keyboardBounds = tree.bounds(keyboard);
        ViewTree.Node input = null;
        List<PaymentSnapshot.Key> keys = new ArrayList<>(11);
        PaymentSnapshot.Key delete = null;
        for (int i = 0; i < tree.nodes.size(); i++) {
            ViewTree.Node node = tree.nodes.get(i);
            if (!tree.descendant(i, keyboard) && node.flag("focus:isFocused")
                    && node.type.endsWith("EditText")) {
                PaymentSnapshot.Key bounds = tree.bounds(i);
                if (bounds != null && bounds.bottom <= keyboardBounds.top) {
                    if (input != null) return null;
                    input = node;
                }
            }
            if (i == buttons || !tree.descendant(i, buttons) || !tree.visible(i)
                    || !node.flag("misc:clickable")) continue;
            PaymentSnapshot.Key key = tree.key(i);
            if (key == null) return null;
            if ("delete_key".equals(id(node))) {
                if (delete != null) return null;
                delete = key;
            }
            keys.add(key);
        }
        if (input == null) return null;
        Map<Character, PaymentSnapshot.Key> digits = NumericKeypadLayout.map(keys, keyboardBounds, delete);
        if (digits == null) return null;
        for (Map.Entry<Character, PaymentSnapshot.Key> digit : digits.entrySet()) {
            Character label = labels.get(digit.getValue().view);
            if (label != null && !label.equals(digit.getKey())) return null;
        }
        return new Candidate(input.address, tree.nodes.get(keyboard).address,
                digits, Collections.emptySet(), false, null, keyboardBounds);
    }

    @Override public Candidate recognize(String pkg, long version, String activity, ViewTree tree,
                                         Map<String, Character> labels) {
        if (!accepts(pkg, activity) || tree == null || labels == null) return null;
        if (embeddedCashier(pkg, activity)) {
            Candidate embedded = embeddedCandidate(tree, labels);
            if (embedded != null) return embedded;
        }
        int keyboard = -1, password = -1, title = -1;
        boolean verification = textSnapshot(pkg, activity), secure = false;
        for (int i = 0; i < tree.nodes.size(); i++) {
            ViewTree.Node node = tree.nodes.get(i);
            String type = node.type, id = node.resource.substring(node.resource.lastIndexOf('/') + 1);
            boolean keyboardNode = type.equals("com.jdpay.keyboard.KeyboardView")
                    || verification && type.equals("android.widget.LinearLayout") && id.equals("ll_basic_keyboard");
            boolean passwordNode = password(type);
            boolean titleNode = verification && id.equals("jp_verifier_password_title") && node.flag("jd:paymentPrompt");
            if ((!keyboardNode && !passwordNode && !titleNode) || tree.bounds(i) == null) continue;
            if (titleNode) { if (title >= 0) return null; title = i; }
            if (keyboardNode) {
                if (keyboard >= 0) return null;
                keyboard = i;
                secure = id.equals("ll_basic_keyboard");
            }
            if (passwordNode) {
                if (password >= 0) return null;
                password = i;
            }
        }
        if (keyboard < 0 || password < 0) return null;
        if (verification && (title < 0 || tree.nodes.get(password).parent < 0
                || tree.nodes.get(title).parent != tree.nodes.get(tree.nodes.get(password).parent).parent)) return null;
        Map<Character, PaymentSnapshot.Key> keys = new HashMap<>();
        Set<String> missing = new HashSet<>(), ids = new HashSet<>(), views = new HashSet<>();
        String prefix = "jdpay_keyboard_digital_pwd_";
        for (int i = 0; i < tree.nodes.size(); i++) {
            ViewTree.Node node = tree.nodes.get(i);
            if (!(secure ? node.type.equals("com.jdjr.generalKeyboard.views.NumberKeyView")
                    : node.type.equals("com.jdpay.keyboard.core.KeyTextView")) || !tree.descendant(i, keyboard)) continue;
            String id = node.resource.substring(node.resource.lastIndexOf('/') + 1);
            if (!secure && (!id.startsWith(prefix) || id.length() != prefix.length() + 1
                    || id.charAt(prefix.length()) < '0' || id.charAt(prefix.length()) > '9')) continue;
            PaymentSnapshot.Key key = tree.key(i);
            if (key == null) continue;
            if ((!secure && !ids.add(id)) || !views.add(key.view)) return null;
            if (!labels.containsKey(key.view)) { missing.add(key.view); continue; }
            Character digit = labels.get(key.view);
            if (digit == null || digit < '0' || digit > '9' || keys.put(digit, key) != null) return null;
        }
        if (views.size() != 10) return null;
        return new Candidate(tree.nodes.get(password).address, tree.nodes.get(keyboard).address,
                keys, missing, false, null, tree.bounds(keyboard));
    }
}
