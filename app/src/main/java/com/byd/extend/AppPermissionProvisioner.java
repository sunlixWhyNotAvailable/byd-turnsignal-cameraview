package com.byd.extend;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Process;
import android.os.Build;
import android.provider.Settings;
import java.util.EnumSet;
import java.util.function.BooleanSupplier;
import java.util.function.BiConsumer;

/** Provisioning is independent of feature activation. Call only from an app worker. */
final class AppPermissionProvisioner {
    private AppPermissionProvisioner() {}

    static boolean hasWriteSecureSettings(Context context) {
        return context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
                == PackageManager.PERMISSION_GRANTED;
    }

    static boolean hasBluetoothCallAccess(Context context) {
        if ((Build.VERSION.SDK_INT < 31 || context.getApplicationInfo().targetSdkVersion <= 30)
                && context.checkSelfPermission(Manifest.permission.BLUETOOTH)
                        != PackageManager.PERMISSION_GRANTED) return false;
        return Build.VERSION.SDK_INT < 31
                || context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                        == PackageManager.PERMISSION_GRANTED;
    }

    /** Native app-UID readback works even while ADB is unavailable. Binding is separate. */
    static boolean hasAccessibilityAccess(Context context) {
        try {
            return readAccessibilityAccess(context);
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private static boolean readAccessibilityAccess(Context context) {
        return Settings.Secure.getInt(context.getContentResolver(),
                Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
                && WeatherAccessibilitySettings.hasOwnService(Settings.Secure.getString(
                context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES));
    }

    enum Access { WSS, NOTIFICATIONS, ACCESSIBILITY }

    static void ensure(Context context, String reason, BiConsumer<String, Object[]> events) {
        ensure(context, reason, events, EnumSet.allOf(Access.class),
                () -> !LocalAdbClient.AUTHORIZATION.pending()
                        && LocalAdbClient.AUTHORIZATION.pendingFirstOpen() == null);
    }

    /** Only a proven technical failure is eligible for a second read and repair. */
    static synchronized EnumSet<Access> ensure(Context context, String reason,
            BiConsumer<String, Object[]> events, EnumSet<Access> requested, BooleanSupplier current) {
        Context app = context.getApplicationContext();
        int user = AvasNotificationAccess.userIdForUid(Process.myUid());
        EnumSet<Access> retry = EnumSet.noneOf(Access.class);
        EnumSet<Access> rejected = EnumSet.noneOf(Access.class);
        for (Access access : requested) {
            if (!current.getAsBoolean()) break;
            AvasNotificationAccess.CommandRunner command = value -> {
                if (!current.getAsBoolean()) return LocalAdbClient.Result.cancelled();
                LocalAdbClient.Result result = run(app, value, access, reason, events);
                if (result.transportFailed()) retry.add(access);
                else if (!result.ok) rejected.add(access);
                return result;
            };
            try {
                boolean granted;
                switch (access) {
                    case WSS:
                        if (!hasWriteSecureSettings(app)) {
                            command.run("pm grant --user " + user + " " + app.getPackageName()
                                    + " android.permission.WRITE_SECURE_SETTINGS");
                        }
                        granted = hasWriteSecureSettings(app);
                        event(events, "app_permission_readback", "permission", "wss",
                                "reason", reason, "granted", granted);
                        if (granted && current.getAsBoolean()) applyAdbConnectionTimePolicy(app, reason, events);
                        break;
                    case NOTIFICATIONS:
                        granted = AvasNotificationAccess.ensureGranted(app, reason, events, command);
                        break;
                    case ACCESSIBILITY:
                        granted = ensureAccessibility(app, user, reason, events, command, current);
                        break;
                    default: throw new AssertionError(access);
                }
                if (granted) retry.remove(access);
            } catch (RuntimeException failure) {
                AdbRecoveryDiagnostics.failure(events, "app_permission_readback_failed",
                        "permission_provision", failure, "permission", access.name(), "reason", reason);
                if (!rejected.contains(access) && temporaryReadFailure(failure)) retry.add(access);
                else retry.remove(access);
            }
        }
        if (Build.VERSION.SDK_INT >= 31 && CallsRuntime.requiresBluetoothConnect(app)) {
            event(events, "app_permission_readback", "permission", "bluetooth_calls",
                    "reason", reason, "granted", hasBluetoothCallAccess(app));
        }
        return retry;
    }

    static boolean temporaryReadFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SecurityException) return false;
            if (cause instanceof android.os.DeadObjectException
                    || cause instanceof java.util.concurrent.TimeoutException) return true;
        }
        return false;
    }

