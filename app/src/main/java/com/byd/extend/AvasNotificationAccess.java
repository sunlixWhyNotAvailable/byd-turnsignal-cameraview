package com.byd.extend;

import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Process;
import android.provider.Settings;

import java.util.function.BiConsumer;

/** Exact, read-back-verified access for the AVAS recovery notification listener. */
final class AvasNotificationAccess {
    static final String LISTENER_CLASS = "com.byd.extend.RecoveryNotificationListener";

    private AvasNotificationAccess() {}

    static boolean required(Context context, SharedPreferences preferences) {
        if (context == null || preferences == null) return false;
        try {
            return preferences.getBoolean(GuardRecovery.KEY_AUTO_START, true)
                    && (hasEnabledAvasAudio(preferences)
                        || preferences.getBoolean("adb_recovery_enabled", false)
                        || preferences.getBoolean("motion_monitoring_enabled", false)
                        || CameraChargeSettings.isRemoteViewingEnabled(context)
                                && com.byd.extend.remote.CameraViewingController.hasAuthorizedProfiles(context));
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** Reads the stored AVAS JSON only; it never initializes or rewrites the configuration. */
    static boolean hasEnabledAvasAudio(SharedPreferences preferences) {
        if (preferences == null) return false;
        try {
            String stored = preferences.getString(AvasAudioLibrary.PREF_CONFIG, "");
            if (stored == null || stored.isEmpty()) return false;
            AvasConfig config = AvasConfig.parse(stored);
            return AvasRecoveryPolicy.anyEnabledAvasAudio(config);
        } catch (RuntimeException ignored) {
            // Invalid configuration is handled by its existing owner and must not be reset here.
        }
        return false;
    }

    static boolean isGranted(Context context) {
        if (context == null) return false;
        try {
            return readGranted(context.getApplicationContext());
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean ensureGranted(
            Context context, String reason, BiConsumer<String, Object[]> events, CommandRunner runner) {
        if (context == null) return false;
        Context app = context.getApplicationContext();
        ComponentName listener = listener(app);
        int userId = userIdForUid(Process.myUid());
        return ensureGranted(true, userId,
                listener.flattenToString(), reason, events,
                () -> readGranted(app),
                runner);
    }

    static boolean exactComponentEnabled(String enabledListeners, String exactComponent) {
        String expected = normalizedComponent(exactComponent);
        if (expected == null || enabledListeners == null || enabledListeners.isEmpty()) return false;
        for (String value : enabledListeners.split(":")) {
            if (expected.equals(normalizedComponent(value))) return true;
        }
        return false;
    }

    static String grantCommand(int userId, String exactComponent) {
        return "cmd notification allow_listener " + exactComponent + " " + userId;
    }

    static int userIdForUid(int uid) {
        return uid < 0 ? 0 : uid / 100_000;
    }

    private static String normalizedComponent(String value) {
        if (value == null) return null;
        int slash = value.indexOf('/');
        if (slash <= 0 || slash != value.lastIndexOf('/') || slash == value.length() - 1) {
            return null;
        }
        String packageName = value.substring(0, slash);
        String className = value.substring(slash + 1);
        if (className.startsWith(".")) className = packageName + className;
        return packageName + "/" + className;
    }

    private static boolean readGranted(Context context) {
        ComponentName listener = listener(context);
        if (Build.VERSION.SDK_INT >= 27) {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager == null) throw new IllegalStateException("NotificationManager unavailable");
            return manager.isNotificationListenerAccessGranted(listener);
        }
        String enabled = Settings.Secure.getString(
                context.getContentResolver(), "enabled_notification_listeners");
        return exactComponentEnabled(enabled, listener.flattenToString());
    }

    private static ComponentName listener(Context context) {
        return new ComponentName(context.getPackageName(), LISTENER_CLASS);
    }

    static boolean ensureGranted(
            boolean accessRequired,
            int userId,
            String exactComponent,
            String reason,
            BiConsumer<String, Object[]> events,
            Readback readback,
            CommandRunner commandRunner) {
        if (!accessRequired) return true;
        // A failed status read is not permission to write. The provisioning owner
        // logs the original exception and handles each permission independently.
        if (readback.read()) {
            event(events, "avas_notification_access_readback", "reason", safe(reason), "granted", true);
            return true;
        }

        event(events, "avas_notification_access_requested",
                "reason", safe(reason), "user", userId, "component", exactComponent);
        LocalAdbClient.Result result = commandRunner.run(grantCommand(userId, exactComponent));
        event(events, "avas_notification_access_result",
                "reason", safe(reason), "command_ok", result != null && result.ok,
                "exit_code", result == null ? -1 : result.exitCode,
                "error", result == null ? "missing_result" : AdbRecoveryDiagnostics.safeText(result.error));

        boolean granted = readback.read();
        event(events, "avas_notification_access_readback",
                "reason", safe(reason), "granted", granted);
        return granted;
    }

    private static void event(BiConsumer<String, Object[]> events, String name, Object... fields) {
        if (events != null) events.accept(name, fields);
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    interface Readback {
        boolean read();
    }

    interface CommandRunner {
        LocalAdbClient.Result run(String command);
    }
}
