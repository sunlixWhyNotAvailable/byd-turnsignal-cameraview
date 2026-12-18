package com.byd.extend;

import android.content.Context;
import android.os.Process;
import android.os.SystemClock;

import com.byd.extend.remote.CameraViewingDiagnostics;

import java.util.UUID;

/** Failure evidence from the current attempt, before another launch can truncate the boot log. */
final class HelperStartupDiagnostics {
    enum Helper {
        GUARD(TurnSignalShellProtocol.SERVICE_NAME, TurnSignalShellProtocol.PROCESS_NAME,
                TurnSignalShellProtocol.VERSION, TurnSignalShellProtocol.LOCK_PATH,
                TurnSignalShellProtocol.LOG_PATH, ShellFatalJournal.PATH),
        MOTION(MotionDetectorProtocol.SERVICE_NAME, MotionDetectorProtocol.PROCESS_NAME,
                MotionDetectorProtocol.VERSION, MotionDetectorProtocol.LOCK_PATH, MotionDetectorProtocol.LOG_PATH),
        KEEPALIVE(AvasRecoveryDaemonProtocol.SERVICE_NAME, AvasRecoveryDaemonProtocol.PROCESS_NAME,
                AvasRecoveryDaemonProtocol.VERSION, AvasRecoveryDaemonProtocol.LOCK_PATH,
                AvasRecoveryDaemonProtocol.BOOT_LOG_PATH, AvasRecoveryDaemonProtocol.LOG_PATH);

        final String service, process, lock;
        final int protocol;
        final String[] logs;
        private String previous;
        private String original;

        Helper(String service, String process, int protocol, String lock, String... logs) {
            this.service = service;
            this.process = process;
            this.protocol = protocol;
            this.lock = lock;
            this.logs = logs;
        }

        synchronized String repeated(String signature, String attempt) {
            if (signature.equals(previous)) return original;
            previous = signature;
            original = attempt;
            return null;
        }

        // Called immediately after '&'. Preserve the service check result even if sleep succeeded.
        String registrationCheck() {
            String intervals = this == GUARD ? "1 2 3" : "1 2 3 4 5 6";
            return "child=$!; echo child_pid=$child; "
                    + "for i in " + intervals + "; do service list 2>/dev/null | grep -Fq '" + service
                    + ":' && break; sleep " + (this == GUARD ? "1" : "0.5") + "; done; "
                    + "services=$(service list); list_rc=$?; echo service_list_exit=$list_rc; "
                    + "if [ \"$list_rc\" = 0 ] && printf '%s\\n' \"$services\" | grep -Fq '" + service
                    + ":'; then echo service_visible; else "
                    + "if [ ! -d /proc/$child ]; then wait \"$child\"; echo child_exit=$?; fi; "
                    + "echo service_unconfirmed; false; fi";
        }

        String snapshotCommand(String apkPath) {
            String apk = "'" + apkPath.replace("'", "'\\''") + "'";
            StringBuilder command = new StringBuilder("echo shell_pid=$$; id; ")
                    .append("for bin in setsid app_process; do command -v \"$bin\" || echo missing=$bin; done; ")
                    .append("if [ -r ").append(apk).append(" ]; then echo apk_readable; else echo apk_unreadable; fi; ")
                    .append("ls -ld /data/local/tmp ").append(lock).append(' ').append(apk)
                    .append("; service check ").append(service)
                    .append("; ps -A -o UID,PID,NAME | grep -F '").append(process).append("'; ");
            for (String log : logs) {
                command.append("echo tail=").append(log).append("; tail -c 3072 ").append(log).append("; ");
            }
            return command.append("logcat -d -t 250 -v brief | grep -Ei '")
                    .append(service).append('|').append(process)
                    .append("|TurnSignalShellMain|MotionDetectorShellMain|AvasRecoveryShellMain' | tail -c 2048")
                    .toString();
        }
    }

