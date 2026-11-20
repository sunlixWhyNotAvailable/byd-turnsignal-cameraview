package com.byd.extend;

import static org.junit.Assert.*;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import java.nio.file.Files;
import java.io.IOException;

public class StockAvmRequestTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void songPlusPiFallbackHonorsTheMarkerAndNativeRearView() {
        StockAvmPreview.Config song = new StockAvmPreview.Config(4, 243, 1280, 960, "ocean", "sa3ev", "sa3ev");
        StockAvmPreview.Config legacy = new StockAvmPreview.Config(1, 286, 1920, 1300, "ocean", "uked", "uked");
        for (String status : new String[]{"missing", "denied"}) {
            ReverseSteeringModelConfig.RendererMarker marker = new ReverseSteeringModelConfig.RendererMarker(status, "", "", "");
            assertTrue(song.usesPiRenderer(marker));
            assertFalse(legacy.usesPiRenderer(marker));
        }
        for (String renderer : new String[]{"TS", "BYD", "unknown"})
            assertFalse(song.usesPiRenderer(new ReverseSteeringModelConfig.RendererMarker("ok", renderer, "", "")));
        assertTrue(legacy.usesLegacyTsRenderer());
        assertTrue(song.usesPiRenderer(new ReverseSteeringModelConfig.RendererMarker("ok", "PI", "", "")));
        assertEquals(1, PiStockAvm.nativeView(StockAvmPreview.horizontalViewpoint(3), true));
        assertEquals(4865, PiStockAvm.nativeView(StockAvmPreview.horizontalViewpoint(3), false));
        assertEquals(5, PiStockAvm.nativeView(StockAvmPreview.VIEW_REAR_DUAL, true));
    }

    @Test public void stockSdkNameTakesPriorityOnSealAndExistingModels() throws Exception {
        StockAvmPreview.Config seal = new StockAvmPreview.Config(4, 140, 1280, 960, "ocean", "hx", "hx");
        StockAvmPreview.Config legacy = new StockAvmPreview.Config(1, 286, 1920, 1300, "ocean", "uked", "uked");
        for (String name : new String[]{"TS", "PI", "BYD"}) {
            assertEquals(name, seal.stockRenderer(name, null).renderer);
            assertEquals("oem_sdk", legacy.stockRenderer(name, null).source);
        }
        assertEquals("TS", legacy.stockRenderer(null, null).renderer);
        assertThrows(IllegalStateException.class, () -> seal.stockRenderer("APA", null));
    }

    @Test public void cancellationBeforeDispatchPreventsRemoteOpen() {
        TurnSignalController.StockAvmOpenState request =
                new TurnSignalController.StockAvmOpenState(1, true);
        request.cancel();
        assertFalse(request.beginRemoteOpen());
        assertFalse(request.remoteOpenAttempted());
        TurnSignalController.StockAvmOpenState successor =
                new TurnSignalController.StockAvmOpenState(2, true);
        assertTrue(successor.beginRemoteOpen());
        assertTrue(successor.remoteOpenAttempted());
    }

    @Test public void cancellationAfterDispatchStillRequiresRemoteCleanup() {
        TurnSignalController.StockAvmOpenState request =
                new TurnSignalController.StockAvmOpenState(1, true);
        assertTrue(request.beginRemoteOpen());
        request.cancel();
        assertTrue(request.remoteOpenAttempted());
        assertFalse(request.beginRemoteOpen());
        assertTrue(request.remoteOpenAttempted());
    }

    @Test public void diagnosticPreservesActualFileFailureAndStage() throws Exception {
        try {
            Files.readAllBytes(temporary.getRoot().toPath().resolve("missing-startup.log"));
            fail("reading a missing file must fail");
        } catch (IOException failure) {
            StockAvmPreview.StageException stage =
                    new StockAvmPreview.StageException("read_startup_log", failure);
            String diagnostic = StockAvmShellProtocol.diagnostic(stage);
            assertSame(failure, stage.getCause());
            assertEquals("read_startup_log", stage.stage);
            assertTrue(diagnostic.contains(failure.getClass().getName()));
            assertTrue(diagnostic.contains("missing-startup.log"));
            assertTrue(diagnostic.contains("Caused by:"));
            assertTrue(diagnostic.contains("diagnosticPreservesActualFileFailureAndStage"));
        }
    }
}
