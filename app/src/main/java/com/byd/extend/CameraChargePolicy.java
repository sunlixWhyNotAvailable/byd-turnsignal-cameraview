package com.byd.extend;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.function.BiConsumer;
import org.json.JSONException;
import org.json.JSONObject;

/** Pure shared charge decision and durable low-cause latch used by the shell worker. */
public final class CameraChargePolicy {
    public static final int CAUSE_SOC = 1;
    public static final int CAUSE_VOLTAGE = 1 << 1;
    public static final int MISSING_SOC = 1;
    public static final int MISSING_VOLTAGE = 1 << 1;

    public static final int VOLTAGE_SOURCE_NONE = 0;
    public static final int VOLTAGE_SOURCE_BATTERY = 1;
    public static final int VOLTAGE_SOURCE_SUPPLY = 2;

    private static final String LATCH_FILE_NAME = "camera-charge.json";
    private static final int BOTH_CAUSES = CAUSE_SOC | CAUSE_VOLTAGE;

    private final File root;
    private final File latchFile;
    private final BiConsumer<String, IOException> persistenceEvents;
    private int socThresholdPercent;
    private boolean socEnabled = true;
    private int voltageSource = VOLTAGE_SOURCE_BATTERY;
    private boolean configured;
    private Integer socPercent;
    private String socOrigin = "unknown";
    private long socSampleElapsedMs = -1L;
    // Indexed by voltage source; index 0 (no source) is unused.
    private final int[] voltageThresholdTenths = new int[3];
    private final Float[] voltageVolts = new Float[3];
    private final String[] voltageOrigin = {"unknown", "unknown", "unknown"};
    private final long[] voltageSampleElapsedMs = {-1L, -1L, -1L};
    private int lowCauses;
    private boolean monitoring;
    private boolean latchPersistenceHealthy = true;
    private final int restoredLowCauses;
    private final IOException restoreFailure;
    private IOException writeFailure;
    private boolean pendingWrite;
    private long nextRetryNanos;
    private long writeAttempt;
    private long voltageRecoverySince = -1L;
    private long voltageRecoveryLastSample = -1L;

    public CameraChargePolicy(File root, int socThresholdPercent, int voltageThresholdTenths)
            throws IOException {
        this(root, socThresholdPercent, voltageThresholdTenths, null);
    }

    CameraChargePolicy(File root, int socThresholdPercent, int voltageThresholdTenths,
            BiConsumer<String, IOException> persistenceEvents) throws IOException {
        if (root == null || !CameraChargeSettings.isValidSocThreshold(socThresholdPercent)
                || voltageThresholdTenths < CameraChargeSettings.MIN_VOLTAGE_THRESHOLD_TENTHS
                || voltageThresholdTenths > CameraChargeSettings.MAX_VOLTAGE_THRESHOLD_TENTHS)
            throw new IllegalArgumentException("invalid camera charge policy configuration");
        this.root = root;
        this.latchFile = new File(root, LATCH_FILE_NAME);
        this.persistenceEvents = persistenceEvents;
        this.socThresholdPercent = socThresholdPercent;
        this.voltageThresholdTenths[VOLTAGE_SOURCE_BATTERY] = voltageThresholdTenths;
        this.voltageThresholdTenths[VOLTAGE_SOURCE_SUPPLY] = voltageThresholdTenths;
        IOException restoreError = null;
        try { lowCauses = readLatch(latchFile); }
        catch (IOException damaged) {
            lowCauses = BOTH_CAUSES;
            latchPersistenceHealthy = false;
            restoreError = damaged;
        }
        restoredLowCauses = lowCauses;
        restoreFailure = restoreError;
        if (restoreError != null && persistenceEvents != null)
            persistenceEvents.accept("latch_restore", restoreError);
    }

    public synchronized void setThresholds(int socThresholdPercent, int voltageThresholdTenths) {
        configure(socEnabled, socThresholdPercent, voltageSource, voltageThresholdTenths,
                this.voltageThresholdTenths[VOLTAGE_SOURCE_SUPPLY]);
    }

