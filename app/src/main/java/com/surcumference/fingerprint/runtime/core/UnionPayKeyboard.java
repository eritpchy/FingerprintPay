package com.surcumference.fingerprint.runtime.core;

import com.surcumference.fingerprint.runtime.bridge.ControlAnchors;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

final class UnionPayKeyboard {
    private UnionPayKeyboard() { }

    static boolean supports(long version, String activity) {
        return (version == 3721 || version == 4670) && ControlAnchors.unionPayCashier("com.unionpay", activity);
    }

    static boolean selectingPaymentMethod(ViewTree tree) {
        for (int i = 0; i < tree.nodes.size(); i++) {
            ViewTree.Node node = tree.nodes.get(i);
            if (!"com.unionpay.widget.UPListView".equals(node.type) || !node.resource.endsWith("/lv_card_list")
                    || tree.bounds(i) == null) continue;
            for (int at = node.parent; at >= 0; at = tree.nodes.get(at).parent) {
                ViewTree.Node container = tree.nodes.get(at);
                if ("android.widget.FrameLayout".equals(container.type) && container.resource.endsWith("/fl_half_container"))
                    return true;
            }
        }
        return false;
    }

    static PaymentAdapter.Candidate recognize(long version, String activity, ViewTree tree) {
        if (!supports(version, activity) || selectingPaymentMethod(tree)) return null;
        int keyboard = -1;
        PaymentSnapshot.Key input = null;
        boolean inputAmbiguous = false;
        for (int i = 0; i < tree.nodes.size(); i++) {
            ViewTree.Node node = tree.nodes.get(i);
            if (!tree.visible(i)) continue;
            if ("com.unionpay.widget.UPSecretKeyBoard".equals(node.type) && node.resource.endsWith("/keyBoard_pay_pwd")) {
                if (keyboard >= 0) return null;
                keyboard = i;
            }
            if ("com.unionpay.widget.UPPasswordView".equals(node.type) && node.resource.endsWith("/edit_pay_pwd")) {
                inputAmbiguous |= input != null;
                input = tree.bounds(i);
            }
        }
        if (keyboard < 0) return null;
        PaymentSnapshot.Key bounds = tree.bounds(keyboard);
        if (bounds == null) return null;

        List<PaymentSnapshot.Key> keys = new ArrayList<>();
        PaymentSnapshot.Key delete = null;
        for (int i = keyboard + 1; i < tree.nodes.size(); i++) {
            if (!tree.descendant(i, keyboard) || !tree.visible(i)) continue;
            ViewTree.Node node = tree.nodes.get(i);
            boolean isDelete = node.resource.endsWith("/delete_item");
            if (!(isDelete || node.resource.endsWith("/digital_item"))) continue;
            if (node.number("layout:width", 0) <= 0 || node.number("layout:height", 0) <= 0) continue;
            PaymentSnapshot.Key key = tree.key(i);
            if (key == null) return null;
            if (isDelete) {
                if (delete != null) return null;
                delete = key;
            }
            keys.add(key);
        }
        if (version == 4670 && (delete == null || inputAmbiguous || input == null || input.bottom > bounds.top)) return null;
        Map<Character, PaymentSnapshot.Key> digits = NumericKeypadLayout.map(keys, bounds, delete);
        String container = !inputAmbiguous && input != null && input.bottom <= bounds.top ? input.view : tree.nodes.get(0).address;
        return digits == null ? null : new PaymentAdapter.Candidate(container, bounds.view, digits,
                Collections.emptySet(), true, null, bounds);
    }
}
