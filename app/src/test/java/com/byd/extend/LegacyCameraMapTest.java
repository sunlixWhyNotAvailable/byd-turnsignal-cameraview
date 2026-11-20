package com.byd.extend;

import android.content.Context;
import android.os.Bundle;
import android.os.Parcel;
import android.provider.Settings;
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
            assertThrows(IllegalArgumentException.class, () -> LegacyStockAvm.Snapshot.readFromParcel(parcel));
        } finally { parcel.recycle(); }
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