    private static void applyAdbConnectionTimePolicy(Context app, String reason,
            BiConsumer<String, Object[]> events) {
        try {
            String key = "adb_allowed_connection_time";
            if (Settings.Global.getLong(app.getContentResolver(), key, -1L) != 0L) {
                Settings.Global.putLong(app.getContentResolver(), key, 0L);
            }
            event(events, "adb_connection_time_policy", "reason", reason,
                    "readback", Settings.Global.getLong(app.getContentResolver(), key, -1L));
        } catch (RuntimeException failure) {
            AdbRecoveryDiagnostics.failure(events, "adb_connection_time_policy_failed",
                    "settings_global_adb_allowed_connection_time", failure, "reason", reason);
        }
    }

    private static boolean ensureAccessibility(Context app, int user, String reason,
            BiConsumer<String, Object[]> events, AvasNotificationAccess.CommandRunner command,
            BooleanSupplier current) {
        AccessibilitySettingsWriter.Result result = AccessibilitySettingsWriter.ensureEnabled(
                new AccessibilitySettingsWriter.Access() {
                    @Override public String readServices() {
                        return Settings.Secure.getString(app.getContentResolver(),
                                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
                    }

                    @Override public boolean writeServices(String value) {
                        return command.run("settings --user " + user
                                + " put secure enabled_accessibility_services " + quote(value)).ok;
                    }

                    @Override public boolean enableAccessibility() {
                        if (Settings.Secure.getInt(app.getContentResolver(),
                                Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1) return true;
                        if (!command.run("settings --user " + user
                                + " put secure accessibility_enabled 1").ok) return false;
                        return Settings.Secure.getInt(app.getContentResolver(),
                                Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1;
                    }
                }, false, () -> !current.getAsBoolean(), () -> true,
                event -> event(events, event, "reason", reason));
        boolean granted = readAccessibilityAccess(app);
        event(events, "app_permission_readback", "permission", "accessibility",
                "reason", reason, "granted", granted, "listed", result.listed, "ok", result.ok);
        event(events, "app_accessibility_binding_readback", "reason", reason,
                "bound", WeatherRefreshAccessibilityService.isConnected());
        return granted;
    }

    private static String quote(String value) { return "'" + value.replace("'", "'\\''") + "'"; }

    private static LocalAdbClient.Result run(Context app, String command, Access access, String reason,
            BiConsumer<String, Object[]> events) {
        String permission = access.name().toLowerCase(java.util.Locale.ROOT);
        Runnable afterWrite = access == Access.ACCESSIBILITY
                ? CameraHelperService.traceAccessibilityWrite("provision_" + reason) : null;
        try {
            LocalAdbClient.Result result = LocalAdbClient.executeAuthorized(app, command,
                    events == null ? null : (kind, fields) -> events.accept(kind,
                            "local_adb_stage".equals(kind)
                                    ? AdbRecoveryDiagnostics.transportFields(kind, fields) : fields));
            event(events, "app_permission_command", "permission", permission, "reason", reason,
                    "ok", result.ok, "exit_code", result.exitCode, "error",
                    AdbRecoveryDiagnostics.safeText(result.error));
            return result;
        } finally {
            if (afterWrite != null) afterWrite.run();
        }
    }

    private static void event(BiConsumer<String, Object[]> events, String kind, Object... fields) {
        if (events != null) events.accept(kind, fields);
    }
}
