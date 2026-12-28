package com.byd.extend;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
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

    @Test @Config(sdk = 29)
    public void androidTenKeepsTextLabels() {
        assertFalse(CameraShellMain.usesSelectorOutlines());
        ReverseSideSelectorView view = new ReverseSideSelectorView(RuntimeEnvironment.getApplication());
        view.setLabels("Перед", "Зад");
        assertEquals(Arrays.asList("Перед", "Зад"), drawnLabels(view));
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void cameraShellDrawsBothButtonsWithoutFontsAcrossReuseAndRecreation() {
        assertTrue(CameraShellMain.usesSelectorOutlines());
        Context context = RuntimeEnvironment.getApplication();
        SharedPreferences settings = context.getSharedPreferences("shell-labels", 0);
        View front = new View(context), rear = new View(context);
        ReverseSideSelectorView.ShellFontLoader noFonts = () -> fail("unexpected shell font load");
        for (int width : new int[]{180, 270}) {
            int height = width * 440 / 180;
            ReverseCameraCompositionView root = new ReverseCameraCompositionView(context, noFonts);
            root.layout(0, 0, 1920, 1080);
            ReverseSideSelectorView view = selector(root);
            List<Integer> shapes = new ArrayList<>();
            for (int i = 0; i < LANGUAGES.length; i++) {
                AppLanguage.write(settings, LANGUAGES[i]);
                ReverseCameraController.saveWidgetVisible(settings, false);
                CameraShellProtocol.ReverseOverlaySpec spec =
                        ReverseCameraController.buildOverlaySpec(context, settings, 17);
                root.setDisplayTarget(spec.layout.targetFor(ReverseCameraLayout.WIDGET_PANE_ID));
                root.applyOverlayConfiguration(spec, false);
                assertEquals(View.GONE, view.getVisibility());
                root.setWidgetVisible(true);
                assertEquals(View.VISIBLE, view.getVisibility());
                root.labelSelectorControl(front, ReverseSideSelectorView.MODE_FRONT);
                root.labelSelectorControl(rear, ReverseSideSelectorView.MODE_REAR);
                assertEquals(LABELS[i][0], front.getContentDescription());
                assertEquals(LABELS[i][1], rear.getContentDescription());
                view.layout(0, 0, width, height);
                view.setEffectiveVisibility(true, true, false);
                Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                try {
                    view.draw(new Canvas(bitmap));
                    int upper = checkCaption(bitmap, 1), lower = checkCaption(bitmap, 0);
                    assertNotEquals(upper, lower);
                    shapes.add(upper * 31 + lower);
                    tap(view, width / 2f, height * .13f);
                    assertEquals(ReverseSideSelectorView.MODE_FRONT, view.mode());
                    tap(view, width / 2f, height * .87f);
                    assertEquals(ReverseSideSelectorView.MODE_REAR, view.mode());
                } finally {
                    bitmap.recycle();
                }
            }
            assertEquals(shapes.get(0), shapes.get(4));
            assertEquals(shapes.get(1), shapes.get(2));
            assertEquals(3, new java.util.HashSet<>(shapes).size());
        }
    }

    // Check real pixels inside each button, excluding its border and the wheel indicators.
    private static int checkCaption(Bitmap image, int mode) {
        float[] button = ReverseSideSelectorView.normalizedButtonRect(mode);
        int w = image.getWidth(), h = image.getHeight();
        int centerY = Math.round(h * (button[1] + button[3]) / 2);
        Rect ink = new Rect();
        int shape = 1;
        for (int y = centerY - h / 14; y < centerY + h / 14; y++) {
            for (int x = w / 6; x < w * 5 / 6; x++) {
                if (android.graphics.Color.red(image.getPixel(x, y)) < 190) continue;
                ink.union(x, y, x + 1, y + 1);
                shape = 31 * shape + (y - centerY) * w + x;
            }
        }
        assertTrue(ink.toString(), ink.width() > w / 4 && ink.width() < w * .70f);
        assertTrue(ink.toString(), ink.height() > h * .05f && ink.height() < h * .12f);
        assertEquals(w / 2f, ink.exactCenterX(), w * .035f);
        assertEquals(centerY, ink.exactCenterY(), h * .02f);
        return shape;
    }

    @Test public void unfamiliarLabelsPrepareTextOnceAndPreserveFailureBeforeDraw() {
        Context context = RuntimeEnvironment.getApplication();
        int[] calls = {0};
        Exception failure = new Exception("font map unavailable");
        ReverseSideSelectorView view = new ReverseSideSelectorView(context, () -> {
            if (++calls[0] == 1) throw failure;
        });
        assertEquals(0, calls[0]);
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> view.setLabels("Avant", "Arrière"));
        assertSame(failure, error.getCause());
        assertEquals("Front", view.labelForMode(1));
        view.setLabels("Avant", "Arrière");
        assertEquals(2, calls[0]);
        assertEquals(Arrays.asList("Avant", "Arrière"), drawnLabels(view));
        view.setLabels("Перед", "Rear");
        assertTrue(drawnLabels(view).isEmpty());
        view.setLabels("Front", "Arrière");
        assertEquals(Arrays.asList("Arrière"), drawnLabels(view));
        assertEquals(2, calls[0]);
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
