package com.byd.extend;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Process;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;

/** Fixed authorized-ADB recovery for an old worker that rejects the newly installed app UID. */
public final class MotionWorkerRecovery {
    public static void main(String[] args) {
        try {
            if (Process.myUid() != 2000 || args.length != 2)
                throw new SecurityException("Motion recovery requires shell UID and current app identity");
            if (android.os.Looper.myLooper() == null) android.os.Looper.prepareMainLooper();
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Object instance = thread.getMethod("systemMain").invoke(null);
            Context context = (Context) thread.getMethod("getSystemContext").invoke(instance);
            ApplicationInfo app = context.getPackageManager().getApplicationInfo("com.byd.extend", 0);
            long update = context.getPackageManager().getPackageInfo("com.byd.extend", 0).lastUpdateTime;
            if (app.uid != Integer.parseInt(args[0]) || !(app.sourceDir + ":" + update).equals(args[1]))
                throw new SecurityException("installed Extend identity changed before Motion recovery");
            ArrayList<Identity> candidates = new ArrayList<>();
            File[] processes = new File("/proc").listFiles();
            if (processes == null) throw new java.io.IOException("cannot enumerate /proc");
            for (File process : processes) {
                if (!process.getName().matches("[0-9]+")) continue;
                String command;
                try { command = read(process, "cmdline"); }
                catch (java.nio.file.NoSuchFileException gone) { continue; }
                catch (java.nio.file.AccessDeniedException otherUid) { continue; }
                if (!MotionDetectorProtocol.PROCESS_NAME.equals(command.split("\u0000", -1)[0])) continue;
                candidates.add(Identity.read(process));
            }
            if (candidates.size() != 1) throw new IllegalStateException("expected one obsolete Motion worker, found " + candidates.size());
            Identity old = candidates.get(0);
            if (old.apk.equals(app.sourceDir))
                throw new SecurityException("refusing unverified retirement of a worker loaded from the current APK");
            if (!old.equals(Identity.read(new File("/proc/" + old.pid))))
                throw new SecurityException("Motion process identity changed before retirement");
            System.out.println("motion_stale_owner_retire pid=" + old.pid + " start_ticks=" + old.start
                    + " apk=" + old.apk + " installed_uid=" + app.uid);
            Os.kill(old.pid, OsConstants.SIGTERM);
            long until = android.os.SystemClock.elapsedRealtime() + 3000;
            while (new File("/proc/" + old.pid).exists()) {
                if (android.os.SystemClock.elapsedRealtime() >= until)
                    throw new IllegalStateException("obsolete Motion worker did not exit");
                Thread.sleep(100);
            }
            System.out.println("motion_stale_owner_retired pid=" + old.pid);
            System.exit(0);
        } catch (Throwable error) { error.printStackTrace(System.err); System.exit(1); }
    }

    static final class Identity {
        final int pid;
        final long start;
        final String apk;
        Identity(int pid, long start, String apk) { this.pid = pid; this.start = start; this.apk = apk; }
        static Identity read(File directory) throws Exception {
            return parse(Integer.parseInt(directory.getName()), MotionWorkerRecovery.read(directory, "cmdline"),
                    MotionWorkerRecovery.read(directory, "status"), MotionWorkerRecovery.read(directory, "stat"),
                    MotionWorkerRecovery.read(directory, "environ"), MotionWorkerRecovery.read(directory, "maps"));
        }
        static Identity parse(int pid, String command, String status, String stat, String environment, String maps) {
            if (pid <= 0 || !MotionDetectorProtocol.PROCESS_NAME.equals(command.split("\u0000", -1)[0])
                    || !java.util.regex.Pattern.compile("(?m)^Uid:\\s+2000\\s+2000\\s+2000\\s+2000$").matcher(status).find())
                throw new SecurityException("Motion process name/UID mismatch");
            int closing = stat.lastIndexOf(')');
            if (closing < 0 || !stat.startsWith(pid + " (")) throw new IllegalArgumentException("invalid process stat");
            String[] fields = stat.substring(closing + 1).trim().split("\\s+");
            if (fields.length < 20) throw new IllegalArgumentException("truncated process stat");
            long start = Long.parseLong(fields[19]);
            if (start <= 0) throw new IllegalArgumentException("invalid process start time");
            String apk = null;
            for (String entry : environment.split("\u0000", -1)) if (entry.startsWith("CLASSPATH=")) {
                if (apk != null) throw new SecurityException("duplicate worker CLASSPATH");
                apk = entry.substring(10);
            }
            if (apk == null || !apk.matches("/data/app/(?:[^/\\s]+/)?com\\.byd\\.extend-[^/\\s]+/base\\.apk"))
                throw new SecurityException("Motion worker is not backed by an Extend APK");
            boolean mapped = false;
            for (String line : maps.split("\\n")) {
                String[] columns = line.trim().split("\\s+", 6);
                if (columns.length == 6 && (apk.equals(columns[5]) || (apk + " (deleted)").equals(columns[5]))) mapped = true;
            }
            if (!mapped) throw new SecurityException("Motion APK absent from process mappings");
            return new Identity(pid, start, apk);
        }
        @Override public boolean equals(Object value) {
            if (!(value instanceof Identity)) return false;
            Identity other = (Identity) value;
            return pid == other.pid && start == other.start && apk.equals(other.apk);
        }
        @Override public int hashCode() { return java.util.Objects.hash(pid, start, apk); }
    }

    private static String read(File directory, String name) throws java.io.IOException {
        return new String(Files.readAllBytes(new File(directory, name).toPath()), StandardCharsets.UTF_8);
    }
}
