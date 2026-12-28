package com.byd.extend;

import org.junit.Test;
import java.util.EnumSet;
import com.byd.extend.AppPermissionProvisioner.Access;
import com.byd.extend.AdbRecoveryPolicy.Proof;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class AdbRecoveryPolicyTest {
    @Test public void onlyFirstRegistrationTreatsAnInterruptedProofAsTransient() {
        LocalAdbClient.Result interrupted = LocalAdbClient.Result.failed("read", "", -1, "key")
                .withCause(new java.io.EOFException());
        assertEquals(Proof.FAILED, AdbRecoveryPolicy.classifyProof(interrupted, "ready", false));
        Proof proof = AdbRecoveryPolicy.classifyProof(interrupted, "ready", true);
        assertEquals(Proof.TRANSPORT_UNAVAILABLE, proof);
        assertTrue(AdbRecoveryPolicy.shouldRetryUsbEnableProof(proof, 2));
        assertFalse(AdbRecoveryPolicy.shouldRetryUsbEnableProof(proof, 3));
        assertEquals(Proof.FAILED, AdbRecoveryPolicy.classifyProof(
                LocalAdbClient.Result.ok("", 0, "key", true), "ready", true));
        assertEquals(Proof.AVAILABLE, AdbRecoveryPolicy.classifyProof(
                LocalAdbClient.Result.ok("ready", 0, "key", false), "ready", true));
        Proof denied = AdbRecoveryPolicy.classifyProof(
                LocalAdbClient.Result.authorizationRequired("denied", false, "key"), "ready", true);
        assertEquals(Proof.AUTHORIZATION_REQUIRED, denied);
        assertFalse(AdbRecoveryPolicy.shouldRetryUsbEnableProof(denied, 1));
    }

    @Test public void partialReadbackRetriesOnlyTheMissingPermissionOnce() {
        AdbRecoveryPolicy.FirstOpen opening = new AdbRecoveryPolicy.FirstOpen(null);
        assertFalse(opening.takeRecovery(true));
        assertTrue(opening.takeRecovery(false));
        assertTrue(opening.retryMissing(EnumSet.of(Access.NOTIFICATIONS)));
        assertEquals(EnumSet.of(Access.NOTIFICATIONS), opening.permissions);
        assertFalse(opening.retryMissing(EnumSet.of(Access.NOTIFICATIONS)));
        assertFalse(opening.takeRecovery(false));
        assertTrue(AppPermissionProvisioner.temporaryReadFailure(
                new IllegalStateException(new java.util.concurrent.TimeoutException())));
        assertFalse(AppPermissionProvisioner.temporaryReadFailure(new SecurityException()));
    }

    @Test public void notificationReadFailureAndAlreadyGrantedAccessNeverTriggerWrites() {
        AvasNotificationAccess.CommandRunner noWrite = command -> {
            throw new AssertionError("unexpected access change");
        };
        org.junit.Assert.assertThrows(SecurityException.class, () ->
                AvasNotificationAccess.ensureGranted(true, 0, "pkg/service", "test", null,
                        () -> { throw new SecurityException(); }, noWrite));
        assertTrue(AvasNotificationAccess.ensureGranted(true, 0, "pkg/service", "test",
                null, () -> true, noWrite));
    }

    @Test public void firstOpeningMayProceedWithoutRegisteredKeyButNeverDuringRsa() {
        AdbRecoverySnapshot.Stage waiting = AdbRecoverySnapshot.Stage.WAITING_FOR_AUTHORIZATION;
        // OEM/proof path: an unregistered key does not block, an active RSA request does.
        assertNull(AdbRecoveryPolicy.prerequisite(false, false, false));
        assertEquals(waiting, AdbRecoveryPolicy.prerequisite(true, false, false));
        // Every other path still requires the registered key.
        assertEquals(waiting, AdbRecoveryPolicy.prerequisite(false, false, true));
        assertEquals(waiting, AdbRecoveryPolicy.prerequisite(true, true, true));
        assertNull(AdbRecoveryPolicy.prerequisite(false, true, true));
    }

    @Test public void explicitAndTransportWakeReasonsRevalidateReady() {
        assertTrue(AdbRecoveryPolicy.shouldRevalidateReady(AdbRecoveryRuntime.Reason.MANUAL));
        assertTrue(AdbRecoveryPolicy.shouldRevalidateReady(AdbRecoveryRuntime.Reason.BOOT));
        assertTrue(AdbRecoveryPolicy.shouldRevalidateReady(AdbRecoveryRuntime.Reason.WAKE));
        assertTrue(AdbRecoveryPolicy.shouldRevalidateReady(AdbRecoveryRuntime.Reason.NETWORK_CHANGE));
        assertTrue(AdbRecoveryPolicy.shouldRevalidateReady(AdbRecoveryRuntime.Reason.ADB_FAILURE));
        assertFalse(AdbRecoveryPolicy.shouldRevalidateReady(AdbRecoveryRuntime.Reason.START));
        assertFalse(AdbRecoveryPolicy.shouldRevalidateReady(AdbRecoveryRuntime.Reason.RECONFIGURE));
    }

    @Test public void wakeActionsPreserveBootAndWakeReasons() {
        assertEquals(AdbRecoveryRuntime.Reason.BOOT, AdbRecoveryPolicy.wakeReason(
                "receiver:android.intent.action.BOOT_COMPLETED"));
        assertEquals(AdbRecoveryRuntime.Reason.WAKE, AdbRecoveryPolicy.wakeReason(
                "receiver:android.intent.action.QUICKBOOT_POWERON"));
        assertEquals(AdbRecoveryRuntime.Reason.WAKE, AdbRecoveryPolicy.wakeReason(
                "receiver:android.intent.action.USER_PRESENT"));
        assertEquals(AdbRecoveryRuntime.Reason.START, AdbRecoveryPolicy.wakeReason(
                "com.byd.extend.action.SETTINGS_RELOADED"));
        assertEquals(AdbRecoveryRuntime.Reason.START, AdbRecoveryPolicy.wakeReason(null));
        assertEquals(AdbRecoveryRuntime.Reason.START, AdbRecoveryPolicy.wakeReason(""));
    }

    @Test public void coalescingKeepsTheStrongerRecoveryReason() {
        AdbRecoveryRuntime.Reason[] priority = {
                AdbRecoveryRuntime.Reason.RECONFIGURE,
                AdbRecoveryRuntime.Reason.START,
                AdbRecoveryRuntime.Reason.NETWORK_CHANGE,
                AdbRecoveryRuntime.Reason.WAKE,
                AdbRecoveryRuntime.Reason.MANUAL,
                AdbRecoveryRuntime.Reason.ADB_FAILURE,
                AdbRecoveryRuntime.Reason.BOOT
        };
        for (int first = 0; first < priority.length; first++) {
            for (int incoming = 0; incoming < priority.length; incoming++) {
                assertEquals(priority[Math.max(first, incoming)],
                        AdbRecoveryPolicy.higherPriority(priority[first], priority[incoming]));
            }
        }
    }
}
