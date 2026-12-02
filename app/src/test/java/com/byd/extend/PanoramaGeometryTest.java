package com.byd.extend;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 32, application = android.app.Application.class)
public class PanoramaGeometryTest {
    @Test public void expiryKeepsEffectiveGeometryAndBindingsRemapPhysicalMeasurements() {
        long[] physical = {0, packed(2560, 1920), packed(1920, 1080), 0, packed(1280, 960)};
        long[] mapped = CameraHelperMain.HelperBinder.remapSizes(physical, CameraChannelBindings.decode("2134"));
        assertEquals(physical[2], mapped[1]);
        assertEquals(physical[1], mapped[2]);
        PanoramaViewSizes.replace(mapped);
        PanoramaViewSizes.clear();
        assertEquals(0, PanoramaViewSizes.measured(2));
        assertEquals(2560, PanoramaViewSizes.width(2));
        assertEquals(1920, PanoramaViewSizes.height(2));
        PanoramaViewSizes.replace(new long[5]);
        assertEquals(2560, PanoramaViewSizes.width(2));
        PanoramaViewSizes.update(2, 1920, 1080);
        assertEquals(1080, PanoramaViewSizes.height(2));
    }

    @Test public void resizeAndPreparedMeshUseCurrentIndexedFrameDimensions() {
        PanoramaViewSizes.update(2, 2560, 1920);
        float ratio = DirectCameraCrop.heightPerWidth(DirectCameraCrop.ASPECT_SIXTEEN_NINE, 2);
        DirectCameraCrop crop = DirectCameraCrop.of(.1f, .1f, .4f, .4f * ratio,
                DirectCameraCrop.ASPECT_SIXTEEN_NINE);
        DirectCameraCrop resized = crop.resize(DirectCameraCrop.EDGE_RIGHT, .1f, 0, 2);
        assertEquals(16f / 9, resized.outputAspect(2), .00001f);
        CameraShellProtocol.OverlaySpec spec = new CameraShellProtocol.OverlaySpec(
                CameraProfile.REAR_LEFT, 1, CameraDisplayTarget.TABLET, 720, 440, 0, 0,
                crop.left, crop.top, crop.width, crop.height, crop.aspectMode, 0, 0, 0,
                CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_LEFT));
        assertArrayEquals(BlindSpotCameraView.finalBufferSizeForPane(720, 440, spec.bufferQuality,
                crop, 2560, 1920), CameraMeshPreparation.meshSize(spec));
    }

    private static long packed(int w, int h) { return ((long) w << 32) | h; }
}
