package com.byd.extend;

import android.content.Context;
import android.os.Bundle;
import android.os.Parcel;
import android.provider.Settings;
import java.util.ArrayList;
import java.util.Arrays;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

/** Real metadata codec/validation and Context delegation; does not simulate an OEM camera. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, manifest = Config.NONE)
public final class LegacyCameraMapTest {
    public static final class DolphinInfo {
        static int mRearCameraId, mFrontCameraId, mDmsCameraId, mFaceCameraId, mRFCameraId,
                mRVSCameraId, mPanoCameraHId, mPanoCameraLId, mPanoCameraAPAId, mBYDAPACameraId,
                mD954HMainCameraId, mD954HSubCameraId, mD954LMainCameraId, mD954LSubCameraId;
        static ArrayList<String> mValidCamera;
        public static int getCameraNumbers() { return 1; }
        public static int getCameraId(String tag) { return "pano_h".equals(tag) ? mPanoCameraHId : -1; }
        public static boolean isValidCamera(int id) { return id == 2; }
    }

    public static final class CargoInfo {
        static int mRearCameraId, mFrontCameraId, mDmsCameraId, mFaceCameraId, mRFCameraId,
                mRVSCameraId, mPanoCameraHId, mPanoCameraLId, mPanoCameraAPAId, mBYDAPACameraId,
                mD954HMainCameraId, mD954HSubCameraId, mD954LMainCameraId, mD954LSubCameraId,
                mCargoCameraId;
        static ArrayList<String> mValidCamera;
        public static int getCameraId(String tag) {
            return "cargo".equals(tag) ? mCargoCameraId : mPanoCameraHId;
        }
        public static boolean isValidCamera(int id) { return id == 2 || id == 3; }
    }

    public static final class InvalidInfo {
        static String mRearCameraId;
    }

    @Test public void missingOrMalformedRequiredCacheFieldsStopMetadataRetries() {
        Bundle ids = new Bundle();
        ids.putInt("pano_h", 2);
        assertTrue(assertThrows(OemCameraApi.UnsupportedApi.class,
                () -> OemCameraApi.installMetadata(Object.class, ids)).getCause() instanceof NoSuchFieldException);
        assertTrue(assertThrows(OemCameraApi.UnsupportedApi.class,
                () -> OemCameraApi.installMetadata(InvalidInfo.class, ids)).getCause()
                instanceof LegacyCameraMap.UnsupportedLayout);
    }

    @Test public void installsDolphinMapAndStillValidatesActiveCamera() throws Exception {
        DolphinInfo.mPanoCameraHId = 2;
        Bundle ids = LegacyCameraMap.read(DolphinInfo.class);
        assertFalse(ids.containsKey("cargo"));
        DolphinInfo.mPanoCameraHId = -1;
        DolphinInfo.mRearCameraId = 42;
        LegacyCameraMap.install(DolphinInfo.class, ids);
        assertEquals(2, DolphinInfo.mPanoCameraHId);
        assertEquals(-1, DolphinInfo.mRearCameraId);
        assertEquals(Arrays.asList("pano_h"), DolphinInfo.mValidCamera);
        ids.putInt("pano_h", 8);
        assertThrows(IllegalStateException.class, () -> LegacyCameraMap.install(DolphinInfo.class, ids));
    }

    @Test public void cargoIsClearedOnOlderBuildsAndRequiredWhenAdvertised() throws Exception {
        Bundle ids = new Bundle();
        ids.putInt("pano_h", 2);
        ids.putInt("cargo", 3);
        LegacyCameraMap.install(CargoInfo.class, ids);
        assertEquals(3, CargoInfo.mCargoCameraId);
        assertEquals(Arrays.asList("pano_h", "cargo"), CargoInfo.mValidCamera);
        DolphinInfo.mRearCameraId = 42;
        NoSuchFieldException error = assertThrows(NoSuchFieldException.class,
                () -> LegacyCameraMap.install(DolphinInfo.class, ids));
        assertTrue(error.getMessage().contains("mCargoCameraId"));
        assertEquals(42, DolphinInfo.mRearCameraId);
        ids.remove("cargo");
        LegacyCameraMap.install(CargoInfo.class, ids);
        assertEquals(-1, CargoInfo.mCargoCameraId);
        assertEquals(Arrays.asList("pano_h"), CargoInfo.mValidCamera);
        assertThrows(IllegalStateException.class, () -> LegacyCameraMap.install(InvalidInfo.class, ids));
        assertThrows(NoSuchFieldException.class, () -> LegacyCameraMap.install(Object.class, ids));
    }

    public static final class CountryStatus {
        static boolean initialized;
        public static void initCountryCode() { initialized = true; }
        public static String getCountryCode() {
            assertTrue(initialized);
            return "UA";
        }
    }

    public static final class CountryPano {
        String code;
        final NoSuchMethodException failure = new NoSuchMethodException("inside OEM method");
        public void setCountryCode(String value) throws NoSuchMethodException {
            if (code != null) throw failure;
            code = value;
        }
    }

    @Test public void piSkipsOnlyTheEntirelyAbsentApiAndPreservesInvocationFailures() throws Exception {
        LegacyStockAvm.applyCountryCode(Object.class, new Object());
        CountryStatus.initialized = false;
        assertThrows(NoSuchMethodException.class,
                () -> LegacyStockAvm.applyCountryCode(CountryStatus.class, new Object()));
        assertFalse(CountryStatus.initialized);
        CountryPano pano = new CountryPano();
        assertThrows(NoSuchMethodException.class,
                () -> LegacyStockAvm.applyCountryCode(Object.class, pano));
        LegacyStockAvm.applyCountryCode(CountryStatus.class, pano);
        assertEquals("UA", pano.code);
        assertSame(pano.failure, assertThrows(NoSuchMethodException.class,
                () -> LegacyStockAvm.applyCountryCode(CountryStatus.class, pano)));
    }

    @Test public void piSnapshotSurvivesBothIpcHopsWithoutModelOrHandednessLoss() {
        StockAvmPreview.Config original = new StockAvmPreview.Config(1, 141, 1280, 960,
                "legacy_pi", "ha2hj", "ha2hj");
        String[] colors = {"def", "white", "grey"};
        original.legacyPi = new LegacyStockAvm.Snapshot("/system/app/AutoVideo/AutoVideo.apk:123:7",
                "/model_right", true, colors);
        colors[1] = "changed";
        StockAvmPreview.Config decoded = original;
        for (int hop = 0; hop < 2; hop++) {
            Parcel parcel = Parcel.obtain();
            try {
                decoded.writeToParcel(parcel); parcel.setDataPosition(0);
                decoded = StockAvmPreview.Config.readFromParcel(parcel);
                assertEquals(0, parcel.dataAvail());
            } finally { parcel.recycle(); }
        }
        assertEquals(original.detail(), decoded.detail());
        assertEquals(original.legacyPi.oemIdentity, decoded.legacyPi.oemIdentity);
        assertEquals("/model_right", decoded.legacyPi.resourceSuffix);
        assertTrue(decoded.legacyPi.threeD);
        assertArrayEquals(new String[]{"def", "white", "grey"}, decoded.legacyPi.colors);

        StockAvmPreview.Config modern = new StockAvmPreview.Config(1, 286, 1280, 960,
                "dynasty", "uked", "uked");
        modern.intrinsic = "calibration";
        Parcel parcel = Parcel.obtain();
        try {
            modern.writeToParcel(parcel); parcel.setDataPosition(0);
            StockAvmPreview.Config reopened = StockAvmPreview.Config.readFromParcel(parcel);
            assertNull(reopened.legacyPi);
            assertEquals("calibration", reopened.intrinsic);
            assertEquals(0, parcel.dataAvail());
        } finally { parcel.recycle(); }
    }

    @Test public void piSnapshotRejectsUnsafePathsAndMalformedWireInput() {
        assertThrows(IllegalArgumentException.class, () -> new LegacyStockAvm.Snapshot(
                "oem", "/../other", true, new String[]{"def", "white"}));
        assertThrows(IllegalArgumentException.class, () -> new LegacyStockAvm.Snapshot(
                "oem", "", true, new String[]{"def", "../white"}));
        Parcel parcel = Parcel.obtain();
        try {
            parcel.writeString("oem"); parcel.writeString(""); parcel.writeInt(1);
            parcel.writeInt(Integer.MAX_VALUE); parcel.setDataPosition(0);
            assertThrows(IllegalArgumentException.class, () -> LegacyStockAvm.Snapshot.readFromParcel(parcel, 960));
        } finally { parcel.recycle(); }
    }

    @Test public void dolphinProfileFollowsAutoVideoBoardAndSensorOrder() {
        String regular = "pano_h:0,pano_l:1";
        assertTrue(LegacyPiProfile.target(1, "stf", "stfb"));
        assertFalse(LegacyPiProfile.target(5, "stf", "stfb"));
        assertFalse(LegacyPiProfile.target(1, "ha2hj", "ha2hj"));
        assertFalse(LegacyPiProfile.target(1, "sa3ev", "sa3ev"));
        assertFalse(LegacyPiProfile.supported(getClass().getClassLoader()));
        assertThrows(IllegalArgumentException.class, () -> LegacyPiProfile.resolve("", "", ""));
        String[] names = {"SONY_19_720", "OV_0X1F_720", "SONY_19_960", "OV_0X1F_960", ""};
        int[] types = {1, 2, 7, 8, 1};
        int[] heights = {720, 720, 960, 960, 720};
        for (int i = 0; i < names.length; i++) {
            LegacyPiProfile profile = LegacyPiProfile.resolve(regular, names[i], "OV_480P_01");
            assertEquals(types[i], profile.cameraType);
            assertEquals(heights[i], profile.height);
            assertEquals(0, profile.parameterType);
        }
        String[] ahd = {"OV_0X1F_720", "TVI", "AHD_0X1F_GD_L1", "AHD_120AT_BYD_L1",
                "AHD_120AT_HK_L1", "OV_0X1F_960"};
        int[] ahdTypes = {2, 3, 4, 5, 6, 5};
        for (int i = 0; i < ahd.length; i++) {
            LegacyPiProfile profile = LegacyPiProfile.resolve(regular + ",vc0", ahd[i], "OV_480P_02");
            assertEquals(ahdTypes[i], profile.cameraType);
            assertEquals(960, profile.height);
            assertEquals(1, profile.parameterType);
        }
        assertEquals(8, LegacyStockAvm.cameraType("OV_0X1F"));
        assertEquals(10, LegacyStockAvm.cameraType("SC120AT_960"));
    }

    @Test public void dolphinProfileSurvivesGuardAndAvmAndRejectsInconsistentMessages() {
        assertEquals("protocol_mismatch", TurnSignalShellProtocol.compatibilityError(75, BuildConfig.VERSION_CODE));
        assertEquals(TurnSignalShellProtocol.VERSION, HelperRegistration.GUARD.version);
        assertEquals(16, HelperRegistration.AVM.version);
        for (String camera : new String[]{"OV_0X1F_720", "SONY_19_960"}) {
            LegacyPiProfile profile = LegacyPiProfile.resolve("pano_h", camera, "OV_480P_02");
            StockAvmPreview.Config config = new StockAvmPreview.Config(1, 54, 1280, profile.height,
                    "legacy_pi", "stf", "stfb");
            config.legacyPi = new LegacyStockAvm.Snapshot("oem", "/fpv", true,
                    new String[]{"white", "black"}, profile);
            for (int hop = 0; hop < 2; hop++) {
                Parcel wire = Parcel.obtain();
                try {
                    config.writeToParcel(wire);
                    wire.writeInt(1234);
                    wire.setDataPosition(0);
                    config = StockAvmPreview.Config.readFromParcel(wire);
                    assertEquals(1234, wire.readInt());
                    assertEquals(profile.height, config.panoHeight);
                    assertEquals(profile.cameraType, config.legacyPi.profile.cameraType);
                    assertEquals(1, config.legacyPi.profile.parameterType);
                } finally { wire.recycle(); }
            }
            StockAvmPreview.Config wrong = new StockAvmPreview.Config(1, 141, 1280, profile.height,
                    "legacy_pi", "ha2hj", "ha2hj");
            wrong.legacyPi = config.legacyPi;
            assertThrows(IllegalArgumentException.class, wrong::validate);
        }
        assertThrows(IllegalArgumentException.class, () -> new LegacyPiProfile(720, 7, 0));
        assertThrows(IllegalArgumentException.class, () -> new LegacyPiProfile(960, 8, 2));
    }

    @Test public void cameraPropertiesResolveOnceForTheAppAndItsExport() throws Exception {
        org.robolectric.shadows.ShadowSystemProperties.override("vehicle.config.cam_sort", "pano_h:1");
        org.robolectric.shadows.ShadowSystemProperties.override("vehicle.config.pano_cam", "SONY_19_720");
        org.robolectric.shadows.ShadowSystemProperties.override("vehicle.config.pano_l_cam", "OV_480P_02");
        java.util.Map<String, String> report = new java.util.LinkedHashMap<>();
        LegacyPiProfile profile = LegacyPiProfile.read(report);
        assertEquals(720, profile.height);
        assertEquals(1, profile.cameraType);
        assertEquals(1, profile.parameterType);
        assertEquals("resource_pi/stf/720P", report.get("resource"));
        assertEquals("SONY_19_720", report.get("vehicle.config.pano_cam"));
        assertEquals("1280x720", report.get("resolution"));
        assertEquals("1", report.get("parameter_type"));
    }

    @Test public void piCalibrationFallbackIsLimitedToMissingDirectoryOrDolphinAccessDenial() throws Exception {
        java.io.IOException denied = new java.io.IOException(new android.system.ErrnoException(
                "open", android.system.OsConstants.EACCES));
        java.io.IOException missing = new java.io.IOException(new android.system.ErrnoException(
                "stat", android.system.OsConstants.ENOENT));
        for (boolean directory : new boolean[]{true, false}) {
            assertTrue(LegacyStockAvm.usePackagedParameters(denied, directory, true));
            assertFalse(LegacyStockAvm.usePackagedParameters(denied, directory, false));
            assertEquals(directory, LegacyStockAvm.usePackagedParameters(missing, directory, false));
            assertFalse(LegacyStockAvm.usePackagedParameters(new java.io.IOException("empty"), directory, true));
        }
        byte[] bytes = new byte[112];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) i;
        assertArrayEquals(bytes, LegacyStockAvm.readOptics(new java.io.ByteArrayInputStream(bytes), "source"));
        for (int size : new int[]{0, 111, 113}) {
            assertThrows(java.io.IOException.class, () -> LegacyStockAvm.readOptics(
                    new java.io.ByteArrayInputStream(Arrays.copyOf(bytes, size)), "source"));
        }
    }

    @Test public void cameraMapSurvivesParcelAndRetainsUnsafeIdsForTheOpenGuard() {
        Bundle ids = new Bundle();
        ids.putInt("pano_h", 0); ids.putInt("face", 7); ids.putInt("dms", 10000);
        Parcel parcel = Parcel.obtain();
        try {
            parcel.writeBundle(ids); parcel.setDataPosition(0);
            java.util.Map<String, Integer> decoded = LegacyCameraMap.validate(parcel.readBundle(getClass().getClassLoader()));
            assertEquals(Integer.valueOf(0), decoded.get("pano_h"));
            assertEquals(Integer.valueOf(7), decoded.get("face"));
            assertEquals(Integer.valueOf(10000), decoded.get("dms"));
            assertTrue(CameraHelperMain.isUnsafeBmmCameraId(decoded.get("dms")));
            assertFalse(decoded.containsKey("rear"));
        } finally { parcel.recycle(); }
        ids.putString("front", "1");
        assertThrows(IllegalArgumentException.class, () -> LegacyCameraMap.validate(ids));
        ids.remove("front"); ids.putInt("untrusted_tag", 2);
        assertThrows(IllegalArgumentException.class, () -> LegacyCameraMap.validate(ids));
        ids.remove("untrusted_tag"); ids.putInt("front", -1);
        assertThrows(IllegalArgumentException.class, () -> LegacyCameraMap.validate(ids));
    }

    @Test public void legacyContextUsesCallerResolverAndIdentityWithForeignResources() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        Context foreign = app.createPackageContext("android", Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
        Context adapted = LegacyStockAvm.context(foreign, app);
        assertSame(adapted, adapted.getApplicationContext());
        assertSame(app.getContentResolver(), adapted.getApplicationContext().getContentResolver());
        assertEquals(app.getPackageName(), adapted.getPackageName());
        assertEquals(app.getOpPackageName(), adapted.getOpPackageName());
        assertSame(app.getApplicationInfo(), adapted.getApplicationInfo());
        assertSame(foreign.getResources(), adapted.getResources());
        assertSame(foreign.getClassLoader(), adapted.getClassLoader());
        Settings.System.putInt(app.getContentResolver(), "sys_right_driver_mode", 1);
        assertEquals(1, Settings.System.getInt(adapted.getApplicationContext().getContentResolver(), "sys_right_driver_mode"));
    }
}
