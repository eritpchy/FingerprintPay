package com.surcumference.fingerprint.runtime.core;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public final class NativePaymentAdapter implements PaymentAdapter {
    private final AlipayPaymentAdapter alipay = new AlipayPaymentAdapter();
    private final JdPaymentAdapter jd = new JdPaymentAdapter();
    public static boolean acceptsWindow(String pkg, String activity) {
        if (pkg == null || activity == null) return false;
        if (JdPaymentAdapter.accepts(pkg, activity)) return true;
        if (com.surcumference.fingerprint.runtime.bridge.AlipayWindow.matches(pkg, activity)) return true;
        switch (pkg) {
            case "com.tencent.mm": return activity.contains(".wallet.") || activity.contains(".wallet_core.")
                    || activity.endsWith(".framework.app.UIPageFragmentActivity")
                    || activity.endsWith(".WxaLiteAppLiteUI") || activity.endsWith(".WxaLiteAppTransparentLiteUI")
                    || activity.endsWith(".WxaLiteAppPayTransparentLiteUI");
            case "com.tencent.mobileqq": return activity.contains(".qwallet.")
                    || activity.endsWith(".QWalletToolFragmentActivity") || activity.endsWith(".QWalletPluginProxyActivity");
            case "com.unionpay": return activity.endsWith(".PayWalletActivity");
            default: return false;
        }
    }

    public static boolean selectingPaymentMethod(String pkg, long version, String activity, ViewTree tree) {
        if (com.surcumference.fingerprint.runtime.bridge.AlipayWindow.matches(pkg, activity))
            return AlipayPaymentAdapter.longPasswordStageHidden(tree);
        return "com.unionpay".equals(pkg) && UnionPayKeyboard.supports(version, activity)
                && UnionPayKeyboard.selectingPaymentMethod(tree);
    }

    @Override public Candidate recognize(String pkg, long version, String activity, ViewTree tree,
                                         Map<String, Character> labels) {
        if (!acceptsWindow(pkg, activity) || tree == null || labels == null) return null;
        if (JdPaymentAdapter.accepts(pkg, activity)) return jd.recognize(pkg, version, activity, tree, labels);
        if (com.surcumference.fingerprint.runtime.bridge.PaymentApplications.alipay(pkg))
            return alipay.recognize(pkg, version, activity, tree, labels);
        if ("com.unionpay".equals(pkg)) return UnionPayKeyboard.recognize(version, activity, tree);
        boolean wechatForm = "com.tencent.mm".equals(pkg) && activity.endsWith(".framework.app.UIPageFragmentActivity");
        if (wechatForm && !hasWeChatPasswordForm(tree)) return null;
        String prefix = null, keyboard = null, password = null;
        boolean numeric = true;
        switch (pkg) {
            case "com.tencent.mm":
                prefix = "tenpay_keyboard_"; break;
            case "com.tencent.mobileqq":
                keyboard = "MyKeyboardWindow"; password = "PasswordEditText"; break;
            default: return null;
        }
        int root = -1;
        boolean hasPassword = password == null;
        for (int i = 0; i < tree.nodes.size(); i++) {
            ViewTree.Node node = tree.nodes.get(i);
            if (!tree.visible(i)) continue;
            if (password != null && node.type.endsWith("." + password)) hasPassword = true;
            if (keyboard != null && node.type.endsWith("." + keyboard)) {
                if (root >= 0) return null;
                root = i;
            }
        }
        Map<Character, PaymentSnapshot.Key> keys = new HashMap<>();
        Set<String> missing = new HashSet<>();
        if (prefix != null) {
            for (int i = 0; i < tree.nodes.size(); i++) {
                ViewTree.Node node = tree.nodes.get(i);
                String id = node.resource.substring(node.resource.lastIndexOf('/') + 1);
                if (!id.startsWith(prefix) || id.length() != prefix.length() + 1) continue;
                char c = id.charAt(prefix.length());
                if (c < '0' || c > '9') continue;
                PaymentSnapshot.Key key = tree.key(i);
                if (key == null) continue;
                if (keys.put(c, key) != null) return null;
                if (root < 0) root = tree.nodes.get(i).parent;
            }
            if (keys.size() == 10) {
                int sdk = "com.tencent.mm".equals(pkg) && version == 3200 ? nativeWeChatKeyboard(tree, keys) : -1;
                if (sdk >= 0) {
                    for (Map.Entry<Character, PaymentSnapshot.Key> key : keys.entrySet())
                        if (labels.containsKey(key.getValue().view) && !key.getKey().equals(labels.get(key.getValue().view))) return null;
                    return new Candidate(tree.nodes.get(0).address, tree.nodes.get(sdk).address, keys, missing, true);
                }
                boolean observed = false;
                for (PaymentSnapshot.Key key : keys.values()) observed |= labels.containsKey(key.view);
                boolean verifiedIds = "com.tencent.mm".equals(pkg) && version == 3200 && !wechatForm;
                if (verifiedIds && !observed) return candidate(tree, root, keys, missing);
                Map<Character, PaymentSnapshot.Key> mapped = new HashMap<>();
                for (PaymentSnapshot.Key key : keys.values()) {
                    if (!labels.containsKey(key.view)) { missing.add(key.view); continue; }
                    Character character = labels.get(key.view);
                    if (character == null || character < '0' || character > '9' || mapped.put(character, key) != null)
                        return null;
                }
                return candidate(tree, root, mapped, missing);
            }
            if (!keys.isEmpty() || root < 0) return null;
        }
        if (root < 0 || !hasPassword) return null;
        for (int i = 0; i < tree.nodes.size(); i++) {
            if (!tree.descendant(i, root) || !tree.visible(i)) continue;
            ViewTree.Node label = tree.nodes.get(i);
            if (!(label.type.endsWith("TextView") || label.type.endsWith(".Button"))
                    || label.type.contains("EditText")) continue;
            int target = i;
            while (target != root && !tree.nodes.get(target).flag("misc:clickable")) target = tree.nodes.get(target).parent;
            if (target == root || tree.key(target) == null) continue;
            Character character = labels.get(label.address);
            if (!labels.containsKey(label.address)) {
                missing.add(label.address); continue;
            }
            if (character == null) continue;
            if (numeric && (character < '0' || character > '9')) continue;
            if (keys.put(character, tree.key(target)) != null) return null;
        }
        if (numeric && missing.isEmpty() && keys.size() != 10) return null;
        return candidate(tree, root, keys, missing);
    }

    private static Candidate candidate(ViewTree tree, int root, Map<Character, PaymentSnapshot.Key> keys, Set<String> missing) {
        if (root < 0) return null;
        Set<String> targets = new HashSet<>();
        for (PaymentSnapshot.Key key : keys.values()) if (!targets.add(key.view)) return null;
        return new Candidate(tree.nodes.get(0).address, tree.nodes.get(root).address, keys, missing);
    }

    private static int nativeWeChatKeyboard(ViewTree tree, Map<Character, PaymentSnapshot.Key> keys) {
        Set<String> views = new HashSet<>();
        for (PaymentSnapshot.Key key : keys.values()) views.add(key.view);
        int keyboard = -1, matched = 0;
        for (int i = 0; i < tree.nodes.size(); i++) if (views.contains(tree.nodes.get(i).address)) {
            int parent = tree.nodes.get(i).parent;
            while (parent >= 0 && !"com.tenpay.android.wechat.MyKeyboardWindow".equals(tree.nodes.get(parent).type))
                parent = tree.nodes.get(parent).parent;
            if (parent < 0 || keyboard >= 0 && keyboard != parent) return -1;
            keyboard = parent; matched++;
        }
        return matched == 10 ? keyboard : -1;
    }

    private static boolean hasWeChatPasswordForm(ViewTree tree) {
        int form = -1, inputs = 0;
        for (int i = 0; i < tree.nodes.size(); i++) {
            if (tree.visible(i) && tree.nodes.get(i).type.endsWith(".EditHintPasswdView")) {
                if (form >= 0) return false;
                form = i;
            }
        }
        if (form < 0) return false;
        for (int i = form + 1; i < tree.nodes.size(); i++)
            if (tree.descendant(i, form) && tree.visible(i)
                    && tree.nodes.get(i).type.endsWith(".TenpaySecureEditText")) inputs++;
        return inputs == 1;
    }

}
