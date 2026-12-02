package com.byd.extend;

import java.util.WeakHashMap;

/** Indexed frame geometry shared by the views in one process. Zero means no measured frame yet. */
public final class PanoramaViewSizes {
    private static final long[] sizes = new long[5];
    // Geometry may remain useful for a live output after its measurement epoch expires.
    private static final long[] lastSizes = new long[5];
    private static final WeakHashMap<Runnable, Boolean> listeners = new WeakHashMap<>();

    static synchronized long[] snapshot() { return sizes.clone(); }

    public static synchronized long measured(int index) {
        return index >= 0 && index < sizes.length ? sizes[index] : 0;
    }

    private static synchronized long effective(int index) {
        return index >= 0 && index < sizes.length ? lastSizes[index] : 0;
    }

    public static int width(int index) {
        long size = effective(index);
        return size == 0 ? 1920 : (int) (size >>> 32);
    }

    public static int height(int index) {
        long size = effective(index);
        return size == 0 ? (index == 0 ? 990 : 1300) : (int) size;
    }

    public static synchronized void listen(Runnable listener) { listeners.put(listener, true); }

    public static synchronized void unlisten(Runnable listener) { listeners.remove(listener); }

    static synchronized boolean clear() {
        boolean changed = false;
        for (long value : sizes) changed |= value != 0;
        if (changed) {
            java.util.Arrays.fill(sizes, 0L);
            notifyViews();
        }
        return changed;
    }

    static synchronized void update(int index, int width, int height) {
        if (index < 0 || index >= sizes.length || width < 2 || height < 2)
            throw new IllegalArgumentException("invalid panorama geometry " + index + "/" + width + "x" + height);
        long size = ((long) width << 32) | (height & 0xffffffffL);
        if (sizes[index] == size) return;
        sizes[index] = size;
        lastSizes[index] = size;
        notifyViews();
    }

    static synchronized void replace(long[] incoming) {
        if (incoming == null || incoming.length != sizes.length)
            throw new IllegalArgumentException("expected five indexed panorama sizes");
        for (long value : incoming) {
            if (value != 0 && ((int) (value >>> 32) < 2 || (int) value < 2))
                throw new IllegalArgumentException("invalid indexed panorama dimensions");
        }
        if (!java.util.Arrays.equals(sizes, incoming)) {
            System.arraycopy(incoming, 0, sizes, 0, sizes.length);
            for (int i = 0; i < incoming.length; i++)
                if (incoming[i] != 0) lastSizes[i] = incoming[i];
            notifyViews();
        }
    }

    private static void notifyViews() {
        for (Runnable listener : listeners.keySet()) if (listener != null) listener.run();
    }

    private PanoramaViewSizes() {}
}
