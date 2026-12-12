package com.byd.extend.remote;

import org.junit.Test;

import static org.junit.Assert.*;

public class ViewerAccessTest {
    @Test public void currentViewerRetriesDespiteAnonymousTrafficWithoutRenewingItsLease() {
        ViewerAccess access = new ViewerAccess("viewer password", null);
        assertTrue(access.beginAuthentication(null, 1_000L));
        assertTrue(access.authenticate("viewer password", null));
        String session = access.reserveAdmission(null);
        assertTrue(access.commitAdmission(session, 1_000L));

        assertTrue(access.beginAuthentication(null, 2_000L));
        assertFalse(access.beginAuthentication("wrong cookie", 2_001L));
        assertTrue(access.beginAuthentication(session, 2_001L));
        assertFalse(access.authenticate("wrong password", null));
        assertTrue(access.beginAuthentication(session, 2_002L));
        assertTrue(access.authenticate("viewer password", null));
        // The exemption neither consumes the anonymous slot nor refreshes lastSeen.
        assertTrue(access.beginAuthentication(null, 3_000L));
        assertTrue(access.beginAuthentication(session, 30_999L));
        assertTrue(access.beginAuthentication(null, 31_000L));
        assertFalse(access.beginAuthentication(session, 31_001L));
        assertTrue(access.expire(31_001L));
        assertEquals(ViewerAccess.Renewal.DENIED, access.renew(session, 31_002L));
    }

    @Test public void replacedAndRevokedCookiesCannotBypassThrottleOrPrivateProof() {
        ViewerAccess access = new ViewerAccess("", "proxy-proof");
        assertTrue(access.beginAuthentication(null, 1_000L));
        assertTrue(access.authenticate("", "proxy-proof"));
        String first = access.reserveAdmission(null);
        assertTrue(access.commitAdmission(first, 1_000L));
        assertTrue(access.beginAuthentication(null, 2_000L));
        assertTrue(access.authenticate("", "proxy-proof"));
        String second = access.reserveAdmission(null);
        assertTrue(access.commitAdmission(second, 2_000L));

        assertFalse(access.beginAuthentication(first, 2_001L));
        assertTrue(access.beginAuthentication(second, 2_001L));
        assertFalse(access.authenticate("", "wrong proof"));
        assertFalse(access.authenticate("", null));
        assertTrue(access.authenticate("", "proxy-proof"));
        access.revoke();
        assertFalse(access.beginAuthentication(second, 2_002L));
        assertFalse(access.authenticate("", "proxy-proof"));
    }

    @Test public void publicAccessRequiresPasswordAndPrivateAccessRequiresProxyProof() {
        assertThrows(IllegalArgumentException.class, () -> new ViewerAccess("", null));
        ViewerAccess privateAccess = new ViewerAccess("optional password", "random-proxy-proof");
        assertFalse(privateAccess.authenticate("optional password", null));
        assertFalse(privateAccess.authenticate("optional password", "forged-proof"));
        assertTrue(privateAccess.authenticate("", "random-proxy-proof"));
        privateAccess.revoke();
        assertFalse(privateAccess.authenticate("", "random-proxy-proof"));
    }

    @Test public void passwordAuthenticationAcceptsOnlyTheConfiguredPassword() {
        ViewerAccess access = new ViewerAccess("1", null);

        assertFalse(access.authenticate("incorrect", null));
        assertFalse(access.authenticate("", "claimed-tailnet-proof"));
        assertFalse(access.authenticate("incorrect", "claimed-tailnet-proof"));
        assertTrue(access.authenticate("1", null));
        assertFalse(access.occupied());
    }

