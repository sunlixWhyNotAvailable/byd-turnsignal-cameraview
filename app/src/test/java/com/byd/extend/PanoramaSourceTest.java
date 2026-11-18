package com.byd.extend;

import org.junit.Test;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.Assert.*;

public final class PanoramaSourceTest {
    @Test public void recordedBindingsKeepHighFirstAndUseLowOnSongPlus() {
        for (int high : new int[]{0, 1}) {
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

    @Test public void indexedSizesRemainIndependentAndRestoreLegacyGeometryOnReset() {
        try {
            PanoramaViewSizes.update(0, 800, 480);
            PanoramaViewSizes.update(2, 1280, 960);
            assertEquals(480, PanoramaViewSizes.height(0));
            assertEquals(960, PanoramaViewSizes.height(2));
            assertEquals(1300, PanoramaViewSizes.height(3));
            long[] sizes = PanoramaViewSizes.snapshot();
            PanoramaViewSizes.clear();
            assertEquals(990, PanoramaViewSizes.height(0));
            PanoramaViewSizes.replace(sizes);
            assertEquals(1280, PanoramaViewSizes.width(2));
            assertThrows(IllegalArgumentException.class, () -> PanoramaViewSizes.replace(new long[]{42}));
        } finally { PanoramaViewSizes.clear(); }
    }
}
