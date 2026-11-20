package com.byd.extend;

import android.os.Build;
import android.os.Process;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Bounded recovery of Extend's own Android 10 Accessibility component. */
final class LegacyAccessibilityRecovery {
    static final String OP = "android:bind_accessibility_service";
    private static final Path SHELL_TMP = Paths.get("/data/local/tmp");
    private static final String PACKAGE = BuildConfig.APPLICATION_ID;
    private static final String SETTING = "enabled_accessibility_services";
    private static final Pattern OP_MODE = Pattern.compile(
            "(?im)^\\s*(?:Uid mode:\\s*)?(?:android:bind_accessibility_service|BIND_ACCESSIBILITY_SERVICE):\\s*(\\w+)");

    private LegacyAccessibilityRecovery() {}

    static boolean applies() { return Build.VERSION.SDK_INT == 29; }

    static boolean deniedAppOp(String output) {
        return hasMode(output, "deny", "ignore", "errored", "ignored");
    }

    static boolean allowedAppOp(String output) {
        return hasMode(output, "allow") && !deniedAppOp(output);
    }

    private static boolean hasMode(String output, String... modes) {
        Matcher match = OP_MODE.matcher(output == null ? "" : output);
        while (match.find()) {
            for (String mode : modes) if (mode.equalsIgnoreCase(match.group(1))) return true;
        }
        return false;
    }

    static boolean hasStrandedBinding(String dump, String services, int user) {
        if (dump == null || services == null || !dump.contains("ACCESSIBILITY MANAGER")
                || !services.contains("ACTIVITY MANAGER SERVICES")
                || dump.contains("Ui Automation[") || dump.contains("UiAutomation[")
                || dump.contains("suppressingAccessibilityServices=true"))
            return false;
        boolean currentUser = false;
        String bound = null, enabled = null, binding = null;
        for (String raw : dump.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("User state[")) {
                if (currentUser) break;
                currentUser = line.startsWith("User state[attributes:{id=" + user + ",")
                        && line.contains("currentUser=true");
            } else if (currentUser && line.startsWith("Bound services:")) bound = line;
            else if (currentUser && line.startsWith("Enabled services:")) enabled = line;
            else if (currentUser && line.startsWith("Binding services:")) binding = line;
        }
        if (bound == null || enabled == null || binding == null || ownComponent(bound)
                || !ownComponent(enabled) || !ownComponent(binding)) return false;
        for (String line : services.split("\n")) {
            if (line.contains("ServiceRecord{") && line.contains(" u" + user + " ") && ownComponent(line))
                return false;
        }
        return true;
    }

    private static boolean ownComponent(String line) {
        return OWN_COMPONENT.matcher(line).find();
    }

    private static final Pattern OWN_COMPONENT = Pattern.compile(
            "(?<![a-zA-Z0-9_.])com\\.byd\\.extend/(?:com\\.byd\\.extend)?\\.WeatherRefreshAccessibilityService(?![a-zA-Z0-9_.$])");

    static boolean stranded(int user) throws Exception {
        if (Process.myUid() != 2000 || !applies()) throw new SecurityException("legacy recovery requires shell on API 29");
        if (!Integer.toString(user).equals(command("am", "get-current-user"))) return false;
        return hasStrandedBinding(command("dumpsys", "accessibility"),
                command("dumpsys", "activity", "services", PACKAGE), user);
    }

    private static Path marker(int user) {
        return SHELL_TMP.resolve("bydextend_accessibility_restart_" + user);
    }

    static synchronized boolean claim(int user) throws IOException {
        String boot = new String(Files.readAllBytes(Paths.get("/proc/sys/kernel/random/boot_id")),
                StandardCharsets.US_ASCII).trim();
        if (!boot.matches("[a-fA-F0-9-]{36}")) throw new IOException("invalid boot ID");
        Path path = marker(user);
        if (Files.exists(path) && boot.equals(new String(Files.readAllBytes(path), StandardCharsets.US_ASCII)))
            return false;
        Files.write(path, boot.getBytes(StandardCharsets.US_ASCII));
        return true;
    }

    static synchronized void clearAfterVehicleOff(int user) throws IOException {
        if (Process.myUid() == 2000 && applies()) Files.deleteIfExists(marker(user));
    }

    static void stopAndRestore(int user) throws Exception {
        String target = Integer.toString(user);
        Exception failure = null;
        try {
            command("am", "force-stop", "--user", target, PACKAGE);
            // Android removes our enabled entry while clearing the outstanding bind.
            long deadline = android.os.SystemClock.elapsedRealtime() + 2000;
            while (WeatherAccessibilitySettings.hasOwnService(services(target))) {
                if (android.os.SystemClock.elapsedRealtime() >= deadline)
                    throw new IOException("Accessibility service entry remained after force-stop");
                Thread.sleep(100);
            }
        } catch (Exception stopFailure) {
            failure = stopFailure;
        }
        try {
            String latest = services(target);
            if (!WeatherAccessibilitySettings.hasOwnService(latest)) {
                command("settings", "--user", target, "put", "secure", SETTING,
                        WeatherAccessibilitySettings.transformEnabledAccessibilityServices(latest, true));
                if (!WeatherAccessibilitySettings.hasOwnService(services(target)))
                    throw new IOException("Accessibility service entry missing after restoration");
            }
            if (!"1".equals(command("settings", "--user", target, "get", "secure", "accessibility_enabled")))
                command("settings", "--user", target, "put", "secure", "accessibility_enabled", "1");
        } catch (Exception restoreFailure) {
            if (failure == null) failure = restoreFailure;
            else failure.addSuppressed(restoreFailure);
        }
        if (failure != null) throw failure;
    }

    private static String services(String user) throws Exception {
        return command("settings", "--user", user, "get", "secure", SETTING);
    }

    private static String command(String... args) throws Exception {
        Path output = Files.createTempFile(SHELL_TMP, "bydextend-accessibility-", ".txt");
        try {
            java.lang.Process process = new ProcessBuilder(args).redirectErrorStream(true)
                    .redirectOutput(output.toFile()).start();
            try {
                if (!process.waitFor(4, TimeUnit.SECONDS))
                    throw new IOException("timed out: " + args[0] + " " + args[1]);
                if (Files.size(output) > 262144)
                    throw new IOException("incomplete diagnostic: " + args[0] + " " + args[1]);
                String result = new String(Files.readAllBytes(output), StandardCharsets.UTF_8).trim();
                if (process.exitValue() != 0 || result.startsWith("Error:") || result.startsWith("Exception"))
                    throw new IOException(args[0] + " " + args[1] + "; exit=" + process.exitValue() + "; " + result);
                return result;
            } finally {
                process.destroyForcibly();
            }
        } finally {
            try { Files.deleteIfExists(output); }
            catch (IOException cleanup) { cleanup.printStackTrace(System.err); }
        }
    }
}
