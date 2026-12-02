package com.byd.extend;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Parcel;
import android.view.MotionEvent;
import android.view.View;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowCanvas;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** Real resources, configuration serialization, Canvas output and touch actions; no OEM substitutes. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
public class ReverseSelectorLocalizationTest {
    private static final String[] LANGUAGES = {"en", "uk", "ru", "zh-CN", "en"};
    private static final String[][] LABELS = {
            {"Front", "Rear"}, {"Перед", "Зад"}, {"Перед", "Зад"},
            {"前方", "后方"}, {"Front", "Rear"}};

    @Test public void languageChangesReachAppAndDecodedHelperDrawingAndReusedControls() {
        Context context = RuntimeEnvironment.getApplication();
        SharedPreferences settings = context.getSharedPreferences("selector-localization", 0);
        ReverseCameraCompositionView app = new ReverseCameraCompositionView(context);
        ReverseCameraCompositionView helper = new ReverseCameraCompositionView(context);
        View frontControl = new View(context), rearControl = new View(context);
        app.setSideMode(ReverseSideSelectorView.MODE_FRONT);
        for (int index = 0; index < LANGUAGES.length; index++) {
            AppLanguage.write(settings, LANGUAGES[index]);
            app.setLanguage(LANGUAGES[index]);
            assertEquals(ReverseSideSelectorView.MODE_FRONT, app.sideMode());
            assertEquals(Arrays.asList(LABELS[index]), drawnLabels(selector(app)));

            CameraShellProtocol.ReverseOverlaySpec outgoing =
                    ReverseCameraController.buildOverlaySpec(context, settings, 17);
            Parcel parcel = Parcel.obtain();
            try {
                outgoing.writeToParcel(parcel);
                parcel.setDataPosition(0);
                CameraShellProtocol.ReverseOverlaySpec decoded =
                        CameraShellProtocol.ReverseOverlaySpec.readFromParcel(parcel);
                assertEquals(0, parcel.dataAvail());
                helper.applyOverlayConfiguration(decoded, false);
                assertEquals(Arrays.asList(LABELS[index]), drawnLabels(selector(helper)));
                helper.labelSelectorControl(frontControl, ReverseSideSelectorView.MODE_FRONT);
                helper.labelSelectorControl(rearControl, ReverseSideSelectorView.MODE_REAR);
                assertEquals(LABELS[index][0], frontControl.getContentDescription());
                assertEquals(LABELS[index][1], rearControl.getContentDescription());
            } finally {
                parcel.recycle();
            }
        }
    }

    @Test public void localizedLabelsPreserveRealFrontAndRearTouchActions() {
        Context context = RuntimeEnvironment.getApplication();
        ReverseSideSelectorView selector = new ReverseSideSelectorView(context);
        selector.layout(0, 0, 180, 440);
        List<Integer> changes = new ArrayList<>();
        selector.setListener(changes::add);
        for (String language : LANGUAGES) {
            Context localized = AppLanguage.localizedContext(context, language);
            selector.setLabels(localized.getString(R.string.runtime_reverse_selector_front),
                    localized.getString(R.string.runtime_reverse_selector_rear));
            tap(selector, 90, 44);
            assertEquals(ReverseSideSelectorView.MODE_FRONT, selector.mode());
            tap(selector, 90, 396);
            assertEquals(ReverseSideSelectorView.MODE_REAR, selector.mode());
        }
        assertEquals(Arrays.asList(1, 0, 1, 0, 1, 0, 1, 0, 1, 0), changes);
    }

    private static ReverseSideSelectorView selector(ReverseCameraCompositionView root) {
        for (int index = 0; index < root.getChildCount(); index++) {
            View child = root.getChildAt(index);
            if (child instanceof ReverseSideSelectorView) return (ReverseSideSelectorView) child;
        }
        throw new AssertionError("Actual composition has no selector");
    }

    private static List<String> drawnLabels(ReverseSideSelectorView selector) {
        selector.layout(0, 0, 180, 440);
        Bitmap bitmap = Bitmap.createBitmap(180, 440, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bitmap);
            selector.draw(canvas);
            ShadowCanvas recorded = shadowOf(canvas);
            List<String> labels = new ArrayList<>();
            for (int index = 0; index < recorded.getTextHistoryCount(); index++) {
                labels.add(recorded.getDrawnTextEvent(index).text);
            }
            return labels;
        } finally {
            bitmap.recycle();
        }
    }

    private static void tap(View view, float x, float y) {
        for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            MotionEvent event = MotionEvent.obtain(0, 0, action, x, y, 0);
            try {
                assertTrue(view.onTouchEvent(event));
            } finally {
                event.recycle();
            }
        }
    }
}
