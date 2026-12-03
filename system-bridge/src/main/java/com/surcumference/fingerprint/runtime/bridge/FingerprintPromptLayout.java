package com.surcumference.fingerprint.runtime.bridge;

import android.content.Context;
import android.graphics.Point;
import android.graphics.Rect;
import android.view.Display;
import android.view.Surface;
import android.view.WindowInsets;
import android.view.WindowManager;
import java.util.List;

@android.annotation.TargetApi(30)
final class FingerprintPromptLayout {
    final int width, bottom, maximumHeight, screenWidth, screenHeight, bottomInset, gap, clearance;
    final boolean underDisplay, centered;
    final Rect sensor, reserved, column;

    private FingerprintPromptLayout(int width, int bottom, int maximumHeight, int screenWidth, int screenHeight,
                                    int bottomInset, int gap, boolean underDisplay, Rect sensor, Rect reserved) {
        this.width = width; this.bottom = bottom; this.maximumHeight = maximumHeight;
        this.screenWidth = screenWidth; this.screenHeight = screenHeight; this.bottomInset = bottomInset;
        this.gap = gap; this.underDisplay = underDisplay; this.sensor = sensor; this.reserved = reserved;
        centered = !underDisplay || screenWidth >= screenHeight;
        clearance = Math.round(gap * .6f);
        column = new Rect(0, 0, width, maximumHeight);
    }

    static FingerprintPromptLayout read(Context context, Display display, int sensorId, boolean underDisplay) {
        float density = context.getResources().getDisplayMetrics().density;
        int gap = Math.round(20 * density);
        Point size = new Point(); display.getRealSize(size);
        Rect safe = new Rect();
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            android.graphics.Insets insets = ((WindowManager) context.getSystemService(Context.WINDOW_SERVICE))
                    .getMaximumWindowMetrics().getWindowInsets().getInsetsIgnoringVisibility(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            safe.set(insets.left, insets.top, insets.right, insets.bottom);
        }
        Rect sensor = sensor(context, display, sensorId, size);
        underDisplay = underDisplay && android.os.Build.VERSION.SDK_INT >= 30 && sensor != null && size.x < size.y
                && context.getResources().getConfiguration().fontScale <= 1.5f;
        int width = underDisplay ? size.x - safe.left - safe.right
                : Math.min(Math.round(380 * density), size.x - safe.left - safe.right - gap * 2);
        return place(size.x, size.y, width, safe.top, safe.bottom, sensor, underDisplay, gap, display.getRotation());
    }

    static FingerprintPromptLayout place(int screenWidth, int screenHeight, int width, int topInset,
                                         int bottomInset, Rect sensor, boolean underDisplay, int gap) {
        return place(screenWidth, screenHeight, width, topInset, bottomInset, sensor, underDisplay, gap,
                screenWidth > screenHeight ? Surface.ROTATION_90 : Surface.ROTATION_0);
    }

    static FingerprintPromptLayout place(int screenWidth, int screenHeight, int width, int topInset,
                                         int bottomInset, Rect sensor, boolean underDisplay, int gap, int rotation) {
        underDisplay = underDisplay && sensor != null && sensor.left >= 0 && sensor.top >= topInset
                && sensor.right <= screenWidth && sensor.bottom <= screenHeight - bottomInset;
        if (underDisplay && screenWidth < screenHeight
                && screenHeight - sensor.top + Math.round(gap * 9.75f) > screenHeight * .58f)
            underDisplay = false;
        boolean centered = !underDisplay || screenWidth >= screenHeight;
        if (centered) { underDisplay = false; width = Math.min(width, gap * 15); }
        return new FingerprintPromptLayout(width, underDisplay || centered ? 0 : gap,
                Math.max(1, screenHeight - topInset - gap - (underDisplay ? 0 : bottomInset + gap)),
                screenWidth, screenHeight, bottomInset, gap, underDisplay, sensor,
                underDisplay ? new Rect(sensor) : null);
    }

    int headerWidth() { return column.width(); }

    private boolean crossesColumn() {
        int offset = (screenWidth - width) / 2;
        return reserved != null && reserved.left < offset + column.right && reserved.right > offset + column.left;
    }

    private boolean crossesPanel(int height) {
        return crossesColumn() && reserved.bottom + clearance > screenHeight - height;
    }

    private int textSpace() { return gap * 2 + clearance * 2; }

    int panelHeight(int header, int footer) {
        int height = header + footer;
        if (underDisplay) {
            height = Math.max(height + gap * 5, Math.round(screenHeight * .40f));
            height = Math.max(height, screenHeight - reserved.top + gap);
            if (crossesColumn()) height = Math.max(height, screenHeight - reserved.top + header + textSpace());
            height = Math.min(height, Math.round(screenHeight * .58f));
            if (sensor != null) height = Math.max(height, screenHeight - sensor.top + gap);
        }
        return Math.min(maximumHeight, height);
    }

    Rect content(int header, int height) {
        int top = 0, room = height - bottomInset - textSpace();
        if (crossesPanel(height)) {
            int above = reserved.top - (screenHeight - height) - textSpace();
            int below = screenHeight - bottomInset - clearance - reserved.bottom - textSpace();
            boolean lower = above < header && below > above;
            top = lower ? reserved.bottom + textSpace() - (screenHeight - height) : 0;
            room = lower ? below : above;
        }
        return new Rect(column.left, top, column.right, top + Math.max(0, Math.min(header, room)));
    }

    int hintTop(Rect content, int height) {
        if (!crossesPanel(height)) return Math.min(content.bottom + clearance, height - bottomInset - gap * 2 - clearance);
        return (content.top > 0 ? reserved.bottom + clearance : reserved.top - gap * 2 - clearance) - (screenHeight - height);
    }

    static Rect rotateSensor(int x, int y, int radius, int naturalWidth, int naturalHeight,
                             int physicalWidth, int rotation) {
        if (radius <= 0 || physicalWidth <= 0 || naturalWidth <= 0 || naturalHeight <= 0) return null;
        float scale = naturalWidth / (float) physicalWidth;
        x = Math.round(x * scale); y = Math.round(y * scale); radius = Math.max(1, Math.round(radius * scale));
        if (x < radius || x + radius > naturalWidth || y < radius || y + radius > naturalHeight) return null;
        int centerX = x, centerY = y;
        if (rotation == Surface.ROTATION_90) { centerX = y; centerY = naturalWidth - x; }
        else if (rotation == Surface.ROTATION_180) { centerX = naturalWidth - x; centerY = naturalHeight - y; }
        else if (rotation == Surface.ROTATION_270) { centerX = naturalHeight - y; centerY = x; }
        return new Rect(centerX - radius, centerY - radius, centerX + radius, centerY + radius);
    }

    static Rect sensor(Context context, Display display, int sensorId, Point size) {
        return com.surcumference.fingerprint.sensor.SensorLocation.bounds(
                com.surcumference.fingerprint.sensor.SensorLocation.cached(context, display, sensorId, null));
    }
}
