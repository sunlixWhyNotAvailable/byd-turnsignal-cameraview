package com.byd.extend;

/** The last source that existed before opening the ordinary-camera gate. Zero means none. */
final class CameraWakeBoundary {
    private int beforePowerOn = -1;
    private long lastScreen = -1;
    private boolean interactive;

    synchronized void power(boolean wasAllowed, boolean allowed, int previousEpoch) {
        if (!allowed) beforePowerOn = -1;
        else if (!wasAllowed) beforePowerOn = previousEpoch;
    }

    synchronized int screen(long generation, boolean on, int epochAtEvent) {
        if (generation < 0 || generation < lastScreen) return -1;
        if (interactive && !on) beforePowerOn = -1;
        interactive = on;
        if (generation == lastScreen) return -1;
        lastScreen = generation;
        if (!on) return -1;
        int snapshot = beforePowerOn;
        beforePowerOn = -1;
        return snapshot >= 0 ? snapshot : epochAtEvent;
    }

    static boolean matches(int expectedEpoch, int currentEpoch, boolean attached,
                           int expectedRequest, int currentRequest) {
        return attached && expectedEpoch > 0 && expectedEpoch == currentEpoch
                && expectedRequest > 0 && expectedRequest == currentRequest;
    }
}
