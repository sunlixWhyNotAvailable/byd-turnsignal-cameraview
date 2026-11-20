package com.byd.extend;

import android.content.SharedPreferences;

/** Slots use Extend's original rear/left/right/front numbering. */
public final class CameraChannelBindings {
    static final String KEY = "device_exterior_channel_order";
    public static final CameraChannelBindings DEFAULT = new CameraChannelBindings("1234");
    private final String order;

    private CameraChannelBindings(String order) { this.order = order; }

    static CameraChannelBindings decode(String value) {
        if (value == null || value.length() != 4) return DEFAULT;
        for (char index = '1'; index <= '4'; index++)
            if (value.indexOf(index) < 0) return DEFAULT;
        return new CameraChannelBindings(value);
    }

    public static CameraChannelBindings load(SharedPreferences prefs) {
        return decode(prefs.getString(KEY, null));
    }

    public int physical(int slot) {
        return slot >= 1 && slot <= 4 ? order.charAt(slot - 1) - '0' : slot;
    }

    public int direction(int index) {
        return index >= 1 && index <= 4 ? order.indexOf('0' + index) + 1 : index;
    }

    int packedCell(int direction) {
        // OEM packed quadrants follow front, rear, left, right in the negotiated layout.
        return physical(MotionDirectionIcon.sourceIndexFor(direction)) % 4;
    }

    void writePackedTransform(int direction, float[] matrix) {
        int cell = packedCell(direction);
        java.util.Arrays.fill(matrix, 0f);
        matrix[0] = matrix[5] = .5f;
        matrix[10] = matrix[15] = 1f;
        matrix[12] = (cell % 2) * .5f;
        matrix[13] = cell < 2 ? .5f : 0f;
    }

    CameraChannelBindings assign(int slot, int index) {
        if (slot < 1 || slot > 4 || index < 1 || index > 4)
            throw new IllegalArgumentException("Camera slot and index must be 1..4");
        int other = direction(index);
        if (other == slot) return this;
        char[] next = order.toCharArray();
        next[other - 1] = next[slot - 1];
        next[slot - 1] = (char) ('0' + index);
        return new CameraChannelBindings(new String(next));
    }

    static void assign(SharedPreferences prefs, int slot, int index) {
        prefs.edit().putString(KEY, load(prefs).assign(slot, index).order).apply();
    }

    @Override public String toString() { return order; }
    @Override public boolean equals(Object other) {
        return other instanceof CameraChannelBindings && order.equals(other.toString());
    }
    @Override public int hashCode() { return order.hashCode(); }
}
