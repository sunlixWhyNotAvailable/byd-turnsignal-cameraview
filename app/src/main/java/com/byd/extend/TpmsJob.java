package com.byd.extend;

import android.content.Context;
import android.hardware.bydauto.BYDAutoEventValue;
import android.hardware.bydauto.mqtt.AbsBYDAutoMqttListener;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;
import android.system.Os;
import android.util.AtomicFile;

import java.io.*;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

import static com.byd.extend.TpmsClient.*;

/** One bounded session, isolated so missing OEM classes cannot prevent helper startup. */
final class TpmsJob {
    private final TpmsHost host;
    private final Plan plan;
    private final String ref;
    private final TpmsHost.LogEvent log;
    private final int appUid;
    private final ArrayBlockingQueue<byte[]> frames = new ArrayBlockingQueue<>(64);
    private final Set<String> received = new HashSet<>();
    private final long started = SystemClock.elapsedRealtime();
    private final Listener listener = new Listener();
    private volatile Throwable callbackError;
    private IBinder autoservice;
    private Object device;
    private Method sendMethod, unregister;
    private boolean registered, sessionSent, sessionExited, exitAttempted, foreign, attempted;
    private String block = "";
    private List<String> actual = Collections.emptyList();
    private Problem problem = Problem.NONE;
    private String step = "initialize";
    private int slot = -1;
    private AtomicFile journal;
    private JSONObject ledger;

    TpmsJob(TpmsHost host, int appUid, Plan plan, String ref, TpmsHost.LogEvent log) {
        this.host = host;
        this.appUid = appUid;
        this.plan = plan;
        this.ref = ref;
        this.log = log;
    }

    final class Listener extends AbsBYDAutoMqttListener {
        @Override public void onDataEventChanged(int type, BYDAutoEventValue value) {
            if (type != 0x9900010A) return;
            try {
                if (value == null || value.bufferDataValue == null) throw new IOException("Missing RX buffer");
                if (value.bufferDataValue.length > 4096 || !frames.offer(value.bufferDataValue.clone()))
                    throw new IOException("Diagnostic RX queue exceeded");
            } catch (Throwable error) { remember(error); }
        }
        @Override public void onError(int code, String message) { remember(new IOException("OEM RX " + code + ": " + message)); }
        synchronized void remember(Throwable error) {
            if (callbackError == null) callbackError = error;
            else callbackError.addSuppressed(error);
        }
    }

    Result run(Context context) {
        try {
            autoservice = (IBinder) call(Class.forName("android.os.ServiceManager").getMethod("getService", String.class), null, "autoservice");
            if (autoservice == null) throw new IOException("autoservice unavailable");
            guard(false);
            Class<?> type = Class.forName("android.hardware.bydauto.mqtt.BYDAutoMqttDevice");
            device = call(type.getMethod("getInstance", Context.class), null, context);
            sendMethod = type.getMethod("set", int[].class, BYDAutoEventValue.class);
            unregister = type.getMethod("unregisterListener", AbsBYDAutoMqttListener.class);
            registered = true;
            call(type.getMethod("registerListener", AbsBYDAutoMqttListener.class, int[].class), device, listener, new int[]{0x9900010A});
            byte[] passive = frames.poll(2000, TimeUnit.MILLISECONDS);
            if (passive != null) {
                foreign = true;
                problem = Problem.DIAGNOSTICS;
                throw new IOException("Other diagnostic traffic");
            }
            readSnapshot();
            if (!TpmsData.supportedIdentity(block)) problem = Problem.UNSUPPORTED;
            else if (plan != null) write();
        } catch (Throwable failure) {
            if (problem == Problem.NONE) problem = attempted ? Problem.UNCONFIRMED
                    : plan == null ? Problem.READ_FAILED : Problem.WRITE_FAILED;
            TpmsHost.report(log, ref, step, failure);
        } finally {
            if (sessionSent && !foreign && !exitAttempted) {
                try { exitSession(); }
                catch (Throwable failure) { cleanup("exit_session", failure); }
            }
            if (sessionSent && !sessionExited) SystemClock.sleep(6000);
            if (attempted) {
                actual = Collections.emptyList();
                if (!foreign && sessionExited) {
                    try {
                        host.progress(Phase.VERIFYING, -1);
                        readSnapshot();
                        if (!plan.block.equals(block) || !actual.equals(plan.target)) {
                            throw new IOException("Readback differs from requested TPMS state");
                        }
                        // The ECU may have applied the last change even if its ACK was lost.
                        if (problem == Problem.UNCONFIRMED) problem = Problem.NONE;
                    } catch (Throwable failure) {
                        if (problem == Problem.NONE) problem = Problem.UNCONFIRMED;
                        TpmsHost.report(log, ref, "verify", failure);
                    }
                } else if (problem == Problem.NONE) problem = Problem.UNCONFIRMED;
            }
            if (registered) {
                try { call(unregister, device, listener); }
                catch (Throwable failure) { cleanup("unregister", failure); }
            }
        }
        return new Result(Phase.DONE, problem, block, actual, slot, attempted);
    }

