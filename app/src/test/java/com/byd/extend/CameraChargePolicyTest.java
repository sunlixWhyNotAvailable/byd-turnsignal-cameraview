package com.byd.extend;

import org.junit.Test;

import java.io.File;
import java.nio.file.Files;

import static org.junit.Assert.*;

public class CameraChargePolicyTest {
    @Test public void unavailableIsNotZeroAndWarnsIndependentlyOfALowLatch()
            throws Exception {
        CameraChargePolicy policy = newPolicy();
        policy.setMonitoring(true);
        CameraChargePolicy.State missing = policy.markUnavailable(
                CameraChargePolicy.MISSING_SOC | CameraChargePolicy.MISSING_VOLTAGE);
        assertNull(missing.socPercent());
        assertNull(missing.voltageVolts());
        assertFalse(missing.isBlocked());
        assertTrue(missing.shouldWarnUnavailable());

        CameraChargePolicy.State serviceVoltage = policy.updateVoltage(-2.1474826E9f);
        assertNull(serviceVoltage.voltageVolts());
        assertFalse(serviceVoltage.isBlocked());
        assertTrue(serviceVoltage.isVoltageUnavailable());

        CameraChargePolicy.State validLowSoc = policy.updateSoc(0);
        assertTrue(validLowSoc.isBlocked());
        assertEquals(CameraChargePolicy.CAUSE_SOC, validLowSoc.lowCauses());
        assertTrue(validLowSoc.shouldWarnUnavailable());
    }

    @Test public void onlyServiceCodesAreUnavailableAndAnyOtherNumberIsAReading() throws Exception {
        CameraChargePolicy policy = newPolicy();
        policy.setMonitoring(true);
        for (int code : new int[] {-2147482648, -2147482647, -2147482646, -2147482645, -2147482644,
                Integer.MIN_VALUE, -10011, 65535}) {
            assertTrue(Integer.toString(code), policy.updateSoc(code).isSocUnavailable());
        }
        for (float code : new float[] {Float.NaN, Float.POSITIVE_INFINITY, -2.1474826E9f, -10011f, 65535f}) {
            assertTrue(Float.toString(code), policy.updateVoltage(code).isVoltageUnavailable());
        }
        CameraChargePolicy.State highSoc = policy.updateSoc(250);
        assertEquals(Integer.valueOf(250), highSoc.socPercent());
        assertFalse(highSoc.isBlocked());
        CameraChargePolicy.State zeroVoltage = policy.updateVoltage(0.0f);
        assertEquals(0.0f, zeroVoltage.voltageVolts(), 0.0f);
        assertEquals(CameraChargePolicy.CAUSE_VOLTAGE, zeroVoltage.lowCauses());
        assertFalse(zeroVoltage.shouldWarnUnavailable());
    }

    @Test public void disabledCutoffsKeepReadingButNeverBlockAndClearTheirLatch() throws Exception {
        CameraChargePolicy policy = newPolicy();
        policy.setMonitoring(true);
        policy.updateSoc(10);
        policy.updateVoltage(8.0f, "get", 1_000L);
        assertEquals(3, policy.snapshot().lowCauses());

        policy.configure(false, 20, CameraChargePolicy.VOLTAGE_SOURCE_NONE, 124, 124);
        CameraChargePolicy.State off = policy.updateSoc(5);
        assertEquals(0, off.lowCauses());
        assertEquals(Integer.valueOf(5), off.socPercent());
        assertEquals(8.0f, off.batteryVolts(), 0.0f);
        assertNull(off.voltageVolts());
        assertEquals(0, policy.updateSoc(null).missingMetrics());
        assertFalse(policy.snapshot().shouldWarnUnavailable());

        policy.updateSoc(5);
        policy.configure(true, 20, CameraChargePolicy.VOLTAGE_SOURCE_NONE, 124, 124);
        assertEquals(CameraChargePolicy.CAUSE_SOC, policy.snapshot().lowCauses());
    }

