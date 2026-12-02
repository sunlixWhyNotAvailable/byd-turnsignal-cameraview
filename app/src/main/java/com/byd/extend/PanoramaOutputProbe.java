package com.byd.extend;

import android.os.Handler;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;

/** Reads the dimensions supplied with one native preview frame per requested OEM index. */
final class PanoramaOutputProbe {
    interface Listener {
        void measured(int index, int width, int height);
        void failed(int index, String operation, Throwable failure);
    }

    private final Object camera;
    private final Handler handler;
    private final Listener listener;
    private final int[] surfaces = new int[5];
    private final boolean[] attempted = new boolean[5];
    private final boolean[] measured = new boolean[5];
    private final Runnable next = this::advance;
    private Runnable timeout;
    private Method register;
    private boolean started, closed, disableRequired;
    private int active = -1;

    PanoramaOutputProbe(Object camera, Handler handler, Listener listener) {
        this.camera = camera;
        this.handler = handler;
        this.listener = listener;
    }

    synchronized void started() {
        started = true;
        handler.post(next);
    }

    synchronized void attached(int index) {
        if (!closed && index >= 0 && index < surfaces.length && ++surfaces[index] == 1) {
            if (!measured[index] && active != index) attempted[index] = false;
            if (started) handler.post(next);
        }
    }

    synchronized void detached(int index) {
        if (!closed && index >= 0 && index < surfaces.length && surfaces[index] > 0
                && --surfaces[index] == 0 && index == active) handler.post(next);
    }

    private synchronized void advance() {
        if (closed || !started) return;
        if (active >= 0) {
            if (surfaces[active] > 0) return;
            if (!disarm()) return;
        }
        for (int i = 0; i < surfaces.length; i++) {
            if (surfaces[i] == 0 || attempted[i]) continue;
            final int index = i;
            active = index;
            attempted[index] = true;
            try {
                Class<?> type = camera.getClass();
                Class<?> callback = Class.forName("android.hardware.AVMCamera$IPreviewCallback");
                register = type.getMethod("setPreviewCallback", callback);
                AtomicBoolean received = new AtomicBoolean();
                Object proxy = Proxy.newProxyInstance(callback.getClassLoader(), new Class<?>[]{callback},
                        (self, method, args) -> {
                            if ("hashCode".equals(method.getName())) return System.identityHashCode(self);
                            if ("equals".equals(method.getName())) return self == args[0];
                            if ("toString".equals(method.getName())) return "PanoramaOutputProbe/" + index;
                            if ("onPreview".equals(method.getName()) && (int) args[6] == index
                                    && received.compareAndSet(false, true)) {
                                int width = (int) args[2], height = (int) args[3];
                                handler.post(() -> finish(index, width, height, false));
                            }
                            return null;
                        });
                register.invoke(camera, proxy);
                Method enable = type.getMethod("enablePreviewCallback", int.class);
                disableRequired = true;
                if (!Boolean.TRUE.equals(enable.invoke(camera, index))) {
                    disableRequired = false;
                    throw new IllegalStateException("enablePreviewCallback returned false");
                }
                timeout = () -> finish(index, 0, 0, true);
                handler.postDelayed(timeout, 3000L);
            } catch (Exception failure) {
                listener.failed(index, "enablePreviewCallback", failure);
                if (disarm()) handler.post(next);
            }
            return;
        }
    }

    private synchronized void finish(int index, int width, int height, boolean timedOut) {
        if (closed || active != index) return;
        try {
            if (width >= 2 && height >= 2) {
                listener.measured(index, width, height);
                measured[index] = true;
            }
            else listener.failed(index, "onPreview", new IllegalStateException(
                    timedOut ? "no indexed dimensions within 3000 ms" :
                            "invalid indexed dimensions " + width + "x" + height));
        } finally {
            if (disarm()) handler.post(next);
        }
    }

    private boolean disarm() {
        if (timeout != null) handler.removeCallbacks(timeout);
        timeout = null;
        int index = active;
        active = -1;
        boolean ok = true;
        if (register != null) {
            try {
                if (disableRequired && !Boolean.TRUE.equals(camera.getClass().getMethod("disablePreviewCallback", int.class)
                        .invoke(camera, index))) throw new IllegalStateException("disablePreviewCallback returned false");
            } catch (Exception failure) {
                listener.failed(index, "disablePreviewCallback", failure);
                ok = false;
            }
            try {
                register.invoke(camera, (Object) null);
            } catch (Exception failure) {
                listener.failed(index, "setPreviewCallback(null)", failure);
                ok = false;
            }
            register = null;
            disableRequired = false;
        }
        if (!ok) closed = true;
        return ok;
    }

    synchronized void close() {
        closed = true;
        handler.removeCallbacks(next);
        if (active >= 0) disarm();
    }
}
