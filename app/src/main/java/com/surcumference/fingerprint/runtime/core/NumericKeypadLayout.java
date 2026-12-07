package com.surcumference.fingerprint.runtime.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class NumericKeypadLayout {
    private NumericKeypadLayout() { }

    public static Map<Character, PaymentSnapshot.Key> map(List<PaymentSnapshot.Key> keys, PaymentSnapshot.Key keyboard,
                                                          PaymentSnapshot.Key delete) {
        int digitCount = 10;
        if (keys.size() != digitCount + (delete == null ? 0 : 1)) return null;
        List<PaymentSnapshot.Key> ordered = new ArrayList<>(keys);
        Collections.sort(ordered, (first, second) -> Double.compare(centerY(first), centerY(second)));
        double[] columns = new double[3];
        double spacing = 0;
        int previousBottom = keyboard.top;
        for (int row = 0, start = 0; row < 4; row++, start += 3) {
            boolean bottom = row == 3;
            List<PaymentSnapshot.Key> line = ordered.subList(start, bottom ? ordered.size() : start + 3);
            Collections.sort(line, (first, second) -> Double.compare(centerX(first), centerX(second)));
            double rowCenter = centerY(line.get(0));
            int rowBottom = 0, right = keyboard.left;
            for (int i = 0; i < line.size(); i++) {
                PaymentSnapshot.Key key = line.get(i);
                int column = bottom ? i + 1 : i;
                if (key.left < right || key.top < previousBottom || key.right > keyboard.right
                        || key.bottom > keyboard.bottom || (key == delete) != (bottom && column == 2)
                        || Math.abs(centerY(key) - rowCenter) > (key.bottom - key.top) / 4.0) return null;
                right = key.right;
                rowBottom = Math.max(rowBottom, key.bottom);
                if (row == 0) columns[column] = centerX(key);
                else if (Math.abs(centerX(key) - columns[column]) > spacing / 4.0) return null;
            }
            if (row == 0) {
                spacing = columns[1] - columns[0];
                if (spacing <= 0 || Math.abs(columns[2] - columns[1] - spacing) > spacing / 4.0) return null;
            }
            previousBottom = rowBottom;
        }
        Map<Character, PaymentSnapshot.Key> digits = new HashMap<>();
        for (int i = 0; i < digitCount; i++)
            digits.put(i == 9 ? '0' : (char) ('1' + i), ordered.get(i));
        return digits;
    }

    private static double centerX(PaymentSnapshot.Key key) { return (key.left + key.right) / 2.0; }
    private static double centerY(PaymentSnapshot.Key key) { return (key.top + key.bottom) / 2.0; }
}