    @Test public void selectedSupplySourceUsesItsOwnThresholdAndSwitchReevaluatesAtOnce() throws Exception {
        CameraChargePolicy policy = newPolicy();
        policy.setMonitoring(true);
        policy.configure(true, 20, CameraChargePolicy.VOLTAGE_SOURCE_BATTERY, 124, 130);
        policy.updateSoc(80);
        policy.updateVoltage(8.0f, "get", 1_000L);
        policy.updateSupplyVoltage(13.7f, "callback", 1_500L);
        assertEquals(CameraChargePolicy.CAUSE_VOLTAGE, policy.snapshot().lowCauses());

        policy.configure(true, 20, CameraChargePolicy.VOLTAGE_SOURCE_SUPPLY, 124, 130);
        CameraChargePolicy.State supply = policy.snapshot();
        assertEquals(0, supply.lowCauses());
        assertEquals(13.7f, supply.voltageVolts(), 0.0001f);
        assertEquals(8.0f, supply.batteryVolts(), 0.0f);
        assertEquals(130, supply.voltageThresholdTenths());
        assertEquals("callback", supply.voltageOrigin());
        assertTrue(policy.updateSupplyVoltage(13.0f, "get", 2_000L).isBlocked());
        // The unselected field never drives recovery.
        policy.updateVoltage(14.0f, "get", 3_000L);
        assertTrue(policy.updateVoltage(14.0f, "get", 9_000L).isBlocked());
    }

    @Test public void lowUnknownSafeClearsOnlyItsOwnCauseAndLatchSurvivesPolicyReopen()
            throws Exception {
        File root = Files.createTempDirectory("camera-charge-latch-").toFile();
        CameraChargePolicy policy = new CameraChargePolicy(root, 20, 124);
        policy.setMonitoring(true);
        assertTrue(policy.updateSoc(20).isBlocked());
        assertEquals(CameraChargePolicy.CAUSE_SOC, policy.snapshot().lowCauses());
        assertTrue(policy.updateVoltage(12.4f).isBlocked());
        assertEquals(CameraChargePolicy.CAUSE_SOC | CameraChargePolicy.CAUSE_VOLTAGE,
                policy.snapshot().lowCauses());

        CameraChargePolicy reopened = new CameraChargePolicy(root, 20, 124);
        reopened.setMonitoring(true);
        CameraChargePolicy.State unknown = reopened.markUnavailable(
                CameraChargePolicy.MISSING_SOC | CameraChargePolicy.MISSING_VOLTAGE);
        assertTrue(unknown.isBlocked());
        assertTrue(unknown.shouldWarnUnavailable());
        assertEquals(CameraChargePolicy.CAUSE_SOC | CameraChargePolicy.CAUSE_VOLTAGE,
                unknown.lowCauses());

        assertEquals(CameraChargePolicy.CAUSE_VOLTAGE,
                reopened.updateSoc(21).lowCauses());
        assertTrue(reopened.snapshot().isBlocked());
        assertTrue(reopened.updateVoltage(12.5f, "get", 1_000L).isBlocked());
        assertTrue(reopened.updateVoltage(12.6f, "get", 2_000L).isBlocked());
        assertEquals(0, reopened.updateVoltage(12.6f, "get", 7_000L).lowCauses());
        assertFalse(reopened.snapshot().isBlocked());
    }

    @Test public void liveThresholdEditsApplyLowImmediatelyButNeedFreshVoltageRecovery() throws Exception {
        CameraChargePolicy policy = newPolicy();
        policy.configure(true, 20, CameraChargePolicy.VOLTAGE_SOURCE_SUPPLY, 124, 124);
        policy.setMonitoring(true);
        policy.updateSoc(25);
        policy.updateSupplyVoltage(12.7f, "get", 1_000L);
        assertFalse(policy.snapshot().isBlocked());

        policy.configure(true, 30, CameraChargePolicy.VOLTAGE_SOURCE_SUPPLY, 124, 128);
        assertEquals(CameraChargePolicy.CAUSE_SOC | CameraChargePolicy.CAUSE_VOLTAGE, policy.snapshot().lowCauses());
        policy.configure(true, 20, CameraChargePolicy.VOLTAGE_SOURCE_SUPPLY, 124, 124);
        assertEquals(CameraChargePolicy.CAUSE_VOLTAGE, policy.snapshot().lowCauses());
        assertTrue(policy.updateSupplyVoltage(12.7f, "get", 20_000L).isBlocked());
        assertFalse(policy.updateSupplyVoltage(12.7f, "get", 25_000L).isBlocked());
    }

