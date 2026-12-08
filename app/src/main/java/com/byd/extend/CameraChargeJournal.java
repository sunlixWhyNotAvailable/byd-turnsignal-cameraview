package com.byd.extend;

import java.util.function.BiConsumer;

/** Decision summaries omit sample-only changes; initial reads are always retained. */
final class CameraChargeJournal {
    private final CameraChargePolicy policy;
    private final BiConsumer<String, Object[]> events;
    private CameraChargePolicy.State previous;

    CameraChargeJournal(CameraChargePolicy policy, BiConsumer<String, Object[]> events) {
        this.policy = policy;
        this.events = events;
    }

    void snapshot(CameraChargePolicy.State state, boolean initial, long now) {
        CameraChargePolicy.State before = previous;
        previous = state;
        if (!initial && before != null && before.lowCauses() == state.lowCauses()
                && before.missingMetrics() == state.missingMetrics()
                && before.isMonitoring() == state.isMonitoring()
                && before.isLatchPersistenceHealthy() == state.isLatchPersistenceHealthy()
                && before.socThresholdPercent() == state.socThresholdPercent()
                && before.voltageThresholdTenths() == state.voltageThresholdTenths()
                && before.isVoltageRecoveryPending() == state.isVoltageRecoveryPending()
                && before.isSocEnabled() == state.isSocEnabled()
                && before.voltageSource() == state.voltageSource()) return;
        events.accept("camera_charge_snapshot", new Object[]{
                "phase", initial ? "initial_read" : "state_changed",
                "monitoring", state.isMonitoring(), "blocked", state.isBlocked(),
                "low_causes", state.lowCauses(), "missing_metrics", state.missingMetrics(),
                "restored_low_causes", policy.restoredLowCauses(),
                "restore_failed", policy.restoreFailure() != null,
                "latch_persistence_healthy", state.isLatchPersistenceHealthy(),
                "voltage_recovery_pending", state.isVoltageRecoveryPending(),
                "soc_enabled", state.isSocEnabled(),
                "soc_percent", state.socPercent() == null ? "unknown" : state.socPercent(),
                "soc_threshold_percent", state.socThresholdPercent(),
                "soc_origin", state.socOrigin(), "soc_age_ms", sampleAge(state.socSampleElapsedMs(), now),
                "voltage_source", voltageSourceName(state.voltageSource()),
                "voltage_device", CameraChargeTelemetry.Owner.VOLTAGE_DEVICE,
                "battery_voltage_fid", CameraChargeTelemetry.Owner.VOLTAGE_FID,
                "battery_voltage_volts", volts(state.batteryVolts()),
                "supply_voltage_fid", CameraChargeTelemetry.Owner.SUPPLY_VOLTAGE_FID,
                "supply_voltage_volts", volts(state.supplyVolts()),
                "voltage_volts", volts(state.voltageVolts()),
                "voltage_threshold_tenths", state.voltageThresholdTenths(),
                "voltage_origin", state.voltageOrigin(),
                "voltage_age_ms", sampleAge(state.voltageSampleElapsedMs(), now)});
    }

    static String voltageSourceName(int source) {
        return source == CameraChargePolicy.VOLTAGE_SOURCE_BATTERY ? "battery"
                : source == CameraChargePolicy.VOLTAGE_SOURCE_SUPPLY ? "supply" : "none";
    }

    private static Object volts(Float value) { return value == null ? "unknown" : value; }

    private static Object sampleAge(long sampledAt, long now) {
        return sampledAt < 0L || sampledAt > now ? "unknown" : now - sampledAt;
    }
}
