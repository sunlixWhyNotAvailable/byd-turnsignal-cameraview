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
                && before.isVoltageRecoveryPending() == state.isVoltageRecoveryPending()) return;
        events.accept("camera_charge_snapshot", new Object[]{
                "phase", initial ? "initial_read" : "state_changed",
                "monitoring", state.isMonitoring(), "blocked", state.isBlocked(),
                "low_causes", state.lowCauses(), "missing_metrics", state.missingMetrics(),
                "restored_low_causes", policy.restoredLowCauses(),
                "restore_failed", policy.restoreFailure() != null,
                "latch_persistence_healthy", state.isLatchPersistenceHealthy(),
                "voltage_recovery_pending", state.isVoltageRecoveryPending(),
                "soc_percent", state.socPercent() == null ? "unknown" : state.socPercent(),
                "soc_threshold_percent", state.socThresholdPercent(),
                "soc_origin", state.socOrigin(), "soc_age_ms", sampleAge(state.socSampleElapsedMs(), now),
                "voltage_volts", state.voltageVolts() == null ? "unknown" : state.voltageVolts(),
                "voltage_threshold_tenths", state.voltageThresholdTenths(),
                "voltage_origin", state.voltageOrigin(),
                "voltage_age_ms", sampleAge(state.voltageSampleElapsedMs(), now)});
    }

    private static Object sampleAge(long sampledAt, long now) {
        return sampledAt < 0L || sampledAt > now ? "unknown" : now - sampledAt;
    }
}
