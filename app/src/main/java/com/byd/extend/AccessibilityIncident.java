package com.byd.extend;

import android.content.Context;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;

/** Passive diagnostics only. Never occupy the short ADB channel used by service repair. */
final class AccessibilityIncident implements AutoCloseable {
    private static final String LIST = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES;
    private static final String ENABLED = Settings.Secure.ACCESSIBILITY_ENABLED;
    private final Context context;
    private final BiConsumer<String, Object[]> log;
    private final int user = AvasNotificationAccess.userIdForUid(Process.myUid());
    private final ExecutorService reader = Executors.newFixedThreadPool(2,
            task -> new Thread(task, "accessibility-observation"));
    private volatile boolean closed;
    private volatile Incident current;

    static final class Incident {
        final String id;
        final long started;
        volatile long firstWrite = -1, connected = -1;
        Incident(String id, long started) {
            this.id = id;
            this.started = started;
        }
        synchronized void writing(long now) { if (firstWrite < 0) firstWrite = now; }
        String phaseAt(long end) {
            if (connected >= 0 && end >= connected) return "reconnected";
            return firstWrite >= 0 && end >= firstWrite ? "repair_started" : "before_repair";
        }
    }

    private final ContentObserver observer = new ContentObserver(new Handler(Looper.getMainLooper())) {
        @Override public void onChange(boolean selfChange, Uri uri) {
            if (!closed) snapshot(current, "observed", uri == null ? "unknown" : uri.getLastPathSegment());
        }
    };

    AccessibilityIncident(Context context, BiConsumer<String, Object[]> log) {
        this.context = context;
        this.log = log;
        for (String key : new String[]{LIST, ENABLED}) {
            try {
                context.getContentResolver().registerContentObserver(Settings.Secure.getUriFor(key), false, observer);
            } catch (RuntimeException error) {
                AdbRecoveryDiagnostics.failure(log, "accessibility_observer_failed", key, error);
            }
        }
    }

    void connection(boolean connected) {
        if (closed) return;
        if (connected) {
            Incident previous = current;
            if (previous != null) {
                previous.connected = SystemClock.elapsedRealtime();
                snapshot(previous, "connected", "");
                current = null;
            }
            return;
        }
        Incident incident = new Incident(Process.myPid() + "-" + SystemClock.elapsedRealtimeNanos(),
                SystemClock.elapsedRealtime());
        current = incident;
        snapshot(incident, "disconnected", "");
        try {
            reader.execute(() -> capture(incident, true));
            reader.execute(() -> capture(incident, false));
        } catch (RuntimeException error) {
            AdbRecoveryDiagnostics.failure(log, "accessibility_snapshot_failed", "submit", error,
                    "incident", incident.id);
        }
    }

    Runnable beforeWrite(String operation) {
        Incident incident = current;
        if (incident != null) incident.writing(SystemClock.elapsedRealtime());
        snapshot(incident, "before_own_write", operation);
        return () -> snapshot(incident, "after_own_write", operation);
    }

    private void snapshot(Incident incident, String phase, String operation) {
        String id = incident == null ? "none" : incident.id;
        try {
            long at = SystemClock.elapsedRealtime();
            String enabled = Settings.Secure.getString(context.getContentResolver(), ENABLED);
            String services = Settings.Secure.getString(context.getContentResolver(), LIST);
            log.accept("accessibility_settings_snapshot", new Object[]{"incident", id, "phase", phase,
                    "operation", operation, "observed_ms", at, "pid", Process.myPid(), "android_user", user,
                    "accessibility_enabled", enabled, "enabled_services",
                    AccessibilitySettingsWriter.componentList(services),
                    "first_own_write_ms", incident == null ? -1 : incident.firstWrite});
        } catch (RuntimeException error) {
            AdbRecoveryDiagnostics.failure(log, "accessibility_snapshot_failed", phase, error, "incident", id);
        }
    }

    private void capture(Incident incident, boolean services) {
        if (closed) return;
        long start = SystemClock.elapsedRealtime();
        String section = services ? "services" : "processes";
        try {
            LocalAdbClient.Result result = LocalAdbClient.executeDedicatedText(context,
                    services ? "dumpsys accessibility" : "ps -A -o PID,NAME",
                    services ? 262144 : 65536, 2000, null, log);
            long end = SystemClock.elapsedRealtime();
            if (closed) return;
            String filtered = !result.ok ? "" : services
                    ? AccessibilitySettingsWriter.serviceBindingState(result.output, user)
                    : AccessibilitySettingsWriter.automationProcesses(result.output);
            log.accept("accessibility_incident", new Object[]{"incident", incident.id, "section", section,
                    "pid", Process.myPid(), "android_user", user, "disconnect_ms", incident.started,
                    "started_ms", start, "finished_ms", end, "first_own_write_ms", incident.firstWrite,
                    "start_phase", incident.phaseAt(start), "end_phase", incident.phaseAt(end),
                    "ok", result.ok, "exit_code", result.exitCode,
                    "ui_automation", !services || filtered.isEmpty() ? "unknown" :
                    String.valueOf(filtered.contains("Ui Automation[") || filtered.contains("UiAutomation[")),
                    "state", AdbRecoveryDiagnostics.safeText(filtered),
                    "error", AdbRecoveryDiagnostics.safeText(result.error)});
            if (result.cause != null) AdbRecoveryDiagnostics.failure(log,
                    "accessibility_snapshot_failed", section, result.cause, "incident", incident.id);
        } catch (RuntimeException error) {
            AdbRecoveryDiagnostics.failure(log, "accessibility_snapshot_failed", section, error,
                    "incident", incident.id);
        }
    }

    @Override public void close() {
        closed = true;
        reader.shutdownNow();
        try { context.getContentResolver().unregisterContentObserver(observer); }
        catch (RuntimeException error) {
            AdbRecoveryDiagnostics.failure(log, "accessibility_observer_failed", "unregister", error);
        }
    }
}