    /**
     * A disabled cutoff never blocks, so its latched cause clears. A later source switch re-evaluates
     * the newly selected value at once; the first configuration keeps a restored latch until recovery.
     */
    public synchronized void configure(boolean socEnabled, int socThresholdPercent, int voltageSource,
            int batteryThresholdTenths, int supplyThresholdTenths) {
        if (!CameraChargeSettings.isValidSocThreshold(socThresholdPercent)
                || !validVoltageThreshold(batteryThresholdTenths) || !validVoltageThreshold(supplyThresholdTenths)
                || voltageSource < VOLTAGE_SOURCE_NONE || voltageSource > VOLTAGE_SOURCE_SUPPLY)
            throw new IllegalArgumentException("invalid camera charge thresholds");
        int previousThreshold = selectedThreshold();
        int previousSocThreshold = this.socThresholdPercent;
        boolean sourceChanged = configured && this.voltageSource != voltageSource;
        boolean socEnabledNow = socEnabled && !this.socEnabled;
        configured = true;
        this.socThresholdPercent = socThresholdPercent;
        this.socEnabled = socEnabled;
        this.voltageSource = voltageSource;
        voltageThresholdTenths[VOLTAGE_SOURCE_BATTERY] = batteryThresholdTenths;
        voltageThresholdTenths[VOLTAGE_SOURCE_SUPPLY] = supplyThresholdTenths;
        if (sourceChanged || previousThreshold != selectedThreshold()) resetVoltageRecovery();
        if (!socEnabled) setCause(CAUSE_SOC, false);
        else if ((socEnabledNow || previousSocThreshold != socThresholdPercent) && socPercent != null)
            evaluateSoc(socPercent);
        if (voltageSource == VOLTAGE_SOURCE_NONE) setCause(CAUSE_VOLTAGE, false);
        else if (sourceChanged) {
            setCause(CAUSE_VOLTAGE, false);
            Float current = voltageVolts[voltageSource];
            if (current != null) evaluateVoltage(current, voltageSampleElapsedMs[voltageSource]);
        } else if (previousThreshold != selectedThreshold() && voltageVolts[voltageSource] != null) {
            // A new low limit applies now; a cached safe value cannot start the fresh recovery window.
            evaluateVoltage(voltageVolts[voltageSource], -1L);
        }
    }

    public synchronized void setMonitoring(boolean enabled) {
        monitoring = enabled;
        if (!enabled) {
            resetVoltageRecovery();
            socPercent = null;
            voltageVolts[VOLTAGE_SOURCE_BATTERY] = null;
            voltageVolts[VOLTAGE_SOURCE_SUPPLY] = null;
        }
    }

    /** A read failure or OEM service code marks SOC unavailable without clearing its latch. */
    public synchronized State updateSoc(Integer value) {
        return updateSoc(value, "unknown", -1L);
    }

    synchronized State updateSoc(Integer value, String origin, long sampleElapsedMs) {
        socOrigin = validOrigin(origin);
        socSampleElapsedMs = sampleElapsedMs >= 0L ? sampleElapsedMs : -1L;
        if (value == null || isServiceSoc(value)) {
            socPercent = null;
            return state();
        }
        socPercent = value;
        long before = writeAttempt;
        if (socEnabled) evaluateSoc(value);
        retryPending(before);
        return state();
    }

    private void evaluateSoc(int value) {
        setCause(CAUSE_SOC, value <= socThresholdPercent);
    }

    /** Updates the 12V battery field (OTA_BATTERY_VOLTAGE). */
    public synchronized State updateVoltage(Float value) {
        return updateVoltage(value, "unknown", System.nanoTime() / 1_000_000L);
    }

    synchronized State updateVoltage(Float value, String origin, long sampleElapsedMs) {
        return updateVoltage(VOLTAGE_SOURCE_BATTERY, value, origin, sampleElapsedMs);
    }

    /** Updates the 12V supply field (OTA_BATTERY_POWER_VOLTAGE). */
    synchronized State updateSupplyVoltage(Float value, String origin, long sampleElapsedMs) {
        return updateVoltage(VOLTAGE_SOURCE_SUPPLY, value, origin, sampleElapsedMs);
    }