    private void cleanup(String operation, Throwable failure) {
        if (problem == Problem.NONE) problem = Problem.CLEANUP;
        TpmsHost.report(log, ref, operation, failure);
    }

    private void readSnapshot() throws Exception {
        step = "read_identity";
        String identity = positive(TpmsData.READS[0]);
        List<String> ids = new ArrayList<>(4);
        IOException incomplete = null;
        for (int i = 0; i < 4; i++) {
            step = "read_slot_" + i;
            try {
                ids.add(TpmsData.id(TpmsData.slot(i, positive(TpmsData.READS[i + 1]))));
            } catch (Exception failure) {
                IOException error = new IOException("Could not verify wheel " + i, failure);
                if (incomplete == null) incomplete = error;
                else incomplete.addSuppressed(error);
                if (foreign || callbackError != null || host.stopping() || failure instanceof InterruptedException
                        || problem == Problem.STATIONARY || problem == Problem.DIAGNOSTICS
                        || problem == Problem.COOLDOWN) break;
            }
        }
        if (incomplete != null) throw incomplete;
        actual = ids;
        block = identity;
    }

    private void write() throws Exception {
        step = "compare";
        try {
            TpmsData.validatePlan(block, actual, plan.block, plan.expected, plan.target, plan.interruptedTarget);
        } catch (IllegalStateException | IllegalArgumentException changed) {
            problem = Problem.CHANGED;
            throw changed;
        }
        step = "recovery_evidence";
        openLedger();
        boolean recovery = plan.interruptedTarget != null;
        if (recovery && (!proof(plan.target, plan.interruptedTarget).equals(ledger.optString("change"))
                || !TpmsData.partial(plan.target, plan.interruptedTarget, actual, ledger.optInt("last_slot", -1)))) {
            problem = Problem.CHANGED;
            throw new IOException("No matching interrupted operation in this helper");
        }
        long remaining = ledger.optLong("retry_after_ms") - System.currentTimeMillis();
        if (remaining > 0) {
            problem = Problem.COOLDOWN;
            throw new IOException("Diagnostic cooldown remaining_ms=" + remaining);
        }
        step = "access";
        guard(true);
        exact("1003", "5003003201F4");
        unlock();
        if (!recovery) ledger.put("change", proof(actual, plan.target));
        for (int i = 0; i < 4; i++) {
            // Reverse order restores a partial swap through the same verified prefixes.
            int position = recovery ? 3 - i : i;
            if (actual.get(position).equals(plan.target.get(position))) continue;
            slot = position;
            step = "write_slot_" + slot;
            if (!recovery) {
                ledger.put("last_slot", slot);
                saveLedger();
            }
            host.progress(Phase.WRITING, slot);
            String did = String.format(Locale.ROOT, "33%02X", 5 + slot);
            exact("2E" + did + plan.target.get(slot), "6E" + did);
        }
        slot = -1;
    }

