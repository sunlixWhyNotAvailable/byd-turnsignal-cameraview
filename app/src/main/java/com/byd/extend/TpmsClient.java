package com.byd.extend;

import android.os.IBinder;
import android.os.Parcel;
import java.io.IOException;
import java.util.List;
import java.util.UUID;

import static com.byd.extend.TurnSignalShellProtocol.*;

/** Short, app-only Binder calls. OEM work never runs on a Binder thread. */
public final class TpmsClient {
    public enum Phase { READING, CHECKING, WRITING, VERIFYING, DONE, BUSY }
    public enum Problem { NONE, UNSUPPORTED, STATIONARY, TELEMETRY_UNAVAILABLE, CHANGED, COOLDOWN, DIAGNOSTICS,
        READ_FAILED, WRITE_FAILED, UNCONFIRMED, CLEANUP, INTERRUPTED }

    public static final class Result {
        public final Phase phase;
        public final Problem problem;
        public final String block;
        public final List<String> ids;
        public final int slot;
        public final boolean writeAttempted;

        Result(Phase phase, Problem problem, String block, List<String> ids, int slot, boolean writeAttempted) {
            this.phase = phase;
            this.problem = problem;
            this.block = block;
            this.ids = ids;
            this.slot = slot;
            this.writeAttempted = writeAttempted;
        }

        static Result progress(Phase phase, int slot) {
            return new Result(phase, Problem.NONE, "", java.util.Collections.emptyList(), slot, false);
        }

        void send(Parcel reply) {
            reply.writeNoException();
            reply.writeString(phase.name());
            reply.writeString(problem.name());
            reply.writeString(block);
            reply.writeStringList(ids);
            reply.writeInt(slot);
            reply.writeInt(writeAttempted ? 1 : 0);
        }
    }

    static final class Plan {
        final String block;
        final List<String> expected, target, interruptedTarget;

        Plan(String block, List<String> expected, List<String> target, List<String> interruptedTarget) {
            if (!TpmsData.supportedIdentity(block)) throw new IllegalArgumentException("Unsupported TPMS ECU");
            this.block = block;
            this.expected = TpmsData.positions(expected, interruptedTarget != null);
            this.target = TpmsData.positions(target, false);
            this.interruptedTarget = interruptedTarget == null ? null : TpmsData.positions(interruptedTarget, false);
            TpmsData.validatePlan(block, this.expected, block, this.expected, this.target, this.interruptedTarget);
        }

        static Plan read(Parcel data, boolean restore) {
            String block = data.readString();
            List<String> before = data.createStringArrayList();
            List<String> target = data.createStringArrayList();
            List<String> interrupted = data.createStringArrayList();
            if (before == null || target == null || (!restore && interrupted != null))
                throw new IllegalArgumentException("Invalid TPMS plan");
            return new Plan(block, before, target, interrupted);
        }
    }

    private final IBinder binder;
    public final String reference = UUID.randomUUID().toString();

    public TpmsClient(android.content.Context context) throws Exception {
        TurnSignalController.Ping ping = TurnSignalController.probeGuard();
        if (!ping.healthy()) throw new IOException("TPMS helper: " + ping.error);
        if (!CameraViewingShellProtocol.currentApkIdentity(context).equals(ping.apkIdentity))
            throw new IOException("TPMS helper APK changed");
        binder = ping.binder;
    }

    private TpmsClient(IBinder binder) { this.binder = binder; }

    static boolean busy(IBinder binder) throws Exception {
        // A new reference can only observe BUSY or an unknown, completed request.
        return new TpmsClient(binder).status().phase != Phase.DONE;
    }

    public Result read() throws Exception { return call(TX_TPMS_READ, null); }
    public Result checkVehicle() throws Exception { return call(TX_TPMS_CHECK_VEHICLE, null); }
    public Result status() throws Exception { return call(TX_TPMS_STATUS, null); }

    public Result write(String block, List<String> before, List<String> target) throws Exception {
        return call(TX_TPMS_WRITE, new Plan(block, before, target, null));
    }

    public Result restore(String block, List<String> before, List<String> target,
                          List<String> interruptedTarget) throws Exception {
        return call(TX_TPMS_RESTORE, new Plan(block, before, target, interruptedTarget));
    }

    private Result call(int code, Plan plan) throws Exception {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeString(reference);
            if (plan != null) {
                data.writeString(plan.block);
                data.writeStringList(plan.expected);
                data.writeStringList(plan.target);
                data.writeStringList(plan.interruptedTarget);
            }
            if (!binder.transact(code, data, reply, 0)) throw new IOException("TPMS transaction rejected: " + code);
            reply.readException();
            return new Result(Phase.valueOf(reply.readString()), Problem.valueOf(reply.readString()),
                    reply.readString(), reply.createStringArrayList(), reply.readInt(), reply.readInt() != 0);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }
}
