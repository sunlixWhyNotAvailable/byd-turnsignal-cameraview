package com.byd.extend;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 29)
public class TurnSignalReconciliationTest {
    private static final class Feed implements TurnSignalTelemetryController.Transport,
            TurnSignalTelemetryController.Sink {
        long now = 100;
        int cost, subscriptions, reads, published;
        boolean failFirst = true, failAll, first;
        final TurnSignalTelemetryController client =
                new TurnSignalTelemetryController(() -> now, Runnable::run, this, this);

        public TurnSignalTelemetryController.Subscription subscribe(TurnSignalTelemetryController.Listener listener) {
            subscriptions++;
            first = true;
            return () -> {};
        }
        public TurnSignalTelemetryController.Snapshot read() {
            now += cost;
            reads++;
            boolean missing = failAll || (failFirst && first);
            first = false;
            return new TurnSignalTelemetryController.Snapshot(1, 0, 2,
                    missing ? TurnSignalTelemetryController.MISSING : Float.floatToIntBits(22));
        }
        public void onSnapshot(TurnSignalTelemetryController.Snapshot value,
                TurnSignalTelemetryController.Source source, int mask, boolean conflict, long at) {
            assertTrue(value.valid());
            published++;
        }
        public void onMode(boolean subscribed, boolean seeded, String reason) {}
        void tick(long interval) {
            int before = reads;
            now += interval;
            client.tick();
            assertTrue(reads - before <= 1);
        }
    }

    @Test public void rejectedSeedsYieldOneSeparateReadAtStartupAndMidDrive() {
        for (int cost : new int[]{0, 2}) for (boolean driving : new boolean[]{false, true}) {
            Feed feed = new Feed();
            feed.cost = cost;
            feed.failFirst = !driving;
            feed.client.start();
            if (driving) {
                assertTrue(feed.client.subscriptionHealthy());
                feed.tick(700);
                assertEquals(1, feed.reads);
                feed.failAll = true;
                feed.tick(50);
                feed.failAll = false;
                feed.failFirst = true;
            }
            int before = feed.published;
            feed.tick(1000);
            assertEquals(2, feed.subscriptions);
            assertEquals(before, feed.published);
            feed.tick(50);
            assertEquals(before + 1, feed.published);
            for (int i = 0; i < 100; i++) feed.tick(50);
            assertTrue(feed.published > before + 80);
            feed.failFirst = false;
            feed.tick(1000);
            assertTrue(feed.client.subscriptionHealthy());
            int reads = feed.reads;
            feed.tick(50);
            assertEquals(reads, feed.reads);
        }
    }

    @Test public void delayedFallbackPrecedesRetryAndPermanentFailureBacksOff() {
        Feed feed = new Feed();
        feed.failAll = true;
        feed.client.start();
        feed.tick(1000);
        feed.tick(1100);
        assertEquals(2, feed.subscriptions);
        assertEquals(3, feed.reads);
        feed.tick(999);
        assertEquals(3, feed.reads);
        feed.tick(1);
        assertEquals(3, feed.subscriptions);
        assertEquals(0, feed.published);
        feed.client.close();
        feed.tick(1000);
        assertEquals(4, feed.reads);
    }

    @Test public void callbackReadsStayOnScheduleAndSkipMissedSlots() {
        long due = TurnSignalTelemetryController.nextCallbackRead(1000, 1057);
        assertEquals(1750, due);
        assertEquals(2500, TurnSignalTelemetryController.nextCallbackRead(due, 1975));
        assertEquals(4750, TurnSignalTelemetryController.nextCallbackRead(2500, 4000));
    }

    @Test public void expiredEdgeIsDiagnosticOnlyAndCannotConfirmANewerTurn() {
        TurnSignalReconciliation pending = new TurnSignalReconciliation();
        TurnSignalReconciliation expired = new TurnSignalReconciliation();
        pending.expect(4, 1, 1, 1000, 2250);
        expired.rememberExpiry(pending);
        pending.clear();
        assertEquals(0, expired.takeLateMatch(2, 1, 2500));
        assertEquals(2250, expired.takeLateMatch(4, 1, 3206));
        assertFalse(pending.pending());
        assertEquals(0, expired.takeLateMatch(4, 1, 3207));
    }

    @Test public void onlyMatchingControlCallbacksSettlePendingEdges() {
        TurnSignalReconciliation pending = new TurnSignalReconciliation();
        pending.expect(5, 2, 2, 1000, 2250);
        pending.callback(2, 2); // Steering is not a stalk/blink edge.
        pending.callback(1, 1);
        assertEquals(5, pending.mask());
        pending.callback(1, 2);
        assertTrue(pending.pending());
        pending.callback(4, 2);
        assertFalse(pending.pending());
    }

    @Test public void repeatedGetCannotExtendDeadlineAndStaleInputExpiresImmediately() {
        TurnSignalReconciliation pending = new TurnSignalReconciliation();
        pending.expect(1, 2, 1, 1000, 2250);
        pending.expect(4, 2, 2, 2000, 3250);
        assertEquals(2250, pending.deadline());
        assertFalse(pending.expired(2249, true));
        assertTrue(pending.expired(2250, true));
        assertTrue(pending.expired(2001, false));
        pending.clear();
        assertFalse(pending.pending());
        pending.expect(1, 1, 1, 3000, 3200);
        assertEquals(3200, pending.deadline());
        assertTrue(pending.expired(3200, true));
    }
}