    /** Every reading except a read failure or OEM service code is valid; the user picks the field. */
    private State updateVoltage(int source, Float value, String origin, long sampleElapsedMs) {
        voltageOrigin[source] = validOrigin(origin);
        voltageSampleElapsedMs[source] = sampleElapsedMs >= 0L ? sampleElapsedMs : -1L;
        if (value == null || isServiceVoltage(value)) {
            voltageVolts[source] = null;
            if (source == voltageSource) resetVoltageRecovery();
            return state();
        }
        voltageVolts[source] = value;
        long before = writeAttempt;
        if (source == voltageSource) evaluateVoltage(value, voltageSampleElapsedMs[source]);
        retryPending(before);
        return state();
    }

    private void evaluateVoltage(float value, long sampleElapsedMs) {
        int threshold = selectedThreshold();
        if (value * 10.0f <= threshold) {
            resetVoltageRecovery();
            setCause(CAUSE_VOLTAGE, true);
        } else if ((lowCauses & CAUSE_VOLTAGE) != 0) {
            if (value * 10.0f < threshold + 2 || sampleElapsedMs < 0L) {
                resetVoltageRecovery();
            } else {
                // Two fresh samples span the recovery window; a missed pair of GETs breaks it.
                if (voltageRecoverySince < 0L || sampleElapsedMs < voltageRecoveryLastSample
                        || sampleElapsedMs - voltageRecoveryLastSample > 10_000L)
                    voltageRecoverySince = sampleElapsedMs;
                voltageRecoveryLastSample = sampleElapsedMs;
                if (sampleElapsedMs - voltageRecoverySince >= 5_000L) {
                    setCause(CAUSE_VOLTAGE, false);
                    resetVoltageRecovery();
                }
            }
        }
    }

    /** BYD int service codes: FAILED..permission-deny, UNKNOWN_ERROR, STATUS_UNAVAILABLE, HAL not-received. */
    static boolean isServiceSoc(int value) {
        return value >= -2147482648 && value <= -2147482644 || value == Integer.MIN_VALUE
                || value == -10011 || value == 65535;
    }

    /** As floats all BYD -2147482648..-2147482644 codes collapse near -2.147E9; no real reading is that low. */
    static boolean isServiceVoltage(float value) {
        return !Float.isFinite(value) || value <= -2.0e9f || value == -10011.0f || value == 65535.0f;
    }

    private int selectedThreshold() {
        return voltageSource == VOLTAGE_SOURCE_NONE ? -1 : voltageThresholdTenths[voltageSource];
    }

    private static boolean validVoltageThreshold(int tenths) {
        return tenths >= CameraChargeSettings.MIN_VOLTAGE_THRESHOLD_TENTHS
                && tenths <= CameraChargeSettings.MAX_VOLTAGE_THRESHOLD_TENTHS;
    }

    private void resetVoltageRecovery() {
        voltageRecoverySince = voltageRecoveryLastSample = -1L;
    }

    public synchronized State markUnavailable(int missingMask) {
        if ((missingMask & MISSING_SOC) != 0) socPercent = null;
        if ((missingMask & MISSING_VOLTAGE) != 0) {
            voltageVolts[VOLTAGE_SOURCE_BATTERY] = null;
            voltageVolts[VOLTAGE_SOURCE_SUPPLY] = null;
            resetVoltageRecovery();
        }
        return state();
    }

    public synchronized State snapshot() { return state(); }

    int restoredLowCauses() { return restoredLowCauses; }
    IOException restoreFailure() { return restoreFailure; }
    synchronized IOException writeFailure() { return writeFailure; }

    private State state() {
        // Only enabled cutoffs count as missing: a disabled metric is shown, never warned about.
        boolean selected = voltageSource != VOLTAGE_SOURCE_NONE;
        int missing = (socEnabled && socPercent == null ? MISSING_SOC : 0)
                | (selected && voltageVolts[voltageSource] == null ? MISSING_VOLTAGE : 0);
        return new State(socPercent, voltageVolts[VOLTAGE_SOURCE_BATTERY], voltageVolts[VOLTAGE_SOURCE_SUPPLY],
                socEnabled, voltageSource, missing, lowCauses, monitoring,
                latchPersistenceHealthy, socThresholdPercent, selectedThreshold(),
                socOrigin, selected ? voltageOrigin[voltageSource] : "unknown", socSampleElapsedMs,
                selected ? voltageSampleElapsedMs[voltageSource] : -1L);
    }

    private static String validOrigin(String origin) {
        return "callback".equals(origin) || "get".equals(origin) ? origin : "unknown";
    }