    @Test public void corruptedLatchFailsClosedUntilFreshSafeValuesClearBothCauses()
            throws Exception {
        File root = Files.createTempDirectory("camera-charge-corrupt-").toFile();
        Files.write(new File(root, "camera-charge.json").toPath(), new byte[]{'x'});
        CameraChargePolicy policy = new CameraChargePolicy(root, 20, 124);
        policy.setMonitoring(true);
        assertEquals(3, policy.snapshot().lowCauses());
        assertFalse(policy.snapshot().isLatchPersistenceHealthy());
        assertEquals(CameraChargePolicy.CAUSE_VOLTAGE, policy.updateSoc(25).lowCauses());
        assertTrue(policy.updateVoltage(12.8f, "get", 1_000L).isBlocked());
        assertEquals(0, policy.updateVoltage(12.8f, "get", 6_000L).lowCauses());
    }

    @Test public void independentTypedSamplesPreserveTheOtherSignalOnReadFailure() throws Exception {
        CameraChargePolicy policy = newPolicy();
        policy.setMonitoring(true);
        policy.updateSoc(57);
        policy.updateVoltage(12.7f);
        assertEquals(Integer.valueOf(57), policy.snapshot().socPercent());
        assertEquals(12.7f, policy.snapshot().voltageVolts(), 0.0001f);
        policy.updateSoc(null);
        assertTrue(policy.snapshot().isSocUnavailable());
        assertFalse(policy.snapshot().isVoltageUnavailable());
        assertEquals(12.7f, policy.snapshot().voltageVolts(), 0.0001f);
        assertEquals(124, CameraChargeSettings.voltageTenths(12.4f));
        assertTrue(CameraChargeSettings.isValidSocThreshold(20));
        assertFalse(CameraChargeSettings.isValidSocThreshold(9));
    }

    @Test public void snapshotsRetainPerMetricOriginAgeAnchorAndDecisionThresholds() throws Exception {
        CameraChargePolicy policy = newPolicy();
        policy.setMonitoring(true);
        policy.updateSoc(19, "callback", 8_000L);
        CameraChargePolicy.State current = policy.updateVoltage(12.3f, "get", 9_000L);
        CameraChargePolicy.State sameDecision = policy.updateSoc(19, "callback", 10_000L);

        assertEquals(20, current.socThresholdPercent());
        assertEquals(124, current.voltageThresholdTenths());
        assertEquals("callback", current.socOrigin());
        assertEquals(8_000L, current.socSampleElapsedMs());
        assertEquals("get", current.voltageOrigin());
        assertEquals(9_000L, current.voltageSampleElapsedMs());
        assertEquals(current, sameDecision);
    }

    private static CameraChargePolicy newPolicy() throws Exception {
        return new CameraChargePolicy(
                Files.createTempDirectory("camera-charge-state-").toFile(), 20, 124);
    }

    @Test public void unchangedLowReadingPersistsTheLockAfterAWriteFailure() throws Exception {
        File root = Files.createTempDirectory("charge-retry-").toFile();
        CameraChargePolicy policy = new CameraChargePolicy(root, 20, 124);
        File temp = new File(root, "camera-charge.json.tmp");
        Files.createDirectory(temp.toPath());
        assertTrue(policy.updateSoc(18).isBlocked());
        assertNotNull(policy.writeFailure());
        Files.delete(temp.toPath());
        assertTrue(policy.updateSoc(18).isBlocked());
        assertNull(policy.writeFailure());
        assertTrue(new CameraChargePolicy(root, 20, 124).snapshot().isBlocked());
    }

