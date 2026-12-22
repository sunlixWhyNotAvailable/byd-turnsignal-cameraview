package com.byd.extend;

import org.junit.Test;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.Assert.*;

public final class PanoramaSourceTest {
    @Test public void measureOnlyAmbiguousHighInputsOnAndroid10() {
        assertTrue(PanoramaSource.needsSurfaceMeasurement(29, "pano_h", -1, -1));
        assertTrue(PanoramaSource.needsSurfaceMeasurement(29, "pano_h", 5120, 960));
        assertFalse(PanoramaSource.needsSurfaceMeasurement(29, "pano_h", 7680, 1300));
        assertFalse(PanoramaSource.needsSurfaceMeasurement(29, "pano_l", 5120, 960));
        assertFalse(PanoramaSource.needsSurfaceMeasurement(29, "unknown", -1, -1));
        assertFalse(PanoramaSource.needsSurfaceMeasurement(32, "pano_h", -1, -1));
        assertTrue(PanoramaSource.confirmedDirectionalSize(1280, 960));
        assertFalse(PanoramaSource.confirmedDirectionalSize(640, 960));
        assertFalse(PanoramaSource.confirmedDirectionalSize(1920, 1300));
        assertFalse(PanoramaSource.confirmedDirectionalSize(0, 0));
    }

    @Test public void confirmedStripKeepsRealDirectionalWidth() {
        assertEquals(1280, PanoramaSource.directionalWidth("pano_l", 5120, 960));
        assertEquals(1920, PanoramaSource.directionalWidth("pano_h", 7680, 1300));
        assertEquals(1920, PanoramaSource.directionalWidth("pano_h", -1, -1));
        assertEquals(0, PanoramaSource.directionalWidth("unclassified", 5120, 960));
        assertEquals(0, PanoramaSource.directionalWidth("pano_l", 320, 960));
    }

    @Test public void negotiatesOemCameraOrderAndNv12Size() {
        MotionInputLayout low = MotionInputLayout.resolve("pano_l", 5120, 960, "", "supplier", "SM7325");
        assertEquals(3124, low.index);
        assertEquals(7372800, low.width * low.height * 3 / 2);
        for (MotionInputLayout layout : new MotionInputLayout[]{
                MotionInputLayout.resolve("pano_l", 5120, 960, "", "supplier", "7325L"),
                MotionInputLayout.resolve("pano_l", 5120, 960, "same", "same", ""),
                MotionInputLayout.resolve("pano_l", 5120, 960, "", "", "")}) {
            assertSame(MotionInputLayout.LOW_DOMAIN, layout);
        }
        MotionInputLayout high = MotionInputLayout.resolve("pano_h", 7680, 1300, "", "", "");
        assertEquals(4123, high.index);
        assertEquals(14976000, high.width * high.height * 3 / 2);
        for (MotionInputLayout layout : MotionInputLayout.values())
            assertSame(layout, MotionInputLayout.decode(layout.wireValue()));
        assertThrows(IllegalStateException.class, () -> MotionInputLayout.resolve("unclassified", 5120, 960, "", "", ""));
    }

    @Test public void recordedBindingsKeepHighFirstAndUseLowOnSongPlus() {
        for (int high : new int[]{0, 1, 3}) {
            PanoramaSource source = PanoramaSource.select(Map.of("pano_l", -1, "pano_h", high), Set.of(), Map.of());
            assertEquals("pano_h", source.tag);
            assertEquals(high, source.id);
            assertEquals(high, PanoramaSource.select(Map.of("pano_l", 3, "pano_h", high), Set.of(), Map.of()).id);
        }
        PanoramaSource song = PanoramaSource.select(Map.of("rear", 0, "pano_l", 1, "pano_h", -1), Set.of(),
                PanoramaSource.propertyIds("rear:0;pano_l:1"));
        assertTrue(song.shared());
        assertEquals("pano_l", song.tag);
        assertEquals(1, song.id);
        PanoramaSource unsafe = PanoramaSource.select(Map.of("pano_h", 10000, "pano_l", 1), Set.of(), Map.of());
        assertTrue(CameraHelperMain.isUnsafeBmmCameraId(unsafe.id));
    }

    @Test public void acceptsNamedAndRoleBoundAliasesOnlyWithUnambiguousOemId() {
        Map<String, Set<Integer>> props = PanoramaSource.propertyIds("rear:0;pano_m:2", "pano_m:2");
        assertTrue(PanoramaSource.candidates(List.of("pano_m", "rear"), Set.of(), props.keySet()).contains("pano_m"));
        assertEquals(2, PanoramaSource.select(Map.of("pano_m", 2), Set.of(), props).id);
        assertEquals("x_camera_x", PanoramaSource.select(Map.of("x_camera_x", 3), Set.of("x_camera_x"), Map.of()).tag);
        assertEquals(2, PanoramaSource.select(Map.of("pano_m", 2, "other", 2), Set.of("other"), props).id);
        assertThrows(IllegalStateException.class, () -> PanoramaSource.select(Map.of("x_camera_x", 3), Set.of(), Map.of()));
        assertThrows(IllegalStateException.class, () -> PanoramaSource.select(Map.of("pano_m", -1), Set.of(), props));
        assertThrows(IllegalStateException.class, () -> PanoramaSource.select(Map.of("pano_m", 3), Set.of(), props));
        assertThrows(IllegalStateException.class, () -> PanoramaSource.select(
                Map.of("pano_m", 2, "pano_b", 3), Set.of(), props));
        assertFalse(PanoramaSource.select(Map.of("pano_apa_variant", 4, "apa", 1), Set.of(), Map.of()).shared());
    }

    @Test public void freshProcessUsesLegacyGeometryUntilFirstMeasurement() throws Exception {
        try (java.net.URLClassLoader loader = new java.net.URLClassLoader(new java.net.URL[]{
                PanoramaViewSizes.class.getProtectionDomain().getCodeSource().getLocation()}, null)) {
            Class<?> fresh = loader.loadClass(PanoramaViewSizes.class.getName());
            assertEquals(990, fresh.getMethod("height", int.class).invoke(null, 0));
            assertEquals(1300, fresh.getMethod("height", int.class).invoke(null, 3));
        }
    }

    @Test public void indexedSizesRetainLastGeometryWhenMeasurementsExpire() {
        try {
            PanoramaViewSizes.update(0, 800, 480);
            PanoramaViewSizes.update(2, 1280, 960);
            assertEquals(480, PanoramaViewSizes.height(0));
            assertEquals(960, PanoramaViewSizes.height(2));
            assertTrue(PanoramaViewSizes.measured(0) != 0);
            long[] sizes = PanoramaViewSizes.snapshot();
            PanoramaViewSizes.clear();
            assertEquals(0L, PanoramaViewSizes.measured(0));
            assertEquals(0L, PanoramaViewSizes.measured(2));
            assertEquals(480, PanoramaViewSizes.height(0));
            assertEquals(960, PanoramaViewSizes.height(2));
            PanoramaViewSizes.replace(sizes);
            assertEquals(1280, PanoramaViewSizes.width(2));
            assertThrows(IllegalArgumentException.class, () -> PanoramaViewSizes.replace(new long[]{42}));
        } finally { PanoramaViewSizes.clear(); }
    }
}
