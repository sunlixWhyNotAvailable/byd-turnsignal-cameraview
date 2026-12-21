package com.byd.extend;

import java.lang.reflect.InvocationTargetException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Fixed identities shared by the launcher, the protected provider and its shell clients. */
enum HelperRegistration {
    GUARD(TurnSignalShellProtocol.SERVICE_NAME, TurnSignalShellProtocol.DESCRIPTOR,
            TurnSignalShellProtocol.VERSION, TurnSignalShellProtocol.LOG_PATH),
    MOTION(MotionDetectorProtocol.SERVICE_NAME, MotionDetectorProtocol.DESCRIPTOR,
            MotionDetectorProtocol.VERSION, MotionDetectorProtocol.LOG_PATH),
    KEEPALIVE(AvasRecoveryDaemonProtocol.SERVICE_NAME, AvasRecoveryDaemonProtocol.DESCRIPTOR,
            AvasRecoveryDaemonProtocol.VERSION, AvasRecoveryDaemonProtocol.BOOT_LOG_PATH),
    CAMERA(CameraShellProtocol.SERVICE_NAME, CameraShellProtocol.DESCRIPTOR,
            CameraShellProtocol.VERSION, CameraShellProtocol.LOG_PATH),
    AVM(StockAvmShellProtocol.SERVICE_NAME, StockAvmShellProtocol.DESCRIPTOR,
            StockAvmShellProtocol.VERSION, StockAvmShellProtocol.LOG_PATH),
    VIEWING(CameraViewingShellProtocol.SERVICE_NAME, CameraViewingShellProtocol.DESCRIPTOR,
            CameraViewingShellProtocol.VERSION, CameraViewingShellProtocol.LOG_PATH);

    final String service, descriptor, log;
    final int version;

    HelperRegistration(String service, String descriptor, int version, String log) {
        this.service = service;
        this.descriptor = descriptor;
        this.version = version;
        this.log = log;
    }

    boolean needs(HelperRegistration peer) {
        return this == GUARD && (peer == CAMERA || peer == AVM)
                || this == MOTION && peer == GUARD
                || this == VIEWING && (peer == GUARD || peer == MOTION);
    }

    static boolean denied(Throwable t) {
        return t instanceof SecurityException || t instanceof InvocationTargetException
                && t.getCause() instanceof SecurityException;
    }

    private static final Pattern RECEIPT =
            Pattern.compile("(?m)^(?:byd_launch_identity|camera_process_identity)=(\\d+):(\\d+)\\s*$");

    static String receipt(String output) {
        Matcher m = RECEIPT.matcher(output);
        if (!m.find()) return null;
        try {
            int pid = Integer.parseInt(m.group(1));
            long ticks = Long.parseLong(m.group(2));
            return pid > 1 && ticks > 0 && !m.find() ? pid + ":" + ticks : null;
        } catch (NumberFormatException invalid) { return null; }
    }

    static boolean started(LocalAdbClient.Result result) {
        return result != null && !result.authorizationRequired && !result.superseded
                && result.output != null && (result.ok || result.commandReadTimeout
                || result.exitCode == 1 && result.output.trim().endsWith("service_unconfirmed"))
                && receipt(result.output) != null;
    }

    static long ticks(String stat) {
        // proc field 2 (comm) can contain spaces and parentheses. starttime is field 22.
        int end = stat.lastIndexOf(") ");
        if (end < 0) throw new IllegalArgumentException("missing process name");
        String[] fields = stat.substring(end + 2).split(" +");
        if (fields.length < 20) throw new IllegalArgumentException("missing process start");
        long ticks = Long.parseLong(fields[19]);
        if (ticks <= 0) throw new IllegalArgumentException("invalid process start");
        return ticks;
    }

    static boolean canAttach(String actual, String instance, String stored, String launched) {
        if (actual == null || instance == null || !instance.matches("[a-f0-9-]{36}")) return false;
        if (launched != null) return actual.equals(launched);
        return (actual + ":" + instance).equals(stored);
    }

    // Only the trusted launcher's $! and /proc identify a new process. A log line merely
    // ends the visibility wait so that the launcher can deliver this receipt promptly.
    static final String RECEIPT_COMMAND =
            "child=$!; echo child_pid=$child; child_stat=$(cat /proc/$child/stat); "
            + "child_start=$(set -- ${child_stat##*) }; [ $# -ge 20 ] && shift 19 && echo \"$1\"); "
            + "echo byd_launch_identity=$child:$child_start; ";

    static String protect(String command, String pending) {
        if (pending == null) return command;
        if (!pending.equals(receipt("byd_launch_identity=" + pending)))
            throw new IllegalArgumentException("Invalid pending process identity");
        int split = pending.indexOf(':');
        String pid = pending.substring(0, split);
        return "pending_start=gone; if [ -d /proc/" + pid + " ]; then "
                + "pending_stat=$(cat /proc/" + pid + "/stat); "
                + "pending_start=$(set -- ${pending_stat##*) }; [ $# -ge 20 ] && shift 19 && echo \"$1\"); fi; "
                + "if [ -z \"$pending_start\" ] || [ \"$pending_start\" = " + pending.substring(split + 1)
                + " ]; then echo helper_rejoin_pending; false; else " + command + "; fi";
    }

    String registrationCheck() {
        String intervals = this == GUARD ? "1 2 3" : "1 2 3 4 5 6";
        return RECEIPT_COMMAND
                + "for i in " + intervals + "; do service list 2>/dev/null | grep -Fq '" + service
                + ":' && break; " + waiting() + " && break; sleep " + (this == GUARD ? "1" : "0.5") + "; done; "
                + "services=$(service list); list_rc=$?; echo service_list_exit=$list_rc; "
                + "if [ \"$list_rc\" = 0 ] && printf '%s\\n' \"$services\" | grep -Fq '" + service
                + ":'; then echo service_visible; elif " + waiting() + "; then echo helper_handoff_pending; else "
                + "if [ ! -d /proc/$child ]; then wait \"$child\"; echo child_exit=$?; fi; "
                + "echo service_unconfirmed; false; fi";
    }

    // Camera startup is already supervised by the caller. Return its identity even on a slow start.
    String cameraWait() {
        return "for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do "
                + "service list 2>/dev/null | grep -Fq '" + service + ":' && break; "
                + "if " + waiting() + "; then echo helper_handoff_pending; break; fi; "
                + "[ -d /proc/$child ] || break; sleep 0.15; done";
    }

    private String waiting() {
        return "tail -c 4096 " + log + " 2>/dev/null | grep -Fq \"extend_join=$child:$child_start:" + name() + "\"";
    }
}
