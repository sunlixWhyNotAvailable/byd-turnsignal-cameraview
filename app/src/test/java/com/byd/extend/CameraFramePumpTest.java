package com.byd.extend;

import android.app.Application;
import android.graphics.SurfaceTexture;
import android.os.SystemClock;
import java.lang.reflect.Constructor;
import java.time.Duration;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;
import static org.junit.Assert.*;

/** Drive the acquisition callback synchronously. Robolectric covers control flow, not GPU timing. */
@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 33)
public class CameraFramePumpTest implements CameraFramePump.Listener {
    private CameraFramePump pump;
    private Input input;
    private Runnable capture;
    private int acquired, published, measurements;
    private long producerTime;
    private Throwable failure;

    private static final class Input extends SurfaceTexture {
        long timestamp;
        int updates, releases, matrices;
        Runnable onUpdate, onRelease;
        RuntimeException matrixError, releaseError;

        Input() { super(0); }
        @Override public void updateTexImage() {
            updates++;
            if (onUpdate != null) onUpdate.run();
        }
        @Override public long getTimestamp() { return timestamp; }
        @Override public void getTransformMatrix(float[] matrix) {
            if (matrixError != null) throw matrixError;
            matrices++;
            matrix[12] = timestamp;
        }
        @Override public void releaseTexImage() {
            releases++;
            if (onRelease != null) onRelease.run();
            if (releaseError != null) throw releaseError;
        }
    }

    @Before public void setUp() {
        DiagnosticLogPolicy.configure(false);
        pump = new CameraFramePump(null, null, null, 2, 2, 640, 480, this);
        input = new Input();
        ReflectionHelpers.setField(pump, "input", input);
        ReflectionHelpers.setField(pump, "positions",
                DirectCameraSourceHub.buffer(new float[]{-1, -1, 1, -1, -1, 1, 1, 1}));
        ReflectionHelpers.setField(pump, "coords",
                DirectCameraSourceHub.buffer(new float[]{0, 0, 1, 0, 0, 1, 1, 1}));
        capture = ReflectionHelpers.getField(pump, "capture");
    }

    @After public void tearDown() {
        DiagnosticLogPolicy.configure(false);
        input.release();
    }

    @Override public void available() { published++; }
    @Override public void failed(Throwable error) { failure = error; }
    @Override public void acquired(CameraFramePump.Acquisition sample) {
        acquired++;
        producerTime = sample.producerTimestampNs;
    }
    @Override public void textureSize(int requestedW, int requestedH, int w, int h, Throwable error,
            long requestedNs, long startedNs, long finishedNs) {
        measurements++;
    }

    private void frame(long timestamp) {
        input.timestamp = timestamp;
        capture.run();
        if (failure != null) throw new AssertionError(failure);
        assertEquals(input.updates, input.releases);
        assertEquals(input.updates, acquired);
        assertEquals(timestamp, producerTime);
    }

    private void checkPublished(long timestamp) {
        int slot = pump.mailbox.acquire();
        assertTrue(slot >= 0);
        assertEquals(timestamp, pump.frames[slot].producerNs);
        float[] matrix = ReflectionHelpers.getField(pump, "matrix");
        assertEquals(timestamp, matrix[12], 0f);
        pump.mailbox.release(slot);
    }

    @Test public void warmInputDrainsWithoutCopyAndRevealsWithTheNewTransform() {
        pump.setOutputSize(320, 240);
        frame(1);
        checkPublished(1);
        pump.setOutputSize(0, 0);
        frame(2);
        long fresh = pump.lastSourceFrameMs();
        assertEquals(SystemClock.elapsedRealtime(), fresh);
        ShadowSystemClock.advanceBy(Duration.ofMillis(42));
        frame(2);
        assertEquals(fresh, pump.lastSourceFrameMs());
        frame(3);
        assertTrue(pump.lastSourceFrameMs() > fresh);
        assertEquals(1, input.matrices);
        assertEquals(1, published);
        assertEquals(-1, pump.mailbox.acquire());

        // Resume during acquisition with the old allocation still available.
        input.onUpdate = () -> pump.setOutputSize(320, 240);
        frame(4);
        assertEquals(2, input.matrices);
        assertEquals(2, published);
        checkPublished(4);
    }

