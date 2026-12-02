package com.surcumference.fingerprint.runtime.worker;

import android.app.UiAutomation;
import android.content.Context;
import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;
import com.surcumference.fingerprint.runtime.core.UnionPayKeyLabels;
import com.surcumference.fingerprint.runtime.core.ViewTree;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class UnionPayAccessibility {
    private UnionPayAccessibility() { }

    static Map<String, Character> labels(Context context, ViewTree tree) throws IOException {
        UiAutomation automation = null;
        boolean connected = false;
        try {
            Class<?> interfaceType = Class.forName("android.app.IUiAutomationConnection");
            Object connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance();
            Constructor<UiAutomation> constructor = UiAutomation.class.getConstructor(Context.class, interfaceType);
            automation = constructor.newInstance(context, connection);
            Method connect = UiAutomation.class.getMethod("connect", int.class);
            connect.invoke(automation, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
            connected = true;
            AccessibilityNodeInfo root = automation.getRootInActiveWindow();
            if (root == null || root.getPackageName() == null || !"com.unionpay".contentEquals(root.getPackageName()))
                throw new IOException("UnionPay accessibility window unavailable");
            List<UnionPayKeyLabels.Label> keys = new ArrayList<>();
            collect(root, keys, new int[]{0}, 0);
            return UnionPayKeyLabels.match(tree, keys);
        } catch (IOException failure) { throw failure; }
        catch (Exception failure) {
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            throw new IOException("UnionPay accessibility unavailable: " + cause.getClass().getSimpleName(), cause);
        } finally {
            if (connected) try { UiAutomation.class.getMethod("disconnect").invoke(automation); }
            catch (Exception ignored) { }
        }
    }

    private static void collect(AccessibilityNodeInfo node, List<UnionPayKeyLabels.Label> keys, int[] visited, int depth) throws IOException {
        if (++visited[0] > 512 || depth > 32) throw new IOException("UnionPay accessibility tree exceeds limit");
        if ("com.unionpay:id/digital_item".equals(node.getViewIdResourceName())) {
            CharSequence text = node.getText();
            if (!node.isVisibleToUser() || !node.isClickable() || !node.isEnabled()
                    || node.getClassName() == null
                    || !"androidx.appcompat.widget.AppCompatTextView".contentEquals(node.getClassName())
                    || text == null || text.length() != 1)
                throw new IOException("UnionPay accessibility key unavailable");
            Rect bounds = new Rect(); node.getBoundsInScreen(bounds);
            keys.add(new UnionPayKeyLabels.Label(text.charAt(0), bounds.left, bounds.top, bounds.right, bounds.bottom));
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) collect(child, keys, visited, depth + 1);
        }
    }
}
