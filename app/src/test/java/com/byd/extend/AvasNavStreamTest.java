package com.byd.extend;

import static org.junit.Assert.*;

import java.util.HashMap;
import java.util.Map;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, manifest = Config.NONE)
public final class AvasNavStreamTest {
    public static void deniedAbandon() {
        throw new SecurityException("NAV abandon denied");
    }

    @Test public void rejectedRouteDoesNotTreatFailedNavAbandonAsClean() throws Exception {
        AvasExteriorRoute route = new AvasExteriorRoute(org.robolectric.RuntimeEnvironment.getApplication(), null);
        // No paired OEM methods on Android 10. An absent method is not a failed invocation.
        route.release(null, null, AvasShellSettings.EXTERIOR_UNACQUIRED);
        org.robolectric.util.ReflectionHelpers.setField(route, "abandonNaviFocus",
                AvasNavStreamTest.class.getMethod("deniedAbandon"));
        java.lang.reflect.InvocationTargetException failure = assertThrows(
                java.lang.reflect.InvocationTargetException.class,
                () -> route.release(null, null, AvasShellSettings.EXTERIOR_UNACQUIRED));
        assertTrue(failure.getCause() instanceof SecurityException);
        assertEquals("NAV abandon denied", failure.getCause().getMessage());
    }

    public static final class DiLink3 {
        public static final int STREAM_NAVI = 14, STREAM_MUTE = 15;
        public static final int FLAG_NAVI_UE = 0x2000, FLAG_NAVI_GAODE_VEHICLE = 0x4000;
    }

    public static final class Sl07 {
        public static final int STREAM_NAVI = 15, STREAM_MUTE = 16;
        public static final int FLAG_NAVI_UE = 0x4000, FLAG_NAVI_GAODE_VEHICLE = 0x8000;
    }

    public static final class MuteOnly {
        public static final int STREAM_MUTE = 15;
    }

    private final Map<String, Object> selection = new HashMap<>();
    private String lookupError;

    private void log(String kind, Object... fields) {
        assertTrue(DiagnosticLogPolicy.shouldPersist(kind));
        if ("avas_nav_lookup_failed".equals(kind)) {
            lookupError = (String) fields[3];
            return;
        }
        assertEquals("avas_nav_stream", kind);
        for (int i = 0; i < fields.length; i += 2) selection.put((String) fields[i], fields[i + 1]);
    }

    @Test public void bothDiLink3VariantsUse14AndTheirOwnNavigationFlags() {
        AvasNavStream nav = AvasNavStream.resolve(DiLink3.class, DiLink3.class, DiLink3.class, this::log);
        assertEquals(14, nav.require());
        assertEquals("AudioManager", selection.get("nav_source"));
        assertEquals(15, selection.get("manager_mute"));
        assertTrue(AvasNavigationMonitor.isNavigation(nav, 0, 0, 0, 14));
        assertFalse(AvasNavigationMonitor.isNavigation(nav, 0, 7, 0, 15));
        assertTrue(AvasNavigationMonitor.isNavigation(nav, 0, 0, 0x2000, 3));
        assertTrue(AvasNavigationMonitor.isNavigation(nav, 0, 0, 0x4000, 3));
        assertFalse(AvasNavigationMonitor.isNavigation(nav, 0, 0, 0x8000, 3));
        nav = AvasNavStream.resolve(MuteOnly.class, DiLink3.class, DiLink3.class, this::log);
        assertEquals(14, nav.require());
        assertEquals("AudioSystem", selection.get("nav_source"));
    }

    @Test public void sl07KeepsNavigationAndOtherPlaybackSignals() {
        AvasNavStream nav = AvasNavStream.resolve(Sl07.class, Sl07.class, Sl07.class, this::log);
        assertEquals(15, nav.require());
        assertEquals(16, selection.get("system_mute"));
        assertNull(lookupError);
        assertTrue(AvasNavigationMonitor.isNavigation(nav, 0, 0, 0, 15));
        assertFalse(AvasNavigationMonitor.isNavigation(nav, 0, 7, 0, 16));
        assertTrue(AvasNavigationMonitor.isNavigation(nav, 0, 0, 0x8000, 3));
        assertFalse(AvasNavigationMonitor.isNavigation(nav, 0, 0, 0x2000, 3));
        assertTrue(AvasNavigationMonitor.isNavigation(nav, 12, 0, 0, 3));
        assertTrue(AvasNavigationMonitor.isNavigation(nav, 0, 6, 0, 3));
        assertTrue(AvasNavigationMonitor.isNavigation(nav, 0, 0, 0x20800, 3));
    }