    private void setCause(int cause, boolean low) {
        int next = low ? lowCauses | cause : lowCauses & ~cause;
        if (next == lowCauses) return;
        lowCauses = next;
        persistCauses(false);
    }

    private void retryPending(long before) {
        if (pendingWrite && before == writeAttempt
                && (nextRetryNanos == 0 || System.nanoTime() - nextRetryNanos >= 0)) persistCauses(true);
    }

    private void persistCauses(boolean retry) {
        writeAttempt++;
        try {
            writeLatch(latchFile, lowCauses);
            pendingWrite = false;
            nextRetryNanos = 0;
            latchPersistenceHealthy = true;
            writeFailure = null;
            if (persistenceEvents != null) persistenceEvents.accept("latch_write", null);
        } catch (IOException failure) {
            latchPersistenceHealthy = false;
            writeFailure = failure;
            pendingWrite = true;
            nextRetryNanos = retry ? System.nanoTime() + 5_000_000_000L : 0;
            // Keep a confirmed low latched in memory; never roll it back to an allow state.
            if (persistenceEvents != null) persistenceEvents.accept("latch_write", failure);
        }
    }

    private static int readLatch(File file) throws IOException {
        if (!file.exists()) return 0;
        if (file.length() < 1 || file.length() > 128)
            throw new IOException("camera charge latch size is invalid");
        try {
            JSONObject envelope = new JSONObject(new String(
                    Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            int causes = envelope.getInt("low_causes");
            if (envelope.getInt("version") != 1 || (causes & ~BOTH_CAUSES) != 0)
                throw new IOException("camera charge latch fields are invalid");
            return causes;
        } catch (JSONException | RuntimeException malformed) {
            throw new IOException("camera charge latch is malformed", malformed);
        }
    }

    private void writeLatch(File file, int causes) throws IOException {
        if (!root.isDirectory() && !root.mkdirs() && !root.isDirectory())
            throw new IOException("camera charge state directory unavailable");
        File temp = new File(root, LATCH_FILE_NAME + ".tmp");
        final byte[] bytes;
        try {
            bytes = new JSONObject().put("version", 1).put("low_causes", causes)
                    .toString().getBytes(StandardCharsets.UTF_8);
        } catch (JSONException impossible) {
            throw new IOException("could not serialize camera charge latch", impossible);
        }
        try (FileOutputStream output = new FileOutputStream(temp)) {
            output.write(bytes);
            output.flush();
            output.getFD().sync();
        }
        try {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException failure) {
            temp.delete();
            throw new IOException("could not atomically save camera charge latch", failure);
        }
    }

    public static final class State {
        private final Integer socPercent;
        private final Float batteryVolts;
        private final Float supplyVolts;
        private final boolean socEnabled;
        private final int voltageSource;
        private final int missingMetrics;
        private final int lowCauses;
        private final boolean monitoring;
        private final boolean latchPersistenceHealthy;
        private final int socThresholdPercent;
        private final int voltageThresholdTenths;
        private final String socOrigin;
        private final String voltageOrigin;
        private final long socSampleElapsedMs;
        private final long voltageSampleElapsedMs;

        /** Placeholder states: SOC cutoff on, 12V battery field selected. */
        State(Integer socPercent, Float voltageVolts, int missingMetrics,
                int lowCauses, boolean monitoring, boolean latchPersistenceHealthy) {
            this(socPercent, voltageVolts, null, true, VOLTAGE_SOURCE_BATTERY, missingMetrics, lowCauses,
                    monitoring, latchPersistenceHealthy);
        }

        State(Integer socPercent, Float batteryVolts, Float supplyVolts, boolean socEnabled,
                int voltageSource, int missingMetrics, int lowCauses, boolean monitoring,
                boolean latchPersistenceHealthy) {
            this(socPercent, batteryVolts, supplyVolts, socEnabled, voltageSource, missingMetrics, lowCauses,
                    monitoring, latchPersistenceHealthy, -1, -1, "unknown", "unknown", -1L, -1L);
        }

        State(Integer socPercent, Float batteryVolts, Float supplyVolts, boolean socEnabled,
                int voltageSource, int missingMetrics,
                int lowCauses, boolean monitoring, boolean latchPersistenceHealthy,
                int socThresholdPercent, int voltageThresholdTenths, String socOrigin,
                String voltageOrigin, long socSampleElapsedMs, long voltageSampleElapsedMs) {
            this.socPercent = socPercent;
            this.batteryVolts = batteryVolts;
            this.supplyVolts = supplyVolts;
            this.socEnabled = socEnabled;
            this.voltageSource = voltageSource;
            this.missingMetrics = missingMetrics;
            this.lowCauses = lowCauses;
            this.monitoring = monitoring;
            this.latchPersistenceHealthy = latchPersistenceHealthy;
            this.socThresholdPercent = socThresholdPercent;
            this.voltageThresholdTenths = voltageThresholdTenths;
            this.socOrigin = validOrigin(socOrigin);
            this.voltageOrigin = validOrigin(voltageOrigin);
            this.socSampleElapsedMs = socSampleElapsedMs >= 0L ? socSampleElapsedMs : -1L;
            this.voltageSampleElapsedMs = voltageSampleElapsedMs >= 0L ? voltageSampleElapsedMs : -1L;
        }

        public Integer socPercent() { return socPercent; }
        /** The selected 12V field's reading; null when no field is selected or it is unavailable. */
        public Float voltageVolts() {
            return voltageSource == VOLTAGE_SOURCE_BATTERY ? batteryVolts
                    : voltageSource == VOLTAGE_SOURCE_SUPPLY ? supplyVolts : null;
        }
        public Float batteryVolts() { return batteryVolts; }
        public Float supplyVolts() { return supplyVolts; }
        public boolean isSocEnabled() { return socEnabled; }
        public int voltageSource() { return voltageSource; }
        public int missingMetrics() { return missingMetrics; }
        public boolean isSocUnavailable() { return (missingMetrics & MISSING_SOC) != 0; }
        public boolean isVoltageUnavailable() { return (missingMetrics & MISSING_VOLTAGE) != 0; }
        public int lowCauses() { return lowCauses; }
        public int socThresholdPercent() { return socThresholdPercent; }
        public int voltageThresholdTenths() { return voltageThresholdTenths; }
        public String socOrigin() { return socOrigin; }
        public String voltageOrigin() { return voltageOrigin; }
        public long socSampleElapsedMs() { return socSampleElapsedMs; }
        public long voltageSampleElapsedMs() { return voltageSampleElapsedMs; }
        public boolean isBlocked() { return lowCauses != 0; }
        public boolean isMonitoring() { return monitoring; }
        public boolean isLatchPersistenceHealthy() { return latchPersistenceHealthy; }
        public boolean shouldWarnUnavailable() { return monitoring && missingMetrics != 0; }

        /** A safe voltage sample still needs the existing recovery window before a check may proceed. */
        public boolean isVoltageRecoveryPending() {
            Float voltage = voltageVolts();
            return monitoring && lowCauses == CAUSE_VOLTAGE && voltage != null
                    && voltageSampleElapsedMs >= 0L && voltageThresholdTenths >= 0
                    && voltage * 10.0f >= voltageThresholdTenths + 2;
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof State)) return false;
            State state = (State) other;
            return equal(socPercent, state.socPercent) && equal(batteryVolts, state.batteryVolts)
                    && equal(supplyVolts, state.supplyVolts) && socEnabled == state.socEnabled
                    && voltageSource == state.voltageSource
                    && missingMetrics == state.missingMetrics && lowCauses == state.lowCauses
                    && monitoring == state.monitoring
                    && latchPersistenceHealthy == state.latchPersistenceHealthy;
        }

        @Override public int hashCode() {
            int result = socPercent == null ? 0 : socPercent.hashCode();
            result = 31 * result + (batteryVolts == null ? 0 : Float.floatToIntBits(batteryVolts));
            result = 31 * result + (supplyVolts == null ? 0 : Float.floatToIntBits(supplyVolts));
            result = 31 * result + (socEnabled ? 1 : 0) + 2 * voltageSource;
            result = 31 * result + missingMetrics;
            result = 31 * result + lowCauses;
            result = 31 * result + (monitoring ? 1 : 0);
            return 31 * result + (latchPersistenceHealthy ? 1 : 0);
        }

        private static boolean equal(Object first, Object second) {
            return first == null ? second == null : first.equals(second);
        }
    }
}
