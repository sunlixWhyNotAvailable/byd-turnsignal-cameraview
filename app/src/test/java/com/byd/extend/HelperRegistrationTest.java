package com.byd.extend;

import org.junit.Test;
import java.lang.reflect.InvocationTargetException;
import java.net.SocketTimeoutException;
import java.util.UUID;
import static org.junit.Assert.*;
import static com.byd.extend.HelperRegistration.*;

public class HelperRegistrationTest {
    @Test public void onlyAddServiceSecurityDenialsQualify() {
        SecurityException refusal = new SecurityException("denied");
        assertTrue(denied(refusal));
        assertTrue(denied(new InvocationTargetException(refusal)));
        assertFalse(denied(new InvocationTargetException(new SocketTimeoutException())));
        assertFalse(denied(new IllegalStateException("unrelated failure", refusal)));
        assertFalse(denied(new NoSuchMethodException()));
        assertFalse(denied(null));
    }

    @Test public void acceptOneLauncherIdentityAndPinItsInstance() {
        String instance = UUID.randomUUID().toString();
        String saved = "32:50:" + instance;
        assertEquals(50, ticks("32 (helper ) name) S " + "0 ".repeat(18) + "50 0"));
        assertEquals("32:50", receipt("child_pid=32\r\nbyd_launch_identity=32:50\r\nhelper_handoff_pending"));
        assertEquals("32:50", receipt("camera_process_identity=32:50\n"));
        assertNull(receipt("extend_join=32:50:GUARD"));
        assertNull(receipt("byd_launch_identity=32:50\ncamera_process_identity=32:50\n"));
        assertNull(receipt("byd_launch_identity=32:0"));
        assertNull(receipt("byd_launch_identity=1:22"));
        assertFalse(canAttach("32:50", instance, null, null));
        assertTrue(canAttach("32:50", instance, null, "32:50"));
        assertTrue(canAttach("32:50", instance, saved, null));
        assertFalse(canAttach("32:51", instance, saved, null));
        assertFalse(canAttach("32:50", UUID.randomUUID().toString(), saved, null));
        assertFalse(canAttach("32:50", instance, saved, "33:50"));
        assertEquals("launch", protect("launch", null));
        assertTrue(protect("launch", "32:50").contains("/proc/32/stat"));
        assertThrows(IllegalArgumentException.class, () -> protect("launch", "32:50;"));
    }

    @Test public void lateLaunchProofSurvivesMissingServiceButCannotAuthorizeOnItsOwn() {
        String child = "byd_launch_identity=79:591\nservice_unconfirmed";
        LocalAdbClient.Result late = LocalAdbClient.Result.failed("shell_exit_1", child, 1, "shell");
        assertTrue(started(late));
        assertTrue(AvasRecoveryDaemonController.shouldAwaitReadiness(late));
        assertFalse(started(LocalAdbClient.Result.failed("shell_exit_1", "service_unconfirmed", 1, "shell")));
        assertFalse(started(LocalAdbClient.Result.failed("shell_exit_1", child, 2, "shell")));
        assertFalse(started(LocalAdbClient.Result.ok("helper_handoff_pending", 0, "shell", false)));
    }

    @Test public void peersAreExplicitAndLaunchChecksAcceptBothTransports() {
        int edges = 0;
        for (HelperRegistration source : values()) {
            for (HelperRegistration target : values()) if (source.needs(target)) edges++;
            String check = source == CAMERA || source == AVM ? source.cameraWait() : source.registrationCheck();
            assertTrue(check.contains(source.service + ":"));
            assertTrue(check.contains("extend_join=$child:$child_start:" + source));
            assertTrue(check.contains("helper_handoff_pending"));
        }
        assertEquals(5, edges);
        assertTrue(GUARD.needs(CAMERA) && GUARD.needs(AVM) && MOTION.needs(GUARD)
                && VIEWING.needs(GUARD) && VIEWING.needs(MOTION));
    }
}
