package com.byd.extend;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.pm.PackageManager;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 33)
public final class ClusterFullscreenProtocolTest {
    @Test public void refusedBindNamesItsCauseAndStopsRetryingWhenTheServiceIsGone() {
        ClusterFullscreenProtocol.Result missing =
                ClusterFullscreenProtocol.classifyBindFailure(false, 0, false);
        assertEquals("bind rejected: package_not_installed com.byd.launchermap", missing.error);
        assertFalse(missing.retryable);

        ClusterFullscreenProtocol.Result disabled = ClusterFullscreenProtocol.classifyBindFailure(
                true, PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER, false);
        assertEquals("bind rejected: package_disabled state=3", disabled.error);
        assertFalse(disabled.retryable);

        ClusterFullscreenProtocol.Result unresolved = ClusterFullscreenProtocol.classifyBindFailure(
                true, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, false);
        assertEquals("bind rejected: service_not_resolvable state=0", unresolved.error);
        assertFalse(unresolved.retryable);

        ClusterFullscreenProtocol.Result unexplained = ClusterFullscreenProtocol.classifyBindFailure(
                true, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, true);
        assertEquals("bind rejected: bind_returned_false state=1 resolvable=true", unexplained.error);
        assertTrue(unexplained.retryable);
    }
}
