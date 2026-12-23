package com.byd.extend.remote.tunnel

import com.byd.extend.remote.tunnelRecovered
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraTunnelProviderDiagnosticsTest {
    @Test fun routeFailureIsBoundOnlyToTheDeniedIp() {
        fun parse(extra: String) = CameraTunnelProvider.parseResult("""{"networkFailure":true$extra}""")
        val ip = "192.0.2.45"
        val failure = parse(""","blockedIp":"$ip"""")
        assertEquals(ip, failure.blockedIp)
        assertNull(parse("").blockedIp)
        assertNull(parse(""","blockedIp":"other"""").blockedIp)
        assertNull(CameraTunnelProvider.parseResult("""{"blockedIp":"$ip"}""").blockedIp)
        fun retry(pins: Set<String>) = tunnelRecovered("zrok", failure.networkFailure, false,
            "wifi", "wifi", failure.blockedIp, pins::contains)
        assertFalse(retry(setOf(ip)))
        assertTrue(retry(setOf("192.0.2.46")))
    }

    @Test fun onlyStoppedNetworkFailureRetriesOnNewApn2Interface() {
        val flag = "apn2_property_connect iface=ccmni1"
        val up = "apn2_interface_up iface=ccmni1"
        fun retry(method: String, failed: Boolean, live: Boolean, before: String, current: String) =
            tunnelRecovered(method, failed, live, before, current, null) { error("no blocked IP") }
        for (method in listOf("zrok", "tailscale")) {
            assertTrue(retry(method, true, false, flag, up))
            assertFalse(retry(method, true, false, up, up))
            assertFalse(retry(method, true, false, flag, flag))
            assertFalse(retry(method, false, false, flag, up))
            assertFalse(retry(method, true, true, flag, up))
        }
        assertFalse(retry("vdo", true, false, flag, up))
    }

    @Test fun successfulPeriodicBodiesRequireExtendedLogging() {
        val result = CameraTunnelResult("starting", diagnostic = "native detail")
        assertFalse(shouldLogNativeDiagnosticBody("status", result, false))
        assertFalse(shouldLogNativeDiagnosticBody("serve", result, false))
        assertTrue(shouldLogNativeDiagnosticBody("status", result, true))
        assertTrue(shouldLogNativeDiagnosticBody("authorize", result, false))
    }

    @Test fun everyNativeFailureKeepsItsDiagnosticBody() {
        val failures = listOf(
            CameraTunnelResult("error", diagnostic = "state failure"),
            CameraTunnelResult("starting", errorCode = "native_error", diagnostic = "code failure"),
            CameraTunnelResult("starting", errorDetail = "native detail failure", diagnostic = "detail failure"),
            CameraTunnelResult("starting", networkFailure = true, diagnostic = "network failure"),
        )
        for (failure in failures) assertTrue(shouldLogNativeDiagnosticBody("status", failure, false))
    }
}
