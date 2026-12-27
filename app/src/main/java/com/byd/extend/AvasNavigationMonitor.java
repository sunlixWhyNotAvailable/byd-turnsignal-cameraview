package com.byd.extend;

import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Handler;
import android.os.HandlerThread;

import java.util.List;
import java.util.function.BiConsumer;

/** Foreign navigation can also play on the media stream. */
final class AvasNavigationMonitor implements AutoCloseable {
    private final AudioManager manager;
    private final AvasNavStream nav;
    private final BiConsumer<Boolean, String> changed;
    private final HandlerThread thread = new HandlerThread("avas-navigation-priority");
    private final Handler handler;
    private volatile boolean enabled;
    private volatile boolean closed;
    private AudioManager.AudioPlaybackCallback callback;

    AvasNavigationMonitor(AudioManager manager, AvasNavStream nav, BiConsumer<Boolean, String> changed) {
        this.manager = manager;
        this.nav = nav;
        this.changed = changed;
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    synchronized void configure(boolean enabled) {
        if (closed || this.enabled == enabled) return;
        this.enabled = enabled;
        if (!enabled) {
            unregister();
            changed.accept(false, "disabled");
            return;
        }
        try {
            AudioManager.AudioPlaybackCallback next = new AudioManager.AudioPlaybackCallback() {
                @Override public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
                    synchronized (AvasNavigationMonitor.this) {
                        if (callback == this && !closed) inspect(configs);
                    }
                }
            };
            manager.registerAudioPlaybackCallback(next, handler);
            callback = next;
            // Decide before the first exterior route/focus request.
            inspect(manager.getActivePlaybackConfigurations());
        } catch (Exception failure) {
            changed.accept(true, "observer_unavailable: " + android.util.Log.getStackTraceString(failure));
        }
    }

    void execute(Runnable action) { if (!closed) handler.post(action); }

    private void inspect(List<AudioPlaybackConfiguration> configs) {
        try {
            if (configs == null) throw new IllegalStateException("Playback snapshot unavailable");
            boolean foreign = false;
            for (AudioPlaybackConfiguration config : configs) {
                if (!Boolean.TRUE.equals(config.getClass().getMethod("isActive").invoke(config))) continue;
                AudioAttributes attributes = config.getAudioAttributes();
                if (attributes == null) throw new IllegalStateException("Playback attributes unavailable");
                if (MusicPlaybackSource.isOwned(config)) continue;
                int flags = ((Number) AudioAttributes.class.getMethod("getAllFlags")
                        .invoke(attributes)).intValue();
                int stream = attributes.getVolumeControlStream();
                foreign |= isNavigation(nav, attributes.getUsage(), attributes.getContentType(), flags, stream);
            }
            changed.accept(foreign, foreign ? "foreign_navigation" : "navigation_finished");
        } catch (Exception failure) {
            changed.accept(true, "classification_unavailable: " + android.util.Log.getStackTraceString(failure));
        }
    }

    static boolean isNavigation(AvasNavStream nav, int usage, int content, int flags, int stream) {
        return usage == 12 || content == 6 || (nav.available() && stream == nav.require())
                || (flags & nav.flags) != 0
                || (flags & 0x20800) == 0x20800; // captured effective NAV attributes
    }

    private void unregister() {
        if (callback == null) return;
        try { manager.unregisterAudioPlaybackCallback(callback); }
        catch (RuntimeException failure) { android.util.Log.w("AVAS", "unregisterAudioPlaybackCallback", failure); }
        callback = null;
    }

    @Override public synchronized void close() {
        closed = true;
        unregister();
        thread.quitSafely();
    }
}
