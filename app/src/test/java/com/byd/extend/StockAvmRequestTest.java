package com.byd.extend;

import static org.junit.Assert.*;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.io.IOException;

public class StockAvmRequestTest {
    @Test public void piViewsKeepNativeIdsAndRejectMissingEquivalents() {
        assertEquals(Integer.valueOf(0), LegacyStockAvm.nativeView("VIEW_2D_FRONT", true));
        assertEquals(Integer.valueOf(4865), LegacyStockAvm.nativeView("VIEW_2D_REAR", false));
        assertEquals(Integer.valueOf(5), LegacyStockAvm.nativeView("VIEW_2D_REAR_WHEELS", true));
        assertEquals(Integer.valueOf(4882), LegacyStockAvm.nativeView("VIEW_3D_LEFT_FRONT", false));
        assertEquals(Integer.valueOf(22), LegacyStockAvm.nativeView("VIEW_3D_TOP", true));
        assertNull(LegacyStockAvm.nativeView("VIEW_2D_TOP_FULL", true));
        assertNull(LegacyStockAvm.nativeView("VIEW_2D_TOP_FULL", false));
        assertNull(LegacyStockAvm.nativeView("VIEW_CALI", true));
        assertEquals(5, LegacyStockAvm.viewpoint(StockAvmPreview.VIEW_REAR_DUAL, true));
        assertThrows(UnsupportedOperationException.class,
                () -> LegacyStockAvm.viewpoint(StockAvmPreview.horizontalViewpoint(1), true));
    }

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

    @Test public void activePiCalibrationIsScopedToTheObservedSongPlusProfile() {
        assertTrue(PiStockAvm.isSongPlus960p(
                new StockAvmPreview.Config(4, 243, 1280, 960, "ocean", "sa3ev", "sa3ev")));
        assertFalse(PiStockAvm.isSongPlus960p(
                new StockAvmPreview.Config(1, 243, 1280, 960, "ocean", "sa3ev", "sa3ev")));
        assertFalse(PiStockAvm.isSongPlus960p(
                new StockAvmPreview.Config(4, 243, 1920, 1300, "ocean", "sa3ev", "sa3ev")));
        assertFalse(PiStockAvm.isSongPlus960p(
                new StockAvmPreview.Config(4, 140, 1280, 960, "ocean", "hx", "hx")));
        assertFalse(PiStockAvm.isSongPlus960p(
                new StockAvmPreview.Config(1, 286, 1920, 1300, "ocean", "uked", "uked")));
    }

    @Test public void snapshotsCopyBothActiveParametersWithoutWritingToTheOemFiles() throws Exception {
        Path oem = temporary.newFolder().toPath();
        Path initial = temporary.newFolder().toPath();
        Path recalibrated = temporary.newFolder().toPath();
        byte[] param = {'a', 'b', 'c'};
        byte[] enparam = {0, -1, 3};
        Files.write(oem.resolve("param.txt"), param);
        Files.write(oem.resolve("enparam.txt"), enparam);

        String diagnostic = PiStockAvm.copyActiveParameters(oem, initial);
        assertTrue(diagnostic.contains("param.txt_sha256=ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"));
        assertArrayEquals(param, Files.readAllBytes(initial.resolve("param.txt")));
        assertArrayEquals(enparam, Files.readAllBytes(initial.resolve("enparam.txt")));

        byte[] updated = {7, 8};
        Files.write(initial.resolve("param.txt"), updated);
        assertArrayEquals(param, Files.readAllBytes(oem.resolve("param.txt")));
        Files.write(oem.resolve("param.txt"), updated);
        PiStockAvm.copyActiveParameters(oem, recalibrated);
        assertArrayEquals(updated, Files.readAllBytes(recalibrated.resolve("param.txt")));
        assertArrayEquals(enparam, Files.readAllBytes(recalibrated.resolve("enparam.txt")));
    }

    @Test public void incompleteActiveCalibrationRetainsTheMissingOemFileInTheDiagnostic() throws Exception {
        Path oem = temporary.newFolder().toPath();
        Path snapshot = temporary.newFolder().toPath();
        Files.write(oem.resolve("param.txt"), new byte[]{1});
        NoSuchFileException missing = assertThrows(NoSuchFileException.class,
                () -> PiStockAvm.copyActiveParameters(oem, snapshot));
        assertEquals(oem.resolve("enparam.txt").toString(), missing.getFile());
        assertFalse(Files.exists(snapshot.resolve("param.txt")));

        StockAvmPreview.StageException openFailure = new StockAvmPreview.StageException("initialize_pi",
                new PiStockAvm.ConfigurationException("Song Plus PI active calibration snapshot failed", missing));
        assertTrue(StockAvmShellProtocol.isPiConfigurationFailure(openFailure));
        String diagnostic = StockAvmShellProtocol.diagnostic(openFailure);
        assertTrue(diagnostic.contains("NoSuchFileException"));
        assertTrue(diagnostic.contains("enparam.txt"));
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