    @Test public void sharedSourceKeepsCopyingUntilItsLastTargetIsHidden() throws Exception {
        // Exercise the real target aggregation without starting a worker or attaching an OEM surface.
        Class<?> hubType = DirectCameraSourceHub.class;
        Constructor<?> hubCtor = hubType.getDeclaredConstructor(android.content.Context.class,
                boolean.class, DirectCameraSourceHub.Listener.class);
        hubCtor.setAccessible(true);
        Object hub = hubCtor.newInstance(RuntimeEnvironment.getApplication(), false, null);
        Class<?> workerType = Class.forName(hubType.getName() + "$SourceWorker");
        Constructor<?> workerCtor = workerType.getDeclaredConstructor(hubType, int.class);
        workerCtor.setAccessible(true);
        Object worker = workerCtor.newInstance(hub, 2);
        ReflectionHelpers.setField(worker, "pump", pump);
        List<Object> targets = ReflectionHelpers.getField(worker, "targets");
        Constructor<?> targetCtor = Class.forName(hubType.getName() + "$Target")
                .getDeclaredConstructor(hubType, workerType, android.view.Surface.class, int.class,
                        android.opengl.EGLSurface.class, int.class, int.class);
        targetCtor.setAccessible(true);
        for (int id = 0; id < 2; id++) {
            Object target = targetCtor.newInstance(hub, worker, null, 2, null, id, 1);
            ReflectionHelpers.setField(target, "width", 320);
            ReflectionHelpers.setField(target, "height", 240);
            targets.add(target);
        }
        ReflectionHelpers.setField(targets.get(0), "active", false);
        ReflectionHelpers.callInstanceMethod(worker, "refreshCaptureSize");
        frame(1);
        checkPublished(1);
        ReflectionHelpers.setField(targets.get(1), "quiesced", true);
        ReflectionHelpers.callInstanceMethod(worker, "refreshCaptureSize");
        frame(2);
        assertEquals(-1, pump.mailbox.acquire());
        assertEquals(1, input.matrices);
    }

    @Test public void resizeOrHideBeforePublicationRejectsTheOldCopy() {
        pump.setOutputSize(320, 240);
        input.onRelease = () -> pump.setOutputSize(640, 480);
        frame(1);
        assertEquals(-1, pump.mailbox.acquire());
        input.onRelease = () -> pump.setOutputSize(0, 0);
        frame(2);
        assertEquals(-1, pump.mailbox.acquire());
        assertEquals(0, published);
        assertEquals(2, input.matrices);
        input.onRelease = null;
        frame(3);
        assertEquals(2, input.matrices);
        pump.setOutputSize(640, 480);
        frame(4);
        checkPublished(4);
    }

    @Test public void hiddenMatrixIsReadOnlyForCurrentDiagnosticsOrTextureMeasurement() {
        frame(1);
        assertEquals(0, input.matrices);
        DiagnosticLogPolicy.configure(true);
        frame(2);
        frame(3);
        assertEquals(2, input.matrices);
        DiagnosticLogPolicy.configure(false);
        frame(4);
        assertEquals(2, input.matrices);
        ReflectionHelpers.setField(pump, "sizeProgram", 1);
        frame(5);
        assertEquals(3, input.matrices);
        assertEquals(1, measurements);
        frame(6);
        assertEquals(3, input.matrices);
        assertEquals(0, published);
    }

    @Test public void failedMatrixReadStillReleasesAndKeepsTheFirstCause() {
        pump.setOutputSize(320, 240);
        input.timestamp = 1;
        input.matrixError = new IllegalStateException("matrix");
        input.releaseError = new IllegalStateException("release");
        capture.run();
        assertSame(input.matrixError, failure.getCause());
        assertSame(input.releaseError, failure.getSuppressed()[0].getCause());
        assertEquals(1, input.releases);
        assertEquals(0, published);
    }
}
