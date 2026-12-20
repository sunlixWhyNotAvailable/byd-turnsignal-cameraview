package com.byd.extend;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntSupplier;

/** Persist the parking lock edge separately from playback and its per-cycle limits. */
final class AvasLockCycle {
    interface Log { void event(String kind, Object... fields); }
    private static final int LOCK = 1;
    private static final int UNLOCK = 2;

    private final File file;
    private final int ownerUid;
    private final Log log;
    private boolean powerKnown;
    private boolean awaitKnownOn;
    private int power = -1;
    private long cycle;
    private int consumed;
    private boolean lockedAfterOff;
    private Reservation lock;
    private Reservation unlock;
    private boolean tracking;
    private boolean dirty;

    AvasLockCycle(File file, int ownerUid, Log log) {
        this.file = file;
        this.ownerUid = ownerUid;
        this.log = log;
        try (DataInputStream in = new DataInputStream(Files.newInputStream(file.toPath()))) {
            int version = in.readInt();
            if (version != 1 && version != 2) throw new IOException("Unknown AVAS cycle format");
            if (in.readInt() != ownerUid) return;
            int last = in.readInt();
            long id = in.readLong();
            int used = in.readInt();
            int parkedLock = version == 1 ? used & LOCK : in.readUnsignedByte();
            if ((last != 0 && last != 1) || id < 0 || (used & ~(LOCK | UNLOCK)) != 0
                    || parkedLock > 1 || in.read() != -1) throw new IOException("Invalid AVAS cycle state");
            power = last;
            cycle = id;
            consumed = used;
            lockedAfterOff = parkedLock == 1;
            tracking = true;
        } catch (NoSuchFileException firstRun) {
            // No state yet. An initial OFF snapshot seeds a cycle without generating sound.
        } catch (IOException | SecurityException failure) {
            // An unreadable prior cycle is not evidence of a fresh installation.
            awaitKnownOn = true;
            tracking = true;
            reportFailure("load", failure);
        }
    }

    /** Also accepts silent recovery snapshots. Repeated OFF and transitions within 1..4 are inert. */
    synchronized void observe(int rawPower, boolean enabled) {
        int next = AvasEventPolicy.normalizedPower(rawPower);
        if (next == 1) awaitKnownOn = false;
        powerKnown = next >= 0 && !awaitKnownOn;
        if (!powerKnown) {
            // Keep the last valid power for cycle detection, but never start a lock on stale OFF.
            invalidate(lock, "power_unknown");
            return;
        }
        boolean startTracking = enabled && !tracking;
        if (power == next && !startTracking) return;
        tracking |= enabled;
        boolean begin = next == 0 && power != 0;
        power = next;
        if (begin) {
            cycle++;
            consumed = 0;
            lockedAfterOff = false;
            invalidate(unlock, "power_changed");
        }
        if (begin || next == 1) invalidate(lock, "power_changed");
        if (tracking) {
            save();
            if (begin) log.event("avas_cycle_started", "cycle", cycle);
        }
    }

    synchronized void parkedLock() {
        if (!powerKnown || power != 0 || lockedAfterOff) return;
        lockedAfterOff = true;
        if (tracking) save();
    }

    synchronized void configure(AvasConfig config) {
        AvasConfig.Profile closing = config.profile("lock");
        AvasConfig.Profile opening = config.profile("unlock");
        if (!closing.enabled || !closing.oncePerPowerCycle) invalidate(lock, "limit_disabled");
        if (!opening.enabled || !opening.oncePerPowerCycle) invalidate(unlock, "limit_disabled");
        if (powerKnown && !tracking && (closing.oncePerPowerCycle || opening.oncePerPowerCycle)) {
            tracking = true;
            save();
        }
    }

    private void invalidate(Reservation reservation, String reason) {
        if (reservation == null) return;
        reservation.cancelled.set(true);
        reservation.release(reason);
    }