    final String id;
    private final Helper helper;
    private final long start = SystemClock.elapsedRealtime();
    String ping = "not_attempted";

    HelperStartupDiagnostics(Helper helper, String reference) {
        this.helper = helper;
        id = reference == null ? UUID.randomUUID().toString() : reference;
    }

    static String describe(Throwable failure) {
        return failure == null ? "" : AdbRecoveryDiagnostics.safeText(CameraViewingDiagnostics.describe(failure));
    }

    static boolean canReadEvidence(LocalAdbClient.Result launch) {
        return !launch.authorizationRequired && !launch.superseded
                && (launch.commandReadTimeout || !launch.transportFailed())
                && !Thread.currentThread().isInterrupted();
    }

    // Each Helper keeps its own reference. Process snapshots, stack lines and timing are evidence only.
    static String signature(String stage, LocalAdbClient.Result launch, Throwable primary, String ping, String evidence) {
        StringBuilder key = new StringBuilder(stage);
        if (launch != null) {
            key.append('|').append(launch.exitCode).append('|').append(launch.error);
            if (primary == null) primary = launch.cause;
            for (String line : launch.output.split("\n")) {
                if (!line.startsWith("child_pid=") && !line.isEmpty()) key.append('|').append(line);
            }
        }
        if (primary != null) {
            java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            for (Throwable t = primary; t != null && seen.add(t); t = t.getCause()) {
                key.append('|').append(t.getClass().getName()).append(':').append(t.getMessage());
            }
        } else {
            key.append('|').append(ping.split("\n", 2)[0]);
            String cause = "";
            for (String line : evidence.split("\n")) {
                if (line.matches(".*(?:Exception|Error)(?:: .*|$)|.*\\b(?:rc|errno)=-?\\d+.*"))
                    cause = line.trim();
            }
            key.append('|').append(cause);
        }
        return AdbRecoveryDiagnostics.safeText(key.toString())
                .replaceAll("(?i)\\b((?:child_|shell_|helper_)?pid|elapsed_ms|duration_ms|time_ms|timestamp)[=: ]+\\d+", "$1=*")
                .replaceAll("\\b\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d+|\\(\\s*\\d+\\):", "*");
    }

    void failed(Context context, String stage, LocalAdbClient.Result launch, Throwable error) {
        long duration = SystemClock.elapsedRealtime() - start;
        String detail = describe(error);
        String evidence = "";
        if (launch != null) {
            detail += "\nlaunch exit=" + launch.exitCode + " error=" + launch.error
                    + " output=" + launch.output + "\n" + describe(launch.cause);
            if (canReadEvidence(launch)) {
                try {
                    LocalAdbClient.Result read = LocalAdbClient.executeDedicatedText(context,
                            helper.snapshotCommand(context.getApplicationInfo().sourceDir),
                            16 * 1024, 2000, null, (kind, fields) -> {});
                    evidence = "snapshot_exit=" + read.exitCode + " error=" + read.error + "\n"
                            + read.output + "\n" + describe(read.cause);
                } catch (RuntimeException secondary) {
                    evidence = "snapshot_failed " + describe(secondary);
                }
            }
        }
        String diagnostic = AdbRecoveryDiagnostics.safeText(detail + "\n" + evidence);
        String previous = helper.repeated(signature(stage, launch, error, ping, evidence), id);
        AvasRecoveryJournal.event(context, "helper_startup_failure",
                "service", helper.service, "stage", stage, "attempt", id,
                "protocol", helper.protocol, "build", BuildConfig.VERSION_CODE,
                "app_uid", Process.myUid(), "duration_ms", duration,
                "command_exit", launch == null ? -1 : launch.exitCode,
                "command_output", launch == null ? "" : AdbRecoveryDiagnostics.safeText(launch.output),
                "last_ping", AdbRecoveryDiagnostics.safeText(ping),
                "evidence", previous == null ? diagnostic : "same_as=" + previous);
    }
}
