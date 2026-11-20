package com.byd.extend;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.io.FileNotFoundException;
import org.junit.Test;

public final class ReverseSteeringModelConfigTest {

    @Test
    public void piCameraTypesMatchInstalledOemPropertyMappings() {
        assertEquals(1, LegacyStockAvm.cameraType("SONY_19"));
        assertEquals(8, LegacyStockAvm.cameraType("OV_0X1F"));
        assertEquals(3, LegacyStockAvm.cameraType("TVI"));
        assertEquals(4, LegacyStockAvm.cameraType("AHD"));
        assertEquals(10, LegacyStockAvm.cameraType("SC120AT_960"));
        assertEquals(11, LegacyStockAvm.cameraType("LIUBU_BF314C_960"));
        assertEquals(12, LegacyStockAvm.cameraType("JUNGE_0X1F_960"));
        assertEquals(1, LegacyStockAvm.cameraType(""));
        assertEquals(1, LegacyStockAvm.cameraType("unrecognized"));
        assertEquals(0, LegacyStockAvm.cameraParameterType("OV_480P_01"));
        assertEquals(1, LegacyStockAvm.cameraParameterType("OV_480P_02"));
        assertEquals(0, LegacyStockAvm.cameraParameterType(""));
    }

    @Test
    public void piCsvSelectsExactModelAndRejectsMissingOrMalformedBounds() {
        // Columns/values from the installed AutoVideo PI config.csv, trimmed to relevant rows.
        String csv = "Type,def,mars,sa3e\r\nSteeringWheelMax,474.54,514,536.6\r\n";
        java.util.Map<String, String> raw = new java.util.LinkedHashMap<>();
        ReverseSteeringModelConfig.Bounds bounds = LegacyStockAvm.steeringBounds(csv, "sa3e", raw);
        assertEquals(-536.6f, bounds.minimumDegrees, 0.001f);
        assertEquals(536.6f, bounds.maximumDegrees, 0.001f);
        assertEquals("sa3e", raw.get("Type"));
        assertThrows(IllegalArgumentException.class, () -> LegacyStockAvm.steeringBounds(csv, "unknown", raw));
        assertThrows(IllegalArgumentException.class, () -> LegacyStockAvm.steeringBounds(
                "Type,mars,mars\nSteeringWheelMax,514,520", "mars", raw));
        assertThrows(IllegalArgumentException.class, () -> LegacyStockAvm.steeringBounds(
                "Type,mars\nSteeringWheelMax,NaN", "mars", raw));
    }

    @Test
    public void piRearOutputUsesDocumentedLandscapeAndPortraitLayouts() {
        assertEquals(5, LegacyStockAvm.viewpoint(StockAvmPreview.VIEW_REAR_DUAL, true));
        assertEquals(4869, LegacyStockAvm.viewpoint(StockAvmPreview.VIEW_REAR_DUAL, false));
        assertEquals(5, LegacyStockAvm.viewpoint(StockAvmPreview.VIEW_REAR_LEFT, true));
        assertThrows(UnsupportedOperationException.class, () -> LegacyStockAvm.viewpoint(
                StockAvmPreview.VIEW_REAR_LEFT_CLAIRVOYANCE, true));
    }

    @Test
    public void missingOrDeniedMarkerUsesBydFallbackForExactUge201Model() throws Exception {
        ReverseSteeringModelConfig.RendererResolution result = resolve(
                "denied", "", "uge", "uge", 201);

        assertEquals("BYD", result.renderer);
        assertEquals("oem_model_fallback", result.source);
        assertEquals("denied", result.markerStatus);

        ReverseSteeringModelConfig.RendererResolution missing = resolve(
                "missing", "", "uge", "uge", 201);
        assertEquals("BYD", missing.renderer);
        assertEquals("oem_model_fallback", missing.source);
        assertEquals("missing", missing.markerStatus);
    }

    @Test
    public void explicitSupportedMarkerPrecedesKnownModelFallback() throws Exception {
        for (String renderer : new String[]{"TS", "BYD"}) {
            ReverseSteeringModelConfig.RendererResolution result = resolve(
                    "ok", renderer, "uge", "uge", 201);
            assertEquals(renderer, result.renderer);
            assertEquals("marker", result.source);
        }
    }

    @Test
    public void existingKnownModelFallbacksRemainAvailable() throws Exception {
        assertFallback("shh", "shh", 235);
        assertFallback("uked", "uked", 286);
    }

    @Test
    public void ambiguousAndUnsupportedMarkersRemainRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> resolve("ambiguous", "", "uge", "uge", 201));
        assertThrows(IllegalArgumentException.class,
                () -> resolve("ok", "TS BYD", "uge", "uge", 201));
        assertThrows(IllegalArgumentException.class,
                () -> resolve("ok", "PI", "uge", "uge", 201));
        assertThrows(IllegalArgumentException.class,
                () -> resolve("unknown-status", "", "uge", "uge", 201));
    }

    @Test
    public void unknownAndNearMatchModelsKeepTheirMarkerFailures() {
        assertThrows(SecurityException.class,
                () -> resolve("denied", "", "other", "other", 999));
        assertThrows(FileNotFoundException.class,
                () -> resolve("missing", "", "other", "other", 999));
        assertThrows(SecurityException.class,
                () -> resolve("denied", "", "uge", "other", 201));
        assertThrows(SecurityException.class,
                () -> resolve("denied", "", "uge", "uge", 200));
        assertThrows(SecurityException.class,
                () -> resolve("denied", "", "other", "uge", 201));
    }

    private static void assertFallback(String carType, String subCarType, int modelValue)
            throws Exception {
        ReverseSteeringModelConfig.RendererResolution result = resolve(
                "missing", "", carType, subCarType, modelValue);
        assertEquals("BYD", result.renderer);
        assertEquals("oem_model_fallback", result.source);
    }

    private static ReverseSteeringModelConfig.RendererResolution resolve(
            String status, String renderer, String carType, String subCarType, int modelValue)
            throws Exception {
        return ReverseSteeringModelConfig.resolveRenderer(
                new ReverseSteeringModelConfig.RendererMarker(status, renderer, "/marker", "test"),
                carType, subCarType, carType + "/" + subCarType, modelValue);
    }
}