    synchronized Reservation reserve(String profile) {
        int bit = bit(profile);
        String reason = blocked(bit);
        if (reason != null) {
            log.event("avas_cycle_skipped", "cycle", cycle, "profile", profile, "reason", reason);
            return null;
        }
        Reservation ticket = new Reservation(profile, bit);
        if (bit == LOCK) lock = ticket;
        else unlock = ticket;
        return ticket;
    }

    /** The power melody replaces this edge, even though no lock PCM will be submitted. */
    synchronized void powerPriority(AvasConfig.Profile profile, boolean ready, String reason) {
        if (!profile.enabled || !profile.oncePerPowerCycle || !ready) return;
        int bit = bit(profile.id);
        if (bit == UNLOCK && !lockedAfterOff) return;
        if (cycle == 0 || (bit == LOCK && (!powerKnown || power != 0)) || (consumed & bit) != 0) return;
        Reservation pending = pending(bit);
        if (pending != null) {
            pending.cancelled.set(true);
            clear(bit);
        }
        consume(profile.id, bit, reason);
    }

    private static int bit(String profile) {
        if ("lock".equals(profile)) return LOCK;
        if ("unlock".equals(profile)) return UNLOCK;
        throw new IllegalArgumentException("Invalid AVAS cycle profile: " + profile);
    }

    private String blocked(int bit) {
        if (cycle == 0) return "awaiting_power_off";
        if (bit == UNLOCK && !lockedAfterOff) return "awaiting_parked_lock";
        if (bit == LOCK && !powerKnown) return "power_unknown";
        if (bit == LOCK && power != 0) return "vehicle_on";
        if ((consumed & bit) != 0) return "already_used";
        return pending(bit) != null ? "queued" : null;
    }

    private Reservation pending(int bit) { return bit == LOCK ? lock : unlock; }

    private void clear(int bit) {
        if (bit == LOCK) lock = null;
        else unlock = null;
    }

    private void consume(String profile, int bit, String reason) {
        consumed |= bit;
        tracking = true;
        // Publish before returning to the player. A busy telemetry thread must not defer this write.
        save();
        log.event("avas_cycle_consumed", "cycle", cycle, "profile", profile, "reason", reason);
    }

    final class Reservation {
        final AtomicBoolean cancelled = new AtomicBoolean();
        private final String profile;
        private final int bit;
        private final long id = cycle;

        private Reservation(String profile, int bit) {
            this.profile = profile;
            this.bit = bit;
        }

        /** Order the first non-blocking PCM write against power changes, even inside a cue retry. */
        int writeFirstWav(IntSupplier write, int frameSize) {
            synchronized (AvasLockCycle.this) {
                if (pending(bit) != this || cancelled.get()) return 0;
                int count = write.getAsInt();
                if (count <= 0 || count % frameSize != 0) return count;
                clear(bit);
                consume(profile, bit, "wav_submitted");
                return count;
            }
        }

        void release(String reason) {
            synchronized (AvasLockCycle.this) {
                if (pending(bit) != this) return;
                clear(bit);
                log.event("avas_cycle_released", "cycle", id, "profile", profile, "reason", reason);
            }
        }
    }

    synchronized void flush() {
        if (dirty) save();
    }

    private void save() {
        File temp = new File(file.getPath() + ".tmp");
        try {
            Files.createDirectories(file.getParentFile().toPath());
            try (FileOutputStream bytes = new FileOutputStream(temp);
                    DataOutputStream out = new DataOutputStream(bytes)) {
                out.writeInt(2);
                out.writeInt(ownerUid);
                out.writeInt(power);
                out.writeLong(cycle);
                out.writeInt(consumed);
                out.writeBoolean(lockedAfterOff);
                out.flush();
                bytes.getFD().sync();
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            dirty = false;
        } catch (IOException | SecurityException failure) {
            dirty = true;
            reportFailure("save", failure);
        }
    }

    private void reportFailure(String operation, Throwable failure) {
        StringWriter trace = new StringWriter();
        failure.printStackTrace(new PrintWriter(trace));
        log.event("avas_cycle_storage_error", "operation", operation, "cycle", cycle,
                "error", trace.toString());
    }
}
