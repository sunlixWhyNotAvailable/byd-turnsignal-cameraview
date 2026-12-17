package com.byd.extend;

import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;
import java.io.IOException;
import static com.byd.extend.TpmsClient.Problem;

/** Fixed, read-only vehicle checks on the shell worker. Never retries diagnostic commands. */
final class TpmsTelemetry {
    private TpmsTelemetry() {}

    static Problem check(TpmsHost.LogEvent log, String ref, String step) throws InterruptedException {
        Exception first = null;
        for (int attempt = 1; ; attempt++) {
            String violation;
            try {
                violation = readConditions();
            } catch (Exception failure) {
                if (first == null) first = failure;
                else if (failure != first) first.addSuppressed(failure);
                if (attempt == 3) {
                    TpmsHost.report(log, ref, step + " telemetry attempts=3 result=TELEMETRY_UNAVAILABLE", first);
                    return Problem.TELEMETRY_UNAVAILABLE;
                }
                try {
                    Thread.sleep(150);
                } catch (InterruptedException cancelled) {
                    cancelled.addSuppressed(first);
                    throw cancelled;
                }
                continue;
            }
            Problem result = violation == null ? Problem.NONE : Problem.STATIONARY;
            if (violation != null && !"preflight".equals(step))
                log.emit("tpms_write_blocked", "reference", ref, "operation", step, "reason", violation);
            if (first != null) {
                TpmsHost.report(log, ref, step + " telemetry attempts=" + attempt + " result=" + result, first);
            }
            return result;
        }
    }

    private static String readConditions() throws Exception { return readConditions(false); }

    static String readConditions(boolean requireOn) throws Exception {
        long started = SystemClock.elapsedRealtime();
        IBinder service = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "autoservice");
        if (service == null) throw new IOException("TPMS autoservice unavailable");
        // Short-circuit a known violation, even if a subsequent read would fail.
        int power = readInt(service, 1001, 315621418, 5);
        if (!powered(power)) return "power=" + power;
        if (requireOn && power != AvasEngineSessionPolicy.POWER_ON && power != AvasEngineSessionPolicy.POWER_OK)
            return "power=" + power;
        int gear = readInt(service, 1011, 555745336, 5);
        if (!parked(gear)) return "gear=" + gear;
        float speed = Float.intBitsToFloat(readInt(service, 1013, -1807745016, 7));
        if (!stopped(speed)) return "speed=" + speed;
        int confirmedGear = readInt(service, 1011, 555745336, 5);
        if (!parked(confirmedGear)) return "secondGear=" + confirmedGear;
        long elapsed = SystemClock.elapsedRealtime() - started;
        if (elapsed > 500) throw new IOException("Stale TPMS telemetry sample ms=" + elapsed);
        return null;
    }

    static boolean powered(int value) throws IOException {
        if (value < 0 || value > 4) throw new IOException("Invalid vehicle power: " + value);
        return value != 0;
    }

    static boolean parked(int value) throws IOException {
        if (!ReverseGearSessionPolicy.isValidRaw(value)) throw new IOException("Invalid gear: " + value);
        return value == ReverseGearSessionPolicy.RAW_PARK;
    }

    static boolean stopped(float value) throws IOException {
        if (!Float.isFinite(value) || value < 0 || value > 300) throw new IOException("Invalid live speed: " + value);
        return value == 0f;
    }

    private static int readInt(IBinder service, int device, int fid, int transaction) throws IOException {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(service.getInterfaceDescriptor());
            data.writeInt(device);
            data.writeInt(fid);
            if (!service.transact(transaction, data, reply, 0)) throw new IOException("Telemetry transaction rejected");
            if (reply.dataAvail() < 4) throw new IOException("Missing telemetry status, bytes=" + reply.dataAvail());
            int status = reply.readInt();
            if (status != 0) throw new IOException("Telemetry rc=" + status);
            if (reply.dataAvail() < 4) throw new IOException("Missing telemetry value, bytes=" + reply.dataAvail());
            return reply.readInt();
        } catch (Exception failure) {
            throw new IOException("TPMS telemetry device=" + device + " fid=" + fid + " tx=" + transaction, failure);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }
}
