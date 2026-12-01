package com.byd.extend;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class CameraChargeJournalTest {
    @Test public void initialAndDecisionChangesAreKeptWithoutLoggingEverySample() throws Exception {
        File root = Files.createTempDirectory("charge-journal-").toFile();
        CameraChargePolicy old = new CameraChargePolicy(root, 20, 124);
        old.updateVoltage(12.3f, "get", 0);
        CameraChargePolicy policy = new CameraChargePolicy(root, 20, 124);
        policy.setMonitoring(true);
        List<JSONObject> events = new ArrayList<>();
        CameraChargeJournal journal = new CameraChargeJournal(policy, (kind, fields) -> {
            try {
                JSONObject event = new JSONObject().put("kind", kind);
                for (int i = 0; i < fields.length; i += 2) event.put((String) fields[i], fields[i + 1]);
                events.add(event);
            } catch (org.json.JSONException failure) { throw new AssertionError(failure); }
        });

        journal.snapshot(policy.snapshot(), true, 1_000);
        JSONObject initial = events.get(0);
        assertEquals("initial_read", initial.getString("phase"));
        assertEquals(2, initial.getInt("restored_low_causes"));
        assertTrue(initial.getBoolean("blocked"));
        assertEquals(3, initial.getInt("missing_metrics"));
        assertEquals("unknown", initial.getString("soc_percent"));
        assertFalse(initial.getBoolean("restore_failed"));
        journal.snapshot(policy.snapshot(), false, 1_001);
        assertEquals(1, events.size());

        policy.updateSoc(54, "get", 1_000);
        journal.snapshot(policy.snapshot(), false, 1_005);
        assertEquals(2, events.size());
        assertEquals(5, events.get(1).getLong("soc_age_ms"));
        policy.updateVoltage(13.7f, "get", 1_000);
        journal.snapshot(policy.snapshot(), false, 1_005);
        assertTrue(events.get(2).getBoolean("voltage_recovery_pending"));
        policy.updateVoltage(13.8f, "callback", 2_000);
        journal.snapshot(policy.snapshot(), false, 2_000);
        assertEquals(3, events.size()); // A new value/age alone is extended detail.

        journal.snapshot(policy.snapshot(), true, 2_001); // Restarted initial read, same decision.
        assertEquals(4, events.size());
        assertEquals("callback", events.get(3).getString("voltage_origin"));
        policy.updateVoltage(13.7f, "get", 6_000);
        journal.snapshot(policy.snapshot(), false, 6_001);
        assertFalse(events.get(4).getBoolean("blocked"));
        assertEquals(20, events.get(4).getInt("soc_threshold_percent"));
        assertEquals(124, events.get(4).getInt("voltage_threshold_tenths"));

        policy.updateVoltage(12.3f, "get", 7_000);
        journal.snapshot(policy.snapshot(), false, 7_000);
        policy.updateSoc(10, "callback", 7_001);
        journal.snapshot(policy.snapshot(), false, 7_001);
        assertEquals(2, events.get(5).getInt("low_causes"));
        assertEquals(3, events.get(6).getInt("low_causes")); // Changed cause while still blocked.
        policy.setMonitoring(false);
        journal.snapshot(policy.snapshot(), false, 8_000);
        assertFalse(events.get(7).getBoolean("monitoring"));
        assertTrue(policy.snapshot().isBlocked());
        assertFalse(policy.snapshot().shouldWarnUnavailable());
    }
}
