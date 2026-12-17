package com.byd.extend;

import android.content.Context;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import java.util.HashSet;
import java.util.Set;
import java.util.function.BiConsumer;

/** Continuous, latest-value observation, independent of the weather HTTP executor. */
final class WeatherLocationMonitor {
    interface Listener { void changed(WeatherLocationSources.Selection selection); }
    private final Context context;
    private final Listener listener;
    private final BiConsumer<String, Object[]> events;
    private final HandlerThread thread = new HandlerThread("weather-location");
    private final Handler handler;
    private final WeatherLocationSources sources = new WeatherLocationSources();
    private final Set<String> subscribed = new HashSet<>(), errors = new HashSet<>();
    private final WeatherCandidateJournal candidateJournal = new WeatherCandidateJournal();
    private boolean running;
    private LocationListener locations;
    private volatile boolean wanted, closed;
    private volatile long epoch;
    private LocationManager manager;
    private volatile WeatherLocationSources.Selection selection =
            new WeatherLocationSources.Selection(null, "inactive", 0, Long.MAX_VALUE);

    private final Runnable expiry = this::evaluate;

    WeatherLocationMonitor(Context context, Listener listener, BiConsumer<String, Object[]> events) {
        this.context = context;
        this.listener = listener;
        this.events = events;
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    WeatherLocationSources.Selection snapshot() { return selection; }

    void setActive(boolean active) {
        if (closed) return;
        if (wanted == active) { if (active) refresh(); return; }
        wanted = active;
        long owner = ++epoch;
        if (!active) selection = new WeatherLocationSources.Selection(null, "inactive", selection.revision + 1, Long.MAX_VALUE);
        handler.post(() -> {
            if (!active) stop();
            else if (owner == epoch && wanted) startOrRefresh();
        });
    }

    void refresh() {
        if (!closed) handler.post(() -> { if (wanted) startOrRefresh(); });
    }

    void close() {
        closed = true;
        wanted = false;
        epoch++;
        handler.post(() -> { stop(); thread.quitSafely(); });
    }

    private void startOrRefresh() {
        running = true;
        if (manager == null) manager = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        if (manager == null) {
            failure("location_service", new IllegalStateException("LocationManager is null"));
            evaluate();
            return;
        }
        if (locations == null) locations = listenerFor(epoch);
        for (String provider : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER}) {
            try {
                if (manager.getProvider(provider) == null) continue;
                if (!subscribed.contains(provider)) {
                    manager.requestLocationUpdates(provider, 0L, 0f, locations, thread.getLooper());
                    subscribed.add(provider);
                    event("weather_location_subscribed", "provider", provider);
                }
                Location cached = manager.getLastKnownLocation(provider);
                if (cached != null) accept(cached);
            } catch (SecurityException error) { failure("subscribe_or_cache:" + provider, error); }
            catch (RuntimeException error) { failure("subscribe_or_cache:" + provider, error); }
        }
        evaluate();
    }

    // Android delivers each callback on the same looper as startOrRefresh and stop.
    private LocationListener listenerFor(long owner) {
        return new LocationListener() {
            private boolean current() { return running && wanted && !closed && owner == epoch; }
            @Override public void onLocationChanged(Location value) {
                if (current() && accept(value)) evaluate();
            }
            @Override public void onProviderEnabled(String provider) {
                if (current()) refresh();
            }
            @Override public void onProviderDisabled(String provider) {
                if (!current()) return;
                sources.remove(provider);
                evaluate();
            }
            @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
        };
    }

    private boolean accept(Location value) {
        return sources.accept(new WeatherLocationSources.Fix(value.getProvider(), value.isFromMockProvider(),
                value.getLatitude(), value.getLongitude(), value.hasAccuracy() ? value.getAccuracy() : Float.NaN,
                value.getElapsedRealtimeNanos(), value.getTime()), SystemClock.elapsedRealtimeNanos());
    }

    private void evaluate() {
        if (!running || !wanted) return;
        long nowNanos = SystemClock.elapsedRealtimeNanos();
        WeatherLocationSources.Selection next = sources.select(nowNanos);
        WeatherLocationSources.Selection before = selection;
        selection = next;
        listener.changed(next);
        if (!before.source.equals(next.source)) event("weather_location_source", "from", before.source,
                "to", next.source, "reason", next.reason, "revision", next.revision);
        if (DiagnosticLogPolicy.extended()) {
            candidateJournal.write(sources.fixes(), next.fix, nowNanos, DiagnosticLogPolicy.revision(), events);
        }
        handler.removeCallbacks(expiry);
        if (next.nextCheckMs != Long.MAX_VALUE) {
            handler.postDelayed(expiry, Math.max(1, next.nextCheckMs - SystemClock.elapsedRealtime()));
        }
    }

    private void stop() {
        running = false;
        handler.removeCallbacks(expiry);
        sources.clear();
        candidateJournal.clear();
        selection = new WeatherLocationSources.Selection(null, "inactive", selection.revision + 1, Long.MAX_VALUE);
        if (manager != null && locations != null) {
            try { manager.removeUpdates(locations); }
            catch (RuntimeException error) { failure("unsubscribe_locations", error); }
        }
        locations = null;
        subscribed.clear();
        errors.clear();
    }

    private void failure(String operation, Throwable error) {
        String key = operation + ':' + error.getClass().getName() + ':' + error.getMessage();
        if (errors.add(key)) event("weather_location_failed", "operation", operation,
                "stack", android.util.Log.getStackTraceString(error));
    }

    private void event(String name, Object... fields) { events.accept(name, fields); }
}