    @Test public void authenticatedReplacementFencesOldRequestsAndDoesNotRenewFromWrongPassword() {
        ViewerAccess access = new ViewerAccess("viewer password", null);
        assertTrue(access.authenticate("viewer password", null));

        String first = access.reserveAdmission(null);
        assertNotNull(first);
        assertTrue(access.commitAdmission(first, 1_000L));
        assertTrue(access.occupied());
        assertFalse(access.authenticate("incorrect", null));
        assertEquals(ViewerAccess.Renewal.ACCEPTED, access.renew(first, 1_002L));
        assertEquals(first, access.reserveAdmission(first));
        assertTrue(access.commitAdmission(first, 1_003L));
        assertEquals(ViewerAccess.Renewal.ACCEPTED, access.renew(first, 1_004L));

        assertTrue(access.authenticate("viewer password", null));
        String second = access.reserveAdmission(null);
        assertNotNull(second);
        assertFalse(first.equals(second));
        assertEquals(ViewerAccess.Renewal.ACCEPTED, access.renew(first, 1_005L));
        assertEquals(ViewerAccess.Renewal.DENIED, access.renew(second, 1_005L));
        assertTrue(access.commitAdmission(second, 1_005L));
        assertTrue(access.wasReplaced(first));
        assertFalse(access.release(first));
        assertEquals(ViewerAccess.Renewal.DENIED, access.renew(first, 1_006L));
        assertEquals(ViewerAccess.Renewal.ACCEPTED, access.renew(second, 1_006L));
        access.supersede(second);
        assertTrue(access.wasReplaced(second));
        assertEquals(ViewerAccess.Renewal.DENIED, access.renew(second, 1_007L));
    }

    @Test public void requestAtDeadlineOwnsCleanupOnceAndCannotRenewOrExpireAnotherViewer() {
        ViewerAccess access = new ViewerAccess("", "proxy-proof");
        String first = access.reserveAdmission(null);
        assertTrue(access.commitAdmission(first, 1_000L));
        assertEquals(ViewerAccess.Renewal.ACCEPTED, access.renew(first, 30_999L));
        assertFalse(access.commitAdmission(first, 60_999L));
        assertEquals(ViewerAccess.Renewal.EXPIRED, access.renew(first, 60_999L));
        assertFalse(access.expire(61_000L));
        assertEquals(ViewerAccess.Renewal.DENIED, access.renew(first, 61_001L));
        String next = access.reserveAdmission(null);
        assertTrue(access.commitAdmission(next, 61_002L));
        assertEquals(ViewerAccess.Renewal.DENIED, access.renew(first, 91_002L));
        assertEquals(next, access.current());
        assertTrue(access.expire(91_002L));
    }

    @Test public void idleLeaseExpiresAndRevocationPreventsFutureAdmission() {
        ViewerAccess access = new ViewerAccess("viewer password", null);
        assertTrue(access.authenticate("viewer password", null));
        String session = access.reserveAdmission(null);
        assertNotNull(session);
        assertTrue(access.commitAdmission(session, 5_000L));

        assertFalse(access.expire(34_999L));
        assertTrue(access.expire(35_000L));
        assertFalse(access.occupied());
        assertEquals(ViewerAccess.Renewal.DENIED, access.renew(session, 35_001L));
        assertTrue(access.authenticate("viewer password", null));
        String renewed = access.reserveAdmission(session);
        assertNotNull(renewed);
        assertFalse(session.equals(renewed));
        assertTrue(access.commitAdmission(renewed, 35_002L));

        access.revoke();
        assertFalse(access.authenticate("viewer password", null));
        assertEquals(ViewerAccess.Renewal.DENIED, access.renew(renewed, 35_003L));
        assertNull(access.reserveAdmission(null));
        assertFalse(access.occupied());
    }

    @Test public void cancelledOrSupersededCandidateCannotEvictOrRenewActiveViewer() {
        ViewerAccess access = new ViewerAccess("viewer password", null);
        assertTrue(access.authenticate("viewer password", null));
        String first = access.reserveAdmission(null);
        assertTrue(access.commitAdmission(first, 1_000L));

        String cancelled = access.reserveAdmission(null);
        access.cancelAdmission(cancelled);
        assertFalse(access.commitAdmission(cancelled, 2_000L));
        assertEquals(first, access.current());
        assertFalse(access.wasReplaced(first));

        String stale = access.reserveAdmission(null);
        String latest = access.reserveAdmission(null);
        access.cancelAdmission(stale);
        assertFalse(access.commitAdmission(stale, 3_000L));
        assertEquals(first, access.current());
        assertTrue(access.expire(31_000L));
        assertTrue(access.commitAdmission(latest, 31_001L));
        assertFalse(access.release(first));
        assertEquals(ViewerAccess.Renewal.ACCEPTED, access.renew(latest, 31_002L));
        access.revoke();
        assertFalse(access.commitAdmission(latest, 31_003L));
    }
}