    @Test public void fallbackRequiresNoKnownMuteCollision() {
        AvasNavStream fallback = AvasNavStream.resolve(Object.class, null, Object.class, this::log);
        assertEquals(15, fallback.require());
        assertEquals(0xc000, fallback.flags);
        assertEquals("fallback", selection.get("nav_source"));
        assertEquals("nav_unavailable", selection.get("reason"));
        assertTrue(lookupError.contains("NoSuchFieldException"));
        AvasNavStream blocked = AvasNavStream.resolve(Object.class, MuteOnly.class, DiLink3.class, this::log);
        assertFalse(blocked.available());
        assertThrows(IllegalStateException.class, blocked::require);
        assertEquals("fallback_is_mute", selection.get("reason"));
        assertFalse(AvasNavigationMonitor.isNavigation(blocked, 0, 0, 0, -1));
        assertThrows(IllegalStateException.class, () -> AvasNavStream.resolve(
                Sl07.class, MuteOnly.class, Sl07.class, this::log).require());
    }

    @Test public void restoreAfterSuccessOrFailureNeverUsesAnotherStreamsMarkers() throws Exception {
        AvasNavStream old = AvasNavStream.resolve(Sl07.class, Sl07.class, Sl07.class, this::log);
        AvasNavStream nav = AvasNavStream.resolve(DiLink3.class, DiLink3.class, DiLink3.class, this::log);
        assertEquals(AvasShellSettings.SAVED_NAV, old.savedKey(AvasShellSettings.SAVED_NAV));
        assertEquals(AvasShellSettings.SAVED_MUTE, old.savedKey(AvasShellSettings.SAVED_MUTE));
        String volumeKey = nav.savedKey(AvasShellSettings.SAVED_NAV);
        String muteKey = nav.savedKey(AvasShellSettings.SAVED_MUTE);
        Map<String, Integer> saved = new HashMap<>();
        saved.put(AvasShellSettings.SAVED_NAV, 8);
        saved.put(AvasShellSettings.SAVED_MUTE, 0);
        for (boolean audition : new boolean[]{false, true}) {
            int[] volume = {5};
            boolean[] muted = {true};
            AvasNavVolumePolicy.capture(() -> muted[0], () -> volume[0], () -> 0,
                    v -> saved.put(muteKey, v), v -> saved.put(volumeKey, v));
            AvasNavVolumePolicy.IntWrite write = v -> { volume[0] = v; muted[0] = false; };
            if (audition) write.set(12);
            else AvasNavVolumePolicy.cap(write, () -> volume[0]);
            assertEquals(audition ? 12 : 1, volume[0]);
            AvasNavVolumePolicy.Action restore = () -> AvasNavVolumePolicy.restore(
                    saved.get(volumeKey), saved.get(muteKey),
                    write, () -> saved.remove(volumeKey),
                    () -> muted[0], v -> muted[0] = v, () -> saved.remove(muteKey));
            if (audition) {
                assertThrows(IllegalStateException.class, () -> AvasNavVolumePolicy.restore(
                        saved.get(volumeKey), saved.get(muteKey),
                        v -> { throw new IllegalStateException("volume write rejected"); },
                        () -> saved.remove(volumeKey), () -> muted[0], v -> muted[0] = v,
                        () -> saved.remove(muteKey)));
            }
            restore.run();
            assertEquals(5, volume[0]);
            assertTrue(muted[0]);
            assertEquals(2, saved.size());
            assertEquals(Integer.valueOf(8), saved.get(AvasShellSettings.SAVED_NAV));
            assertEquals(Integer.valueOf(0), saved.get(AvasShellSettings.SAVED_MUTE));
        }
    }

    @Test public void unknownMutedVolumeStopsBeforeChangingEitherMarker() {
        Exception denied = new SecurityException("getLastAudibleStreamVolume");
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> AvasNavVolumePolicy.capture(() -> true, () -> { throw denied; }, () -> 0,
                        v -> fail("stored mute"), v -> fail("stored volume")));
        assertSame(denied, failure.getCause());
    }
}
