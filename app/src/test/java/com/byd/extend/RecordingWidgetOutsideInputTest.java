package com.byd.extend;

import android.app.Activity;
import android.app.Application;
import android.os.Binder;
import android.os.IBinder;
import android.os.Process;
import android.view.View;
import android.view.WindowManager;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import java.lang.reflect.Field;
import static org.junit.Assert.*;

/** Real framework handles below the untested compositor/permission boundary, no invented delivery. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30, 31, 32, 33}, application = Application.class)
public class RecordingWidgetOutsideInputTest {
    @Test public void frameworkRootWithoutNativeChannelReportsMissingToken() throws Exception {
        var controller = Robolectric.buildActivity(Activity.class).setup();
        try {
            View decor = controller.get().getWindow().getDecorView();
            var getRoot = View.class.getDeclaredMethod("getViewRootImpl");
            getRoot.setAccessible(true);
            Object root = getRoot.invoke(decor);
            // Robolectric does not attach a native input channel; do not fabricate one.
            assertNull(root.getClass().getMethod("getInputToken").invoke(root));
            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> RecordingWidgetOutsideInput.inputToken(root));
            assertEquals("Recording menu input token missing", error.getMessage());
        } finally { controller.pause().stop().destroy(); }
    }

    @Test public void handleRetainsRealWindowAndCurrentOwnerWithOutsideAndCroppedInput() throws Exception {
        var controller = Robolectric.buildActivity(Activity.class).setup();
        try {
            View decor = controller.get().getWindow().getDecorView();
            var getRoot = View.class.getDeclaredMethod("getViewRootImpl");
            getRoot.setAccessible(true);
            Object root = getRoot.invoke(decor);
            Field window = root.getClass().getDeclaredField("mWindow"); window.setAccessible(true);
            IBinder inputToken = new Binder();
            Object handle = RecordingWidgetOutsideInput.createHandle(window.get(root), inputToken, 0);
            Class<?> type = handle.getClass();
            assertSame(inputToken, type.getField("token").get(handle));
            if (android.os.Build.VERSION.SDK_INT >= 32)
                assertSame(window.get(root), type.getMethod("getWindow").invoke(handle));
            assertEquals(Process.myUid(), type.getField("ownerUid").getInt(handle));
            assertEquals(Process.myPid(), type.getField("ownerPid").getInt(handle));
            assertEquals(0, type.getField("displayId").getInt(handle));
            assertTrue(type.getField("replaceTouchableRegionWithCrop").getBoolean(handle));
            int flags = type.getField("layoutParamsFlags").getInt(handle);
            assertTrue((flags & WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH) != 0);
            assertTrue((flags & WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL) != 0);
            assertEquals(0, flags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                int config = type.getField("inputConfig").getInt(handle);
                Class<?> configType = Class.forName("android.os.InputConfig");
                for (String name : new String[]{"NOT_FOCUSABLE", "TRUSTED_OVERLAY", "WATCH_OUTSIDE_TOUCH"})
                    assertTrue((config & configType.getField(name).getInt(null)) != 0);
                assertEquals(0, config & configType.getField("NOT_TOUCHABLE").getInt(null));
            } else if (android.os.Build.VERSION.SDK_INT >= 31) {
                assertFalse(type.getField("focusable").getBoolean(handle));
                assertTrue(type.getField("trustedOverlay").getBoolean(handle));
            } else {
                assertFalse(type.getField("canReceiveKeys").getBoolean(handle));
                assertFalse(type.getField("hasFocus").getBoolean(handle));
            }
            assertEquals(5_000_000_000L, android.os.Build.VERSION.SDK_INT >= 31
                    ? type.getField("dispatchingTimeoutMillis").getLong(handle) * 1_000_000L
                    : type.getField("dispatchingTimeoutNanos").getLong(handle));
            assertThrows(IllegalArgumentException.class,
                    () -> RecordingWidgetOutsideInput.createHandle(window.get(root), null, 0));
        } finally { controller.pause().stop().destroy(); }
    }
}