    @Test public void actualRestoreAndWriteFailuresRetainTheirCausesThroughRecovery() throws Exception {
        File root = Files.createTempDirectory("charge-diagnostic-").toFile();
        Files.write(new File(root, "camera-charge.json").toPath(),
                "not-json".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        java.util.List<String> operations = new java.util.ArrayList<>();
        java.util.List<java.io.IOException> failures = new java.util.ArrayList<>();
        CameraChargePolicy policy = new CameraChargePolicy(root, 20, 124, (operation, failure) -> {
            operations.add(operation);
            failures.add(failure);
        });
        assertEquals("latch_restore", operations.get(0));
        assertSame(policy.restoreFailure(), failures.get(0));
        assertTrue(policy.restoreFailure().getCause() instanceof org.json.JSONException);
        assertFalse(policy.snapshot().isLatchPersistenceHealthy());
        assertEquals(3, policy.restoredLowCauses());

        // A real directory at the temporary-file path prevents FileOutputStream from opening it.
        File temp = new File(root, "camera-charge.json.tmp");
        Files.createDirectory(temp.toPath());
        policy.updateSoc(54);
        assertEquals("latch_write", operations.get(1));
        assertSame(policy.writeFailure(), failures.get(1));
        assertNotNull(policy.writeFailure().getMessage());
        assertTrue(policy.snapshot().isBlocked());
        assertFalse(policy.snapshot().isLatchPersistenceHealthy());

        Files.delete(temp.toPath());
        policy.updateVoltage(13.7f, "get", 1_000);
        assertFalse(policy.updateVoltage(13.7f, "get", 6_000).isBlocked());
        assertEquals("latch_write", operations.get(2));
        assertNull(failures.get(2));
        assertNull(policy.writeFailure());
        assertSame(failures.get(0), policy.restoreFailure());
        assertTrue(policy.snapshot().isLatchPersistenceHealthy());
        assertFalse(new CameraChargePolicy(root, 20, 124).snapshot().isBlocked());
    }

    @Test public void freshCheckReloadsLatchAndWaitsForVoltageRecoveryAfterMonitoringStops() throws Exception {
        File root = Files.createTempDirectory("camera-check-charge-").toFile();
        CameraChargePolicy previous = new CameraChargePolicy(root, 20, 124);
        previous.setMonitoring(true);
        previous.updateSoc(54, "get", 0);
        previous.updateVoltage(12.3f, "get", 0);
        previous.setMonitoring(false);
        assertTrue(previous.snapshot().isBlocked());
        assertFalse(previous.snapshot().isVoltageRecoveryPending());

        CameraChargePolicy reopened = new CameraChargePolicy(root, 20, 124);
        reopened.setMonitoring(true);
        reopened.updateSoc(54, "get", 1_000);
        assertTrue(reopened.snapshot().isBlocked());
        assertFalse(reopened.snapshot().isVoltageRecoveryPending());
        assertTrue(reopened.updateVoltage(13.7f, "get", 1_000).isVoltageRecoveryPending());
        assertTrue(reopened.updateVoltage(13.7f, "get", 5_999).isBlocked());
        assertFalse(reopened.updateVoltage(13.7f, "get", 6_000).isBlocked());
        assertFalse(reopened.snapshot().isVoltageRecoveryPending());

        reopened.updateSoc(10, "get", 7_000);
        reopened.updateVoltage(12.3f, "get", 7_000);
        assertFalse(reopened.updateVoltage(13.7f, "get", 8_000).isVoltageRecoveryPending());
    }

    @Test public void voltageRecoveryRequiresUnbrokenFreshWindowAndDoesNotClearSoc() throws Exception {
        CameraChargePolicy policy = newPolicy();
        policy.updateSoc(10);
        policy.updateVoltage(12.3f, "get", 0);
        assertEquals(3, policy.updateVoltage(12.7f, "callback", 122).lowCauses());
        assertEquals(3, policy.updateVoltage(12.7f, "get", 5_000).lowCauses());
        policy.markUnavailable(CameraChargePolicy.MISSING_VOLTAGE);
        assertEquals(3, policy.updateVoltage(12.7f, "get", 6_000).lowCauses());
        assertEquals(3, policy.updateVoltage(12.7f, "get", 16_001).lowCauses());
        assertEquals(CameraChargePolicy.CAUSE_SOC,
                policy.updateVoltage(12.7f, "get", 21_001).lowCauses());
        assertFalse(policy.updateSoc(50).isBlocked());
        assertTrue(policy.updateVoltage(12.4f, "get", 21_002).isBlocked());
        policy.updateVoltage(12.7f, "get", 22_000);
        policy.setThresholds(20, 125);
        assertTrue(policy.updateVoltage(12.7f, "get", 27_000).isBlocked());
        assertFalse(policy.updateVoltage(12.7f, "get", 32_000).isBlocked());
    }
}