    // Only the cooldown and a one-way fingerprint are shell-owned. IDs stay in app-private storage.
    private String proof(List<String> before, List<String> target) throws Exception {
        String input = block + String.join("", before) + String.join("", target);
        return TpmsData.hex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.US_ASCII)));
    }

    private void openLedger() throws Exception {
        File dir = new File("/data/local/tmp/bydextend-tpms-" + appUid);
        if (!dir.isDirectory() && !dir.mkdir()) throw new IOException("Cannot create TPMS session directory");
        if (!dir.getCanonicalFile().equals(dir) || Os.stat(dir.getPath()).st_uid != android.os.Process.myUid())
            throw new IOException("Invalid TPMS session directory");
        Os.chmod(dir.getPath(), 0700);
        journal = new AtomicFile(new File(dir, "session.json"));
        try {
            ledger = new JSONObject(new String(journal.readFully(), StandardCharsets.UTF_8));
        } catch (FileNotFoundException missing) {
            if (journal.getBaseFile().exists() || new File(dir, "session.json.bak").exists()) throw missing;
            ledger = new JSONObject();
        }
    }

    private void saveLedger() throws Exception {
        FileOutputStream stream = journal.startWrite();
        try {
            stream.write(ledger.toString().getBytes(StandardCharsets.UTF_8));
            stream.getFD().sync();
        } catch (IOException failure) {
            journal.failWrite(stream);
            throw failure;
        }
        journal.finishWrite(stream);
        if (!ledger.toString().equals(new String(journal.readFully(), StandardCharsets.UTF_8)))
            throw new IOException("TPMS session persistence did not verify");
    }

    private void unlock() throws Exception {
        String seed = positive("2701");
        if (!seed.matches("6701[0-9A-F]{8}")) throw new IOException("Unexpected seed shape");
        int value = (int) Long.parseLong(seed.substring(4), 16);
        if (value == 0) return;
        long now = System.currentTimeMillis();
        int failures = now - ledger.optLong("last_key_ms") > 1800000 ? 0 : ledger.optInt("failures");
        ledger.put("failures", failures + 1).put("last_key_ms", now)
                .put("retry_after_ms", now + (failures >= 2 ? 1800000 : 60000));
        saveLedger();
        exact(String.format(Locale.ROOT, "2702%08X", TpmsData.securityKey(value)), "6702");
        ledger.remove("failures");
        ledger.remove("last_key_ms");
        ledger.remove("retry_after_ms");
        saveLedger();
    }

    private void exitSession() throws Exception {
        if (sessionExited) return;
        String answer = positive("1001", true);
        if (!answer.equals("5001003201F4")) throw new IOException("Default session response differs");
        sessionExited = true;
    }
    private void exact(String request, String expected) throws Exception {
        String answer = positive(request);
        if (!answer.equals(expected)) throw new IOException("Unexpected response for " + request.substring(0, 4));
    }
    private String positive(String request) throws Exception { return positive(request, false); }
    private String positive(String request, boolean exit) throws Exception {
        JSONObject answer = exchange(request, exit);
        if (!answer.getString("kind").equals("positive")) {
            int nrc = answer.optInt("nrc", -1);
            IOException failure = new IOException("Diagnostic service=" + request.substring(0, 4)
                    + " OEM result=" + answer.optInt("oem_result") + " NRC=" + nrc);
            if (ledger != null && (nrc == 0x36 || nrc == 0x37)) {
                if (problem == Problem.NONE) problem = Problem.COOLDOWN;
                try {
                    ledger.put("retry_after_ms", Math.max(ledger.optLong("retry_after_ms"), System.currentTimeMillis() + 600000));
                    saveLedger();
                } catch (Exception secondary) { failure.addSuppressed(secondary); }
            }
            throw failure;
        }
        return answer.getString("uds");
    }
    private JSONObject exchange(String request, boolean exit) throws Exception {
        boolean fixedRead = Arrays.asList(TpmsData.READS).contains(request);
        if (!fixedRead && !request.matches("100[13]|2701|2702[0-9A-F]{8}|2E330[5-8][0-9A-F]{8}")) throw new SecurityException("Request not allowed");
        if (plan == null && !fixedRead) throw new SecurityException("Read job cannot change session");
        if (host.stopping() && !exit) throw new IOException("Helper is stopping");
        guard(plan != null && !exit && !sessionExited);
        drain();
        if (SystemClock.elapsedRealtime() - started > 60000 && !exit) throw new IOException("Job budget exceeded");
        byte[] uds = TpmsData.bytes(request), packet = new byte[4 + uds.length];
        packet[0] = 0x0A; packet[1] = 7; packet[2] = 0x20; packet[3] = (byte) uds.length;
        System.arraycopy(uds, 0, packet, 4, uds.length);
        BYDAutoEventValue value = new BYDAutoEventValue(); value.bufferDataValue = packet;
        long began = SystemClock.elapsedRealtime();
        // Mark before Binder delivery: an exception may arrive after the request reached the OEM.
        if (request.equals("1003")) sessionSent = true;
        if (request.equals("1001")) exitAttempted = true;
        if (request.startsWith("2E")) attempted = true;
        int rc = (Integer) call(sendMethod, device, new int[]{0xAA00010A}, value);
        if (rc != 0) throw new IOException("OEM send rc=" + rc + " service=" + request.substring(0, 4));
        long until = began + 2500;
        int pending = 0;
        Set<String> pendingFrames = new HashSet<>();
        while (SystemClock.elapsedRealtime() < until) {
            if (callbackError != null) throw new IOException("RX callback error", callbackError);
            byte[] raw = frames.poll(Math.max(1, until - SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS);
            if (raw == null) break;
            JSONObject answer;
            try { answer = TpmsData.frame(request, raw); }
            catch (Throwable error) {
                if (received.contains(TpmsData.frameIdentity(raw))) continue;
                foreign = true;
                if (problem == Problem.NONE) problem = Problem.DIAGNOSTICS;
                throw error;
            }
            received.add(TpmsData.frameIdentity(raw));
            if (answer.getString("kind").equals("pending")) {
                if (pendingFrames.add(TpmsData.frameIdentity(raw))) {
                    if (++pending > 2) throw new IOException("Too many distinct pending responses");
                    until = SystemClock.elapsedRealtime() + 5000;
                }
                continue;
            }
            SystemClock.sleep(sessionSent && !sessionExited ? 60 : 400);
            drain();
            return answer;
        }
        throw new IOException("No matching response in OEM response window service=" + request.substring(0, 4));
    }
    private void drain() throws Exception {
        byte[] raw;
        while ((raw = frames.poll()) != null) {
            if (!received.contains(TpmsData.frameIdentity(raw))) {
                foreign = true;
                if (problem == Problem.NONE) problem = Problem.DIAGNOSTICS;
                throw new IOException("Unexpected diagnostic traffic");
            }
        }
    }
    private void guard(boolean stationary) throws Exception {
        String state = (String) call(Class.forName("android.os.SystemProperties").getMethod("get", String.class),
                null, "sys.diagmgrsrv.task_bk");
        if (!"r@-1_0&w@-1_0".equals(state)) {
            if (problem == Problem.NONE) problem = Problem.DIAGNOSTICS;
            throw new IOException("Diagnostic manager busy/unknown: " + state);
        }
        if (callbackError != null) throw new IOException("OEM listener failed", callbackError);
        if (stationary) {
            try {
                TpmsData.requireStationary(readInt(1001, 315621418, 5), readInt(1011, 555745336, 5),
                        speed(), readInt(1011, 555745336, 5));
            } catch (Exception error) {
                problem = Problem.STATIONARY;
                throw error;
            }
        }
    }
    private float speed() throws Exception {
        float value = Float.intBitsToFloat(readInt(1013, -1807745016, 7));
        if (!Float.isFinite(value) || value < 0 || value > 300) throw new IOException("Invalid live speed: " + value);
        return value;
    }
    private int readInt(int device, int fid, int transaction) throws Exception {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(autoservice.getInterfaceDescriptor());
            data.writeInt(device);
            data.writeInt(fid);
            if (!autoservice.transact(transaction, data, reply, 0) || reply.dataAvail() < 8)
                throw new IOException("Telemetry missing device=" + device + " fid=" + fid);
            int status = reply.readInt(), value = reply.readInt();
            if (status != 0) throw new IOException("Telemetry rc=" + status + " device=" + device + " fid=" + fid);
            return value;
        } finally { data.recycle(); reply.recycle(); }
    }
    private static Object call(Method method, Object target, Object... args) throws Exception {
        try { return method.invoke(target, args); }
        catch (InvocationTargetException error) {
            Throwable cause = error.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw error;
        }
    }
}
