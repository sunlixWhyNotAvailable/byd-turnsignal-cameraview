package com.byd.extend;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import com.byd.extend.remote.CameraViewingDiagnostics;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Android 10 exempts shell-owned windows from automatic protected-dialog hiding. */
final class LegacyOverlayProtection {
    private static final Set<LegacyCameraOverlayHost> hosts = new HashSet<>();
    private static final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "legacy-overlay-protection");
        thread.setDaemon(true);
        return thread;
    });
    private static Object tasks, listener;
    private static Class<?> taskType, listenerType;
    private static boolean registrationAttempted, pending;
    private static long revision;
    private static String lastFailure;

    static synchronized void add(LegacyCameraOverlayHost host) {
        hosts.add(host);
        requestCheck();
    }

    static synchronized void remove(LegacyCameraOverlayHost host) {
        hosts.remove(host);
        requestCheck();
    }

    static synchronized long requestCheck() {
        revision++;
        if (!pending) {
            pending = true;
            worker.execute(LegacyOverlayProtection::refresh);
        }
        return revision;
    }

    static synchronized boolean isCurrent(long value) { return value == revision; }

    private static void refresh() {
        long retryRevision = -1;
        boolean retried = false;
        while (true) {
            final long observed;
            final boolean empty;
            synchronized (LegacyOverlayProtection.class) {
                observed = revision;
                empty = hosts.isEmpty();
            }
            if (retryRevision != observed) { retryRevision = observed; retried = false; }
            Set<Integer> protectedDisplays = null;
            try {
                if (empty) unregister();
                else {
                    register();
                    protectedDisplays = protectedDisplays(readWindows());
                }
                lastFailure = null;
            } catch (Exception | LinkageError failure) {
                Throwable cause = failure instanceof InvocationTargetException && failure.getCause() != null
                        ? failure.getCause() : failure;
                String key = CameraViewingDiagnostics.describe(cause);
                if (!key.equals(lastFailure)) {
                    CameraViewingDiagnostics.failure("legacy_overlay_protection", "shared", cause);
                    lastFailure = key;
                }
            }
            synchronized (LegacyOverlayProtection.class) {
                if (observed != revision) continue;
                // null means unknown, never evidence that a previously protected dialog closed.
                for (LegacyCameraOverlayHost host : hosts) host.protectionChanged(protectedDisplays, observed);
                if (!empty && protectedDisplays == null && !retried) {
                    retried = true;
                    continue;
                }
                pending = false;
                return;
            }
        }
    }

    private static void register() throws Exception {
        if (registrationAttempted) return;
        if (listener != null) unregister();
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "activity_task");
        if (binder == null) throw new IOException("activity_task service unavailable");
        taskType = Class.forName("android.app.IActivityTaskManager");
        tasks = Class.forName("android.app.IActivityTaskManager$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, binder);
        listenerType = Class.forName("android.app.ITaskStackListener");
        Class<?> stub = Class.forName("android.app.ITaskStackListener$Stub");
        Set<Integer> changes = new HashSet<>();
        for (String name : new String[]{"onTaskStackChanged", "onTaskMovedToFront", "onTaskRemoved", "onTaskDisplayChanged"}) {
            try {
                java.lang.reflect.Field field = stub.getDeclaredField("TRANSACTION_" + name);
                field.setAccessible(true);
                changes.add(field.getInt(null));
            } catch (NoSuchFieldException absent) {
                if (name.equals("onTaskStackChanged")) throw absent;
            }
        }
        Binder callback = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                    throws android.os.RemoteException {
                if (code == INTERFACE_TRANSACTION) {
                    if (reply != null) reply.writeString("android.app.ITaskStackListener");
                    return true;
                }
                if (code >= FIRST_CALL_TRANSACTION && code <= LAST_CALL_TRANSACTION) {
                    if (Binder.getCallingUid() != 1000) throw new SecurityException("task callback requires system UID");
                    data.enforceInterface("android.app.ITaskStackListener");
                    if (changes.contains(code)) requestCheck();
                    if (reply != null) reply.writeNoException();
                    return true;
                }
                return super.onTransact(code, data, reply, flags);
            }
        };
        Object candidate = stub.getMethod("asInterface", IBinder.class).invoke(null, callback);
        listener = candidate;
        try {
            taskType.getMethod("registerTaskStackListener", listenerType).invoke(tasks, candidate);
            registrationAttempted = true;
        } catch (Exception failure) {
            try { unregister(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
        CameraViewingDiagnostics.detail("legacy_overlay_protection", "shared",
                "state=registered uid=" + Process.myUid() + " pid=" + Process.myPid());
    }

    private static void unregister() throws Exception {
        if (listener != null) taskType.getMethod("unregisterTaskStackListener", listenerType).invoke(tasks, listener);
        listener = null;
        tasks = null;
        registrationAttempted = false;
    }

    private static String readWindows() throws Exception {
        java.lang.Process command = new ProcessBuilder("/system/bin/dumpsys", "-t", "1", "window", "-a", "windows")
                .redirectErrorStream(true).start();
        FutureTask<String> output = new FutureTask<>(() -> {
            try (InputStream input = command.getInputStream(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (bytes.size() + count > 2 * 1024 * 1024) throw new IOException("window dump exceeds 2 MiB");
                    bytes.write(buffer, 0, count);
                }
                return bytes.toString("UTF-8");
            }
        });
        Thread drain = new Thread(output, "legacy-window-dump");
        drain.setDaemon(true);
        drain.start();
        Throwable primary = null;
        try {
            if (!command.waitFor(1500, TimeUnit.MILLISECONDS)) throw new IOException("window dump exceeded 1500 ms");
            String text = output.get(300, TimeUnit.MILLISECONDS);
            if (command.exitValue() != 0 || commandDiagnostic(text))
                throw new IOException("window dump failed: exit=" + command.exitValue()
                        + "; diagnostic=" + dumpFailure(text));
            return text;
        } catch (Exception | Error failure) {
            primary = failure;
            throw failure;
        } finally {
            output.cancel(true);
            Throwable cleanupFailure = null;
            try { command.destroyForcibly(); }
            catch (RuntimeException cleanup) { cleanupFailure = cleanup; }
            for (java.io.Closeable stream : new java.io.Closeable[]{command.getInputStream(), command.getOutputStream()}) {
                try { stream.close(); }
                catch (IOException cleanup) {
                    if (cleanupFailure == null) cleanupFailure = cleanup;
                    else cleanupFailure.addSuppressed(cleanup);
                }
            }
            if (cleanupFailure != null) {
                if (primary != null) primary.addSuppressed(cleanupFailure);
                else throw new IOException("window dump cleanup failed", cleanupFailure);
            }
        }
    }

    static boolean commandDiagnostic(String text) {
        for (String line : text.split("\\r?\\n")) {
            if (line.startsWith("DUMP TIMEOUT") || line.startsWith("*** SERVICE 'window' DUMP TIMEOUT")
                    || line.startsWith("Permission Denial:") || line.startsWith("Can't find service: window"))
                return true;
        }
        return false;
    }

    private static String dumpFailure(String text) {
        StringBuilder errors = new StringBuilder();
        for (String line : text.split("\\r?\\n")) {
            if (line.contains("Permission Denial") || line.contains("DUMP TIMEOUT")
                    || line.contains("Can't find service") || line.startsWith("Exception")
                    || line.trim().startsWith("Caused by:") || line.trim().startsWith("Suppressed:")
                    || line.trim().startsWith("at ") || line.trim().matches("\\.\\.\\. \\d+ more"))
                errors.append(line).append('\n');
        }
        return errors.length() == 0 ? "no error line; WindowState content omitted" : errors.toString();
    }

    private static final Pattern WINDOW = Pattern.compile("(?m)^\\s*Window #\\d+ Window\\{[^\\n]*\\}:\\s*$");
    private static final Pattern DISPLAY = Pattern.compile("\\bmDisplayId=(\\d+)\\b");
    private static final Pattern PRIVATE_FLAGS = Pattern.compile("\\bpfl=([^\\r\\n}]+)");

    static Set<Integer> protectedDisplays(String dump) throws IOException {
        Matcher windows = WINDOW.matcher(dump);
        java.util.ArrayList<Integer> starts = new java.util.ArrayList<>();
        while (windows.find()) starts.add(windows.end());
        if (starts.isEmpty()) throw new IOException("window dump has no readable WindowState entries");
        Set<Integer> protectedDisplays = new HashSet<>();
        for (int i = 0; i < starts.size(); i++) {
            String window = dump.substring(starts.get(i), i + 1 < starts.size() ? starts.get(i + 1) : dump.length());
            Matcher display = DISPLAY.matcher(window);
            if (!display.find()) throw new IOException("window dump is missing display identity");
            if (!window.contains("mViewVisibility=") || !window.contains("mHasSurface=")
                    || !window.contains("isReadyForDisplay()="))
                throw new IOException("window dump is missing visibility state");
            if (!window.contains("mViewVisibility=0x0") || !window.contains("mHasSurface=true")
                    || !window.contains("isReadyForDisplay()=true") || window.contains("mPolicyVisibility=false")) continue;
            Matcher flags = PRIVATE_FLAGS.matcher(window);
            if (!flags.find()) continue;
            String value = flags.group(1).trim();
            boolean protectedWindow = value.matches(".*\\bHIDE_NON_SYSTEM_OVERLAY_WINDOWS\\b.*");
            if (value.matches("(?:0x)?[0-9a-fA-F]+"))
                protectedWindow = (Long.parseLong(value.replaceFirst("^0x", ""), 16) & 0x80000L) != 0;
            if (protectedWindow) protectedDisplays.add(Integer.parseInt(display.group(1)));
        }
        return protectedDisplays;
    }
}
