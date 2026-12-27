package com.byd.extend;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Stable GPU fan-out boundary between full-size AVMCamera sources and logical consumers. */
final class DirectCameraSourceHub
        implements CameraHelperMain.HelperBinder.PersistentSurfaceFanout {
    interface Listener {
        void onConsumerFailure(
                Surface surface, int index, int requestId, int producerEpoch, Throwable error);
        void onSourceFailure(int index, Throwable error);
        void onStats(int index, Stats stats);

        default void onWorkerPriority(Object... fields) {}
        default boolean measureDirectionalTextures() { return false; }
        default void onTextureSize(int slot, int requestedWidth, int requestedHeight,
                int width, int height, Throwable failure, long requestedNs, long startedNs, long finishedNs) {}
        default void onFirstPublished(int slot, long measuredNs, long publishedNs) {}

        default void onCommandStats(CameraCommandMetrics.Report report) {
        }

        default void onFirstFrame(int index, long windowId, long elapsedNs) {
        }

        default void onOutputSizeChanged(
                int index, int requestId, int producerEpoch, int width, int height) {
        }

        /** Optional diagnostic callback; older listeners do not need to implement it. */
        default void onTargetStall(Surface surface, int index, long swapWaitNs, Object... evidence) {
        }
    }

    interface WorkerFinalizer {
        void dispatchClose() throws Exception;
        void awaitClose() throws Exception;
    }

    private static final int CALL_TIMEOUT_MS = 1500;
    private static final long STATS_INTERVAL_NS = TimeUnit.SECONDS.toNanos(5);
    static final long FPS_STATS_WINDOW_NS = TimeUnit.SECONDS.toNanos(15);
    private static final long STALL_REPORT_INTERVAL_NS = TimeUnit.SECONDS.toNanos(5);
    private static final long SWAP_FAILURE_LOG_INTERVAL_NS = TimeUnit.SECONDS.toNanos(5);
    private static final int MAX_INDEX = 4;
    private static final String LOG_TAG = "BydCameraProbe";
    static final String VERTEX_SHADER =
            "attribute vec2 aPosition;\n"
                    + "attribute vec2 aTexCoord;\n"
                    + "uniform mat4 uTextureMatrix;\n"
                    + "varying vec2 vRawTexCoord;\n"
                    + "varying vec2 vTexCoord;\n"
                    + "void main(){\n"
                    + " gl_Position=vec4(aPosition,0.0,1.0);\n"
                    + " vRawTexCoord=aTexCoord;\n"
                    + " vTexCoord=(uTextureMatrix*vec4(aTexCoord,0.0,1.0)).xy;\n"
                    + "}\n";
    private static final String OUTPUT_VERTEX_SHADER =
            "uniform mat4 uOutputMatrix;\n" + VERTEX_SHADER.replace(
                    "gl_Position=vec4(aPosition,0.0,1.0);",
                    "gl_Position=uOutputMatrix*vec4(aPosition,0.0,1.0);");
    static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
                    + "precision mediump float;\n"
                    + "uniform samplerExternalOES uTexture;\n"
                    + "varying vec2 vRawTexCoord;\n"
                    + "varying vec2 vTexCoord;\n"
                    + "void main(){\n"
                    + " if(vRawTexCoord.x<0.0||vRawTexCoord.x>1.0||vRawTexCoord.y<0.0||vRawTexCoord.y>1.0"
                    + "||vTexCoord.x<0.0||vTexCoord.x>1.0||vTexCoord.y<0.0||vTexCoord.y>1.0)"
                    + "{gl_FragColor=vec4(0.0,0.0,0.0,1.0);return;}\n"
                    + " gl_FragColor=texture2D(uTexture,vTexCoord); }\n";
    private static final String SNAPSHOT_FRAGMENT_SHADER =
            "precision mediump float;\n"
                    + "uniform sampler2D uTexture;\n"
                    + "uniform bool uCheckBounds;\n"
                    + "varying vec2 vTexCoord;\n"
                    + "void main(){\n"
                    + " if(uCheckBounds && (vTexCoord.x<0.0||vTexCoord.x>1.0"
                    + "||vTexCoord.y<0.0||vTexCoord.y>1.0))"
                    + "{gl_FragColor=vec4(0.0,0.0,0.0,1.0);return;}\n"
                    + " gl_FragColor=texture2D(uTexture,vTexCoord); }\n";

    /** The coordinator owns the shared display/config and all identity routing. */
    private final HandlerThread coordinatorThread =
            new HandlerThread("direct-camera-source-coordinator");
    private final SourceWorker[] workers = new SourceWorker[MAX_INDEX + 1];
    private final IdentityHashMap<Surface, Target> targets = new IdentityHashMap<>();
    private final Listener listener;
    private final CameraCommandMetrics commandMetrics;
    private long lastSwapFailureLogNs = Long.MIN_VALUE;
    private Handler coordinatorHandler;
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLConfig config;
    private EGLContext sharedContext = EGL14.EGL_NO_CONTEXT;
    private int sharedGlVersion = 3;
    private CameraEglDisplay.SharedGroup sharedGroup;
    private final android.content.Context renderingContext;
    private final CameraMeshCache meshCache;
    private volatile boolean closed;
    private volatile FpsMeasurementWindow fpsWindow = new FpsMeasurementWindow(0, 0, 0);

    private final boolean legacySize;
    private final java.util.concurrent.atomic.AtomicLongArray sizes = new java.util.concurrent.atomic.AtomicLongArray(MAX_INDEX + 1);

    void setSourceSize(int index, int width, int height) {
        sizes.set(index, ((long) width << 32) | (height & 0xffffffffL));
        coordinatorHandler.post(() -> {
            SourceWorker worker = workers[index];
            if (!closed && worker != null) worker.handler.post(() -> {
                if (worker.pump != null) worker.pump.setSourceSize(width, height);
            });
        });
    }

    void replaceSourceSizes(long[] geometry) {
        for (int index = 0; index < geometry.length; index++) {
            long size = geometry[index];
            if (size == 0) sizes.set(index, 0);
            else setSourceSize(index, (int) (size >>> 32), (int) size);
        }
    }

    private DirectCameraSourceHub(android.content.Context renderingContext, boolean legacySize, Listener listener) {
        this.legacySize = legacySize;
        this.renderingContext = renderingContext;
        this.meshCache = CameraMeshPreparation.cache(renderingContext);
        this.listener = listener;
        this.commandMetrics = new CameraCommandMetrics(this::publishCommandStats);
    }

    static DirectCameraSourceHub create(android.content.Context context, boolean legacySize, Listener listener) throws Exception {
        DirectCameraSourceHub result = new DirectCameraSourceHub(context, legacySize, listener);
        result.coordinatorThread.start();
        result.coordinatorHandler = new Handler(result.coordinatorThread.getLooper());
        try {
            CameraCommandMetrics.Command command = result.command(
                    CameraCommandMetrics.Operation.HUB_INITIALIZE, -1,
                    CameraCommandMetrics.Context.EMPTY);
            result.call(command, () -> {
                result.initializeDisplay();
                return null;
            });
            return result;
        } catch (Throwable error) {
            try {
                result.close();
            } catch (Throwable closeError) {
                error.addSuppressed(closeError);
            }
            throw error instanceof Exception ? (Exception) error : new Exception(error);
        }
    }

    @Override
    public Surface source(int index) throws Exception {
        requireIndex(index);
        return call(command(CameraCommandMetrics.Operation.SOURCE_ACQUIRE, -1,
                        context(index, -1, -1, null, false)),
                () -> worker(index).sourceSurface());
    }

    synchronized long collectStatsForWindow(int requestedFps) {
        long revision = DiagnosticLogPolicy.revision();
        if (!DiagnosticLogPolicy.extended()) {
            fpsWindow = new FpsMeasurementWindow(0, requestedFps, 0L, revision);
            return 0L;
        }
        long nowNs = SystemClock.elapsedRealtimeNanos();
        long nextWindowId = fpsWindow.id + 1L;
        if (nextWindowId <= 0L) nextWindowId = 1L;
        fpsWindow = new FpsMeasurementWindow(nextWindowId, requestedFps, nowNs, revision);
        return nextWindowId;
    }

    long lastSourceFrameMs() throws Exception {
        return call(command(CameraCommandMetrics.Operation.SOURCE_FRESHNESS, -1,
                CameraCommandMetrics.Context.EMPTY), () -> {
            long latest = -1L;
            if (!closed) for (SourceWorker worker : workers) {
                if (worker != null && !worker.released && worker.pump != null)
                    latest = Math.max(latest, worker.pump.lastSourceFrameMs());
            }
            return latest;
        });
    }

    private FpsMeasurementWindow refreshFpsMeasurementPolicy() {
        long revision = DiagnosticLogPolicy.revision();
        FpsMeasurementWindow current = fpsWindow;
        if (current.policyRevision == revision) return current;
        synchronized (this) {
            current = fpsWindow;
            if (current.policyRevision == revision) return current;
            if (!DiagnosticLogPolicy.extended()) {
                fpsWindow = new FpsMeasurementWindow(0, current.requestedFps, 0L, revision);
            } else {
                long nextWindowId = current.id + 1L;
                if (nextWindowId <= 0L) nextWindowId = 1L;
                fpsWindow = new FpsMeasurementWindow(nextWindowId, current.requestedFps,
                        SystemClock.elapsedRealtimeNanos(), revision);
            }
            return fpsWindow;
        }
    }

    boolean statsCollectionActive() {
        return DiagnosticLogPolicy.extended();
    }

    static boolean statsCollectionActive(
            boolean extended, long nowNs, long windowStartedNs, long windowUntilNs) {
        return extended;
    }

    @Override
    public void attach(Surface[] surfaces, int[] indexes,
            int requestId, int producerEpoch) throws Exception {
        attach(surfaces, indexes, requestId, producerEpoch, null);
    }

    @Override
    public void attach(Surface[] surfaces, int[] indexes,
            int requestId, int producerEpoch, boolean[] initialActive) throws Exception {
        if (surfaces == null || indexes == null || surfaces.length != indexes.length
                || initialActive != null && initialActive.length != surfaces.length) {
            throw new IllegalArgumentException("surface/index batch length mismatch");
        }
        CameraCommandMetrics.Command command = command(
                CameraCommandMetrics.Operation.ATTACH_BATCH, -1,
                context(indexes.length == 0 ? -1 : indexes[0], requestId, producerEpoch,
                        surfaces.length == 0 ? null : surfaces[0], false));
        call(command, () -> {
            ArrayList<Target> attached = new ArrayList<>(surfaces.length);
            Throwable first = null;
            try {
                for (int i = 0; i < surfaces.length; i++) {
                    command.context(context(indexes[i], requestId, producerEpoch,
                            surfaces[i], false));
                    requireIndex(indexes[i]);
                    require(surfaces[i] != null, "downstream Surface is null");
                    synchronized (targets) {
                        if (targets.containsKey(surfaces[i])) {
                            throw new IllegalStateException("downstream Surface is already attached");
                        }
                    }
                    MotionRecordingOutput recording = MotionRecordingOutput.find(surfaces[i]);
                    command.context(context(indexes[i], requestId, producerEpoch,
                            surfaces[i], recording != null));
                    SourceWorker sourceWorker = worker(indexes[i]);
                    if (recording != null) {
                        measure(command, CameraCommandMetrics.Phase.RECORDING_PREPARE, () -> {
                            recording.prepare(renderingContext, sharedContext, sharedGlVersion);
                            return null;
                        });
                    }
                    Target target = sourceWorker.attachTarget(
                            surfaces[i], indexes[i], requestId, producerEpoch,
                            initialActive == null || initialActive[i], initialActive != null);
                    synchronized (targets) {
                        target.quiesced |= isQuiesced(surfaces[i], requestId);
                        targets.put(surfaces[i], target);
                    }
                    attached.add(target);
                }
            } catch (Throwable error) {
                first = error;
                for (int i = attached.size() - 1; i >= 0; i--) {
                    Target target = attached.get(i);
                    try {
                        target.worker.detachTarget(target);
                        synchronized (targets) {
                            targets.remove(target.surface);
                        }
                    } catch (Throwable rollbackError) {
                        if (rollbackError != error) error.addSuppressed(rollbackError);
                    }
                }
            } finally {
                for (int i = 0; i < surfaces.length; i++) {
                    Surface surface = surfaces[i];
                    try {
                        MotionRecordingOutput recording = MotionRecordingOutput.find(surface);
                        if (recording != null) recording.closeUnused();
                    } catch (Throwable cleanup) {
                        if (first == null) {
                            first = cleanup;
                            command.context(context(indexes[i], requestId, producerEpoch,
                                    surface, true));
                        } else if (cleanup != first) {
                            first.addSuppressed(new IllegalStateException(
                                    "recording cleanup failed: source_index=" + indexes[i]
                                            + ", surface_id=" + System.identityHashCode(surface),
                                    cleanup));
                        }
                    }
                }
            }
            if (first instanceof Exception) throw (Exception) first;
            if (first != null) throw new Exception(first);
            return null;
        });
    }

    @Override
    public void detach(Surface[] surfaces) throws Exception {
        if (surfaces == null) return;
        CameraCommandMetrics.Command command = command(
                CameraCommandMetrics.Operation.DETACH_BATCH, -1,
                context(-1, -1, -1, surfaces.length == 0 ? null : surfaces[0], false));
        call(command, () -> {
            Throwable first = null;
            CameraCommandMetrics.Context firstFailureContext = null;
            for (Surface surface : surfaces) {
                Target target;
                synchronized (targets) {
                    target = targets.get(surface);
                }
                if (target == null) continue;
                CameraCommandMetrics.Context targetContext = context(target.index,
                        target.requestId, target.producerEpoch, target.surface,
                        target.recording != null);
                command.context(targetContext);
                try {
                    target.worker.detachTarget(target);
                    synchronized (targets) {
                        targets.remove(surface);
                    }
                } catch (Throwable error) {
                    if (first == null) {
                        first = error;
                        firstFailureContext = targetContext;
                    } else if (error != first) {
                        first.addSuppressed(new IllegalStateException(
                                "detach failed: source_index=" + target.index
                                        + ", request_id=" + target.requestId
                                        + ", producer_epoch=" + target.producerEpoch
                                        + ", surface_id=" + targetContext.surfaceIdentity,
                                error));
                    }
                }
            }
            if (firstFailureContext != null) command.context(firstFailureContext);
            if (first instanceof Exception) throw (Exception) first;
            if (first != null) throw new Exception(first);
            return null;
        });
    }

    @Override
    public void releaseSource(int index) throws Exception {
        requireIndex(index);
        CameraCommandMetrics.Command command = command(
                CameraCommandMetrics.Operation.RELEASE_SOURCE, -1,
                context(index, -1, -1, null, false));
        call(command, () -> {
            SourceWorker existing = workers[index];
            if (existing == null) return null;
            synchronized (targets) {
                for (Target target : targets.values()) {
                    require(target.worker != existing,
                            "camera source still has an attached downstream Surface");
                }
            }
            existing.closeFinal();
            if (workers[index] == existing) workers[index] = null;
            return null;
        });
    }

    @Override
    public void setActive(Surface surface, boolean active) throws Exception {
        CameraCommandMetrics.Command command = command(
                CameraCommandMetrics.Operation.ACTIVATE_TARGET, -1,
                context(-1, -1, -1, surface, false));
        call(command, () -> {
            Target target;
            synchronized (targets) {
                target = targets.get(surface);
            }
            if (target == null) throw new IllegalStateException("downstream Surface is not attached");
            command.context(context(target.index, target.requestId, target.producerEpoch,
                    surface, target.recording != null));
            target.worker.setTargetActive(target, active);
            return null;
        });
    }

    private Surface[] quiescedSurfaces = new Surface[0];
    private int quiescedRequestId;

    /** Stop only this closing consumer's future draws; GL teardown stays on its owner. */
    void quiesce(Surface[] surfaces, int requestId) {
        synchronized (targets) {
            quiescedSurfaces = surfaces.clone();
            quiescedRequestId = requestId;
            for (Surface surface : surfaces) {
                Target target = targets.get(surface);
                if (target != null && target.requestId == requestId) target.quiesced = true;
            }
        }
    }

    private boolean isQuiesced(Surface surface, int requestId) {
        synchronized (targets) {
            if (requestId != quiescedRequestId) return false;
            for (Surface candidate : quiescedSurfaces) if (candidate == surface) return true;
            return false;
        }
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        Throwable first = null;
        try {
            CameraCommandMetrics.Command command = command(
                    CameraCommandMetrics.Operation.HUB_CLOSE, -1,
                    CameraCommandMetrics.Context.EMPTY);
            callFinal(command, () -> {
                Throwable workerError = null;
                try {
                    closeWorkers(workers);
                } catch (Throwable error) {
                    workerError = error;
                }
                // closeWorkers waits for every finalizer and joins its thread before returning or throwing.
                Arrays.fill(workers, null);
                try {
                    releaseDisplay();
                } catch (Throwable error) {
                    if (workerError == null) workerError = error;
                    else if (error != workerError) workerError.addSuppressed(error);
                }
                synchronized (targets) {
                    targets.clear();
                }
                if (workerError != null) {
                    if (workerError instanceof Exception) throw (Exception) workerError;
                    throw new Exception(workerError);
                }
                return null;
            });
        } catch (Throwable error) {
            first = error;
        } finally {
            flushCommandMetrics("hub_close");
            coordinatorThread.quitSafely();
        }
        if (first != null) {
            throw new IllegalStateException("camera source cleanup failed", first);
        }
    }

    private void initializeDisplay() {
        sharedGroup = CameraEglDisplay.acquireSharedGroup();
        display = sharedGroup.display;
        config = sharedGroup.config;
        sharedContext = sharedGroup.rootContext;
        sharedGlVersion = sharedGroup.glVersion;
    }

    private void releaseDisplay() {
        if (sharedGroup == null) return;
        CameraEglDisplay.releaseSharedGroup(sharedGroup);
        sharedGroup = null;
        sharedContext = EGL14.EGL_NO_CONTEXT;
        display = EGL14.EGL_NO_DISPLAY;
        config = null;
    }

    private SourceWorker worker(int index) throws Exception {
        SourceWorker existing = workers[index];
        if (existing != null) return existing;
        SourceWorker created = new SourceWorker(index);
        try {
            created.start();
            workers[index] = created;
            return created;
        } catch (Throwable error) {
            try {
                created.closeFinal();
            } catch (Throwable closeError) {
                error.addSuppressed(closeError);
            }
            throw error instanceof Exception ? (Exception) error : new Exception(error);
        }
    }

    private void forgetTargetFromWorker(Target target) {
        synchronized (targets) {
            if (targets.get(target.surface) == target) targets.remove(target.surface);
        }
    }

    private boolean isCurrentWorker(SourceWorker worker) {
        return !closed && !worker.released && workers[worker.index] == worker;
    }

    static boolean shouldRenderTarget(int sourceIndex, int targetIndex, boolean active) {
        return active && sourceIndex == targetIndex;
    }

    static boolean isFpsStatsWindowActive(
            long nowNs, long windowId, long activeWindowId,
            long windowStartedNs, long windowUntilNs) {
        return windowId > 0L && windowId == activeWindowId
                && windowStartedNs > 0L && nowNs >= windowStartedNs
                && nowNs < windowUntilNs;
    }

    static boolean outputSizeChanged(int oldWidth, int oldHeight, int width, int height) {
        return width > 0 && height > 0 && (oldWidth != width || oldHeight != height);
    }

    static boolean isFusedTarget(CameraGpuOutput.Binding mapping) {
        return mapping != null && !mapping.lifecycleOnly;
    }

    private static boolean isFusedTarget(Target target) {
        return isFusedTarget(target.mapping);
    }

    static boolean isLifecycleOnlyTarget(CameraGpuOutput.Binding mapping) {
        return mapping != null && mapping.lifecycleOnly;
    }

    private static boolean isLifecycleOnlyTarget(Target target) {
        return isLifecycleOnlyTarget(target.mapping);
    }

    static boolean shouldReportSwapFailure(long nowNs, long lastReportNs) {
        return lastReportNs == Long.MIN_VALUE
                || nowNs - lastReportNs >= SWAP_FAILURE_LOG_INTERVAL_NS;
    }

    private synchronized boolean acquireSwapFailureLog(long nowNs) {
        if (!shouldReportSwapFailure(nowNs, lastSwapFailureLogNs)) return false;
        lastSwapFailureLogNs = nowNs;
        return true;
    }

    private void reportSwapFailure(Target target, int eglError) {
        long nowNs = SystemClock.elapsedRealtimeNanos();
        if (!acquireSwapFailureLog(nowNs)) return;
        long mappingToken = target.mapping == null || target.mapping.request == null
                ? -1L : target.mapping.request.token;
        DiagnosticEvent.camera("camera_gpu_swap_failure", "source_index", target.index,
                "output_surface_id", System.identityHashCode(target.surface), "request_id", target.requestId,
                "producer_epoch", target.producerEpoch, "mapping_token", mappingToken,
                "retiring", target.retiring, "egl_error", eglError);
    }

    static String workerThreadName(int index) {
        requireIndex(index);
        return "direct-camera-source-" + index;
    }

    private final class SourceWorker implements WorkerFinalizer {
        final int index;
        final HandlerThread thread;
        final ArrayList<Target> targets = new ArrayList<>();
        final StatsWindow stats = new StatsWindow();
        final StatsWindow acquisitionStats = new StatsWindow();
        final Object frameState = new Object();
        Handler handler;
        EGLContext context = EGL14.EGL_NO_CONTEXT;
        EGLSurface idleSurface = EGL14.EGL_NO_SURFACE;
        int program;
        int positionLocation;
        int texCoordLocation;
        int matrixLocation;
        int outputMatrixLocation;
        int textureLocation;
        int checkBoundsLocation;
        FloatBuffer positions;
        FloatBuffer texCoords;
        int textureName;
        Surface surface;
        CameraFramePump pump;
        int glVersion = 3;
        final float[] matrix = new float[16];
        final int[] targetWidths = new int[8];
        final int[] targetHeights = new int[8];
        final int[] queriedSize = new int[1];
        final AtomicBoolean sourceFailureReported = new AtomicBoolean();
        final Runnable renderTask = this::render;
        boolean renderQueued;
        int pendingFrameSignals;
        long firstPendingSignalNs = -1L;
        long statsWindowGeneration;
        long statsWindowFirstFrameNs;
        boolean statsWindowFinished;
        long acquisitionWindowGeneration;
        long acquisitionWindowFirstFrameNs;
        long lastAcquiredProducerTimestamp;
        boolean acquisitionWindowFinished;
        long acquisitionPolicyRevision = DiagnosticLogPolicy.revision();
        long outputPolicyRevision = DiagnosticLogPolicy.revision();
        long droppedAtReport;
        long outputAgeMaxNs;
        long outputAgeTotalNs, outputCpuTotalNs, outputCpuMaxNs;
        int outputSamples;
        SerializedCall<Void> closeCall;
        volatile boolean released;

        SourceWorker(int index) {
            this.index = index;
            this.thread = new HandlerThread(workerThreadName(index));
        }

        void start() throws Exception {
            thread.start();
            handler = new Handler(thread.getLooper());
            call(command(CameraCommandMetrics.Operation.WORKER_INITIALIZE, index,
                    context(index, -1, -1, null, false)), () -> {
                CameraFramePump.applyExteriorThreadPriority(index, listener::onWorkerPriority);
                initialize();
                return null;
            });
        }

        Surface sourceSurface() throws Exception {
            return call(command(CameraCommandMetrics.Operation.WORKER_SOURCE, index,
                    context(index, -1, -1, surface, false)), () -> {
                require(surface != null, "camera source unavailable");
                return surface;
            });
        }

        Target attachTarget(
                Surface value, int targetIndex, int requestId, int producerEpoch,
                boolean initialActive, boolean activitySpecified)
                throws Exception {
            CameraCommandMetrics.Command command = command(
                    CameraCommandMetrics.Operation.WORKER_ATTACH, index,
                    context(targetIndex, requestId, producerEpoch, value, false));
            return call(command, () -> {
                require(value != null && value.isValid(), "downstream Surface is invalid");
                MotionRecordingOutput recording = MotionRecordingOutput.find(value);
                command.context(context(targetIndex, requestId, producerEpoch, value,
                        recording != null));
                // Lease first: the owner must not abandon its TextureView during EGL attachment.
                CameraGpuOutput.Binding mapping = measure(command,
                        CameraCommandMetrics.Phase.MAPPING_LEASE_BIND,
                        () -> CameraGpuOutput.bind(value, () -> postCoordinator(() -> {
                            try {
                                DirectCameraSourceHub.this.detach(new Surface[]{value});
                            } catch (Exception error) {
                                handler.post(() -> reportSourceFailure(error));
                            }
                        })));
                if (mapping != null && !mapping.lifecycleOnly) {
                    measure(command, CameraCommandMetrics.Phase.MESH_REQUEST, () -> {
                        boolean paneShaped = android.os.Build.VERSION.SDK_INT == 29;
                        meshCache.request(mapping.frameConfiguration().mapping.config,
                                paneShaped ? mapping.captureWidth : mapping.width,
                                paneShaped ? mapping.captureHeight : mapping.height);
                        return null;
                    });
                }
                EGLSurface eglSurface;
                try {
                    if (recording == null) {
                        eglSurface = measure(command,
                                CameraCommandMetrics.Phase.EGL_CREATE_WINDOW_SURFACE, () -> {
                                    EGLSurface created = EGL14.eglCreateWindowSurface(
                                            display, config, value,
                                            new int[]{EGL14.EGL_NONE}, 0);
                                    if (created == EGL14.EGL_NO_SURFACE) {
                                        int eglError = EGL14.eglGetError();
                                        throw new IllegalStateException(
                                                "downstream EGL surface failed: egl=" + eglError);
                                    }
                                    return created;
                                });
                    } else {
                        eglSurface = EGL14.EGL_NO_SURFACE;
                    }
                } catch (Throwable failure) {
                    if (mapping != null) {
                        try { mapping.close(); }
                        catch (Throwable cleanup) {
                            if (cleanup != failure) failure.addSuppressed(cleanup);
                        }
                    }
                    throw failure;
                }
                Target target = new Target(
                        this, value, targetIndex, eglSurface, requestId, producerEpoch);
                target.mapping = mapping;
                target.recording = recording;
                if (recording != null) recording.retain();
                target.active = initialActive;
                target.quiesced = isQuiesced(value, requestId);
                // Preserve the timestamps previously enabled by the post-attach activation call.
                target.timestampFrames = activitySpecified && initialActive
                        || mapping != null && mapping.lifecycleOnly;
                try {
                    measure(command, CameraCommandMetrics.Phase.TARGET_SIZE_REGISTER_CAPTURE, () -> {
                        updateTargetSize(target);
                        targets.add(target);
                        refreshCaptureSize();
                        resetOutputStats();
                        return null;
                    });
                } catch (Throwable error) {
                    targets.remove(target);
                    try { destroyTarget(target); }
                    catch (Throwable cleanup) { error.addSuppressed(cleanup); }
                    throw error;
                }
                DiagnosticEvent.camera("camera_gpu_output_attached", "source_index", targetIndex,
                        "request_id", requestId, "producer_epoch", producerEpoch,
                        "fused", isFusedTarget(target), "lifecycle_only", isLifecycleOnlyTarget(target));
                return target;
            });
        }

        void detachTarget(Target target) throws Exception {
            call(command(CameraCommandMetrics.Operation.WORKER_DETACH, index,
                    context(target.index, target.requestId, target.producerEpoch,
                            target.surface, target.recording != null)), () -> {
                if (!targets.contains(target)) return null;
                target.retiring = true;
                destroyTarget(target);
                targets.remove(target);
                refreshCaptureSize();
                resetOutputStats();
                return null;
            });
        }

        private void destroyTarget(Target target) {
            target.retiring = true;
            if (target.recording != null) {
                target.recording.detach(target.index);
                target.recording = null;
                return;
            }
            makeCurrent(idleSurface);
            // Detach is the teardown barrier; do not drain GPU work on the frame path.
            long retireNs = DiagnosticLogPolicy.extended() ? SystemClock.elapsedRealtimeNanos() : 0;
            GLES20.glFinish();
            require(EGL14.eglDestroySurface(display, target.eglSurface), "downstream EGL release failed");
            if (target.alternateEglSurface != EGL14.EGL_NO_SURFACE)
                require(EGL14.eglDestroySurface(display, target.alternateEglSurface),
                        "alternate downstream EGL release failed");
            if (target.mapping != null) target.mapping.close();
            if (retireNs != 0) DiagnosticEvent.camera("camera_target_retired", "source_index", index,
                    "request_id", target.requestId, "producer_epoch", target.producerEpoch,
                    "surface_identity", System.identityHashCode(target.surface),
                    "last_swap_ns", target.lastSwapNs, "retire_ns", retireNs,
                    "released_ns", SystemClock.elapsedRealtimeNanos());
        }

        void setTargetActive(Target target, boolean active) throws Exception {
            call(command(CameraCommandMetrics.Operation.WORKER_ACTIVATE, index,
                    context(target.index, target.requestId, target.producerEpoch,
                            target.surface, target.recording != null)), () -> {
                if (!targets.contains(target)) {
                    throw new IllegalStateException("downstream Surface is not attached");
                }
                if (target.active != active) resetOutputStats();
                target.active = active;
                if (active) target.timestampFrames = true;
                refreshCaptureSize();
                return null;
            });
        }

        void closeFinal() throws Exception {
            try { closeWorkers(new WorkerFinalizer[]{this}); }
            finally { flushWorkerCommandMetrics(index, "source_retired"); }
        }

        @Override
        public void dispatchClose() throws Exception {
            if (closeCall != null) return;
            released = true;
            CameraCommandMetrics.Command command = command(
                    CameraCommandMetrics.Operation.WORKER_CLOSE, index,
                    context(index, -1, -1, surface, false));
            SerializedCall<Void> call = new SerializedCall<>();
            if (!handler.post(() -> {
                try {
                    call.run(() -> runMeasured(command, () -> {
                        releaseResources();
                        return null;
                    }, false));
                } finally {
                    thread.quitSafely();
                }
            })) {
                thread.quitSafely();
                IllegalStateException error = new IllegalStateException(
                        "camera source worker stopped before cleanup");
                command.complete(CameraCommandMetrics.Outcome.POST_REJECT,
                        command.collectMetrics() ? SystemClock.elapsedRealtimeNanos() : 0L, error);
                throw error;
            }
            closeCall = call;
        }

        @Override
        public void awaitClose() throws Exception {
            try {
                if (closeCall != null) {
                    callUninterruptibly(() -> awaitFinalizer(closeCall));
                }
            } finally {
                thread.quitSafely();
                callUninterruptibly(() -> {
                    thread.join();
                    return null;
                });
            }
        }

        private void initialize() {
            glVersion = sharedGlVersion;
            context = EGL14.eglCreateContext(display, config, sharedContext,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, glVersion, EGL14.EGL_NONE}, 0);
            require(context != EGL14.EGL_NO_CONTEXT, "EGL context failed");
            idleSurface = EGL14.eglCreatePbufferSurface(display, config,
                    new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
            require(idleSurface != EGL14.EGL_NO_SURFACE, "EGL idle surface failed");
            makeCurrent(idleSurface);
            program = CameraDewarpRenderer.linkProgram(
                    OUTPUT_VERTEX_SHADER, SNAPSHOT_FRAGMENT_SHADER);
            positionLocation = GLES20.glGetAttribLocation(program, "aPosition");
            texCoordLocation = GLES20.glGetAttribLocation(program, "aTexCoord");
            matrixLocation = GLES20.glGetUniformLocation(program, "uTextureMatrix");
            outputMatrixLocation = GLES20.glGetUniformLocation(program, "uOutputMatrix");
            textureLocation = GLES20.glGetUniformLocation(program, "uTexture");
            checkBoundsLocation = GLES20.glGetUniformLocation(program, "uCheckBounds");
            positions = buffer(new float[]{-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f});
            texCoords = buffer(new float[]{0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f});
            android.opengl.Matrix.setIdentityM(matrix, 0);
            createSource();
        }

        private void createSource() {
            long measured = sizes.get(index);
            pump = new CameraFramePump(display, config, context, glVersion, index,
                    legacySize && measured == 0 ? 1920 : (int) (measured >>> 32),
                    legacySize && measured == 0 ? (index == 0 ? 990 : 1300) : (int) measured,
                    new CameraFramePump.Listener() {
                        private long awaitingPublicationNs;

                        @Override public boolean measureTexture() {
                            return index >= 1 && index <= 4 && listener.measureDirectionalTextures();
                        }
                        @Override public void textureSize(int w, int h, int actualW, int actualH, Throwable failure,
                                long requestedNs, long startedNs, long finishedNs) {
                            awaitingPublicationNs = finishedNs;
                            listener.onTextureSize(index, w, h, actualW, actualH, failure,
                                    requestedNs, startedNs, finishedNs);
                        }
                        @Override public void available() {
                            if (awaitingPublicationNs != 0) {
                                long measured = awaitingPublicationNs;
                                awaitingPublicationNs = 0;
                                long published = SystemClock.elapsedRealtimeNanos();
                                signalFrame();
                                listener.onFirstPublished(index, measured, published);
                            } else signalFrame();
                        }
                        @Override public void failed(Throwable error) {
                            reportSourceFailure(error);
                        }
                        @Override public void acquired(CameraFramePump.Acquisition sample) {
                            recordAcquisition(sample);
                        }
                        @Override public void priority(Object... fields) {
                            listener.onWorkerPriority(fields);
                        }
                    });
            try { pump.start(); }
            catch (Exception error) { throw new IllegalStateException("camera acquisition failed", error); }
            surface = pump.surface;
            DiagnosticEvent.camera("camera_source_worker_started", "source_index", index,
                    "worker", workerThreadName(index), "gl_version", glVersion);
        }

        private void refreshCaptureSize() {
            int width = 0, height = 0;
            for (Target target : targets) {
                if (!target.active || target.quiesced) continue;
                width = Math.max(width, target.mapping == null
                        ? target.width : target.mapping.captureWidth);
                height = Math.max(height, target.mapping == null
                        ? target.height : target.mapping.captureHeight);
            }
            pump.setOutputSize(width, height);
        }

        private void resetOutputStats() {
            stats.restart();
            droppedAtReport = pump.mailbox.dropped();
            outputAgeMaxNs = 0;
            outputAgeTotalNs = outputCpuTotalNs = outputCpuMaxNs = outputSamples = 0;
        }

        private boolean refreshAcquisitionStatsPolicy() {
            refreshFpsMeasurementPolicy();
            long revision = DiagnosticLogPolicy.revision();
            if (acquisitionPolicyRevision != revision) {
                acquisitionStats.restart();
                acquisitionWindowGeneration = Long.MIN_VALUE;
                acquisitionWindowFirstFrameNs = 0L;
                acquisitionWindowFinished = false;
                acquisitionPolicyRevision = revision;
            }
            return DiagnosticLogPolicy.extended();
        }

        private boolean refreshOutputStatsPolicy() {
            refreshFpsMeasurementPolicy();
            long revision = DiagnosticLogPolicy.revision();
            if (outputPolicyRevision != revision) {
                resetOutputStats();
                statsWindowGeneration = Long.MIN_VALUE;
                statsWindowFirstFrameNs = 0L;
                statsWindowFinished = false;
                outputPolicyRevision = revision;
            }
            return DiagnosticLogPolicy.extended();
        }

        private void updateTargetSize(Target target) {
            if (target.recording != null) {
                MotionCompositionLayout.Rect cell = MotionCompositionLayout.cameraRectForCell(
                        0, target.recording.width, target.recording.height);
                target.width = cell.width(); target.height = cell.height();
                return;
            }
            if (target.mapping != null) {
                CameraGpuOutput.FrameConfiguration frame = target.mapping.frameConfiguration();
                target.width = frame.width;
                target.height = frame.height;
                return;
            }
            require(EGL14.eglQuerySurface(display, target.eglSurface, EGL14.EGL_WIDTH, queriedSize, 0),
                    "downstream width query failed");
            target.width = queriedSize[0];
            require(EGL14.eglQuerySurface(display, target.eglSurface, EGL14.EGL_HEIGHT, queriedSize, 0),
                    "downstream height query failed");
            target.height = queriedSize[0];
        }

        // Only the acquisition thread touches this window; downstream swap stalls cannot lower it.
        private void recordAcquisition(CameraFramePump.Acquisition sample) {
            boolean policyExtended = refreshAcquisitionStatsPolicy();
            boolean collectStats = policyExtended && sample.metricsEnabled
                    && sample.policyRevision == DiagnosticLogPolicy.revision();
            long timestamp = sample.producerTimestampNs;
            FpsMeasurementWindow measurement = fpsWindow;
            long generation = measurement.id;
            boolean newBuffer = timestamp > lastAcquiredProducerTimestamp && timestamp > 0;
            boolean firstFrameCandidate = newBuffer && !measurement.firstFrameAcknowledged()
                    && (measurement.id == 0L || policyExtended);
            long started = sample.startedNs;
            if (started <= 0L && firstFrameCandidate)
                started = SystemClock.elapsedRealtimeNanos();
            boolean firstFrame = firstFrameCandidate && started >= measurement.requestedNs
                    && measurement.acknowledgeFirstFrame();
            boolean fpsWindowStarted = collectStats
                    && measurement.policyRevision == DiagnosticLogPolicy.revision()
                    && measurement.start(started, newBuffer ? timestamp : 0);
            if (firstFrame || fpsWindowStarted) {
                long firstFrameElapsedNs = started;
                postCoordinator(() -> {
                    if (firstFrame) listener.onFirstFrame(
                            index, generation, firstFrameElapsedNs);
                    if (fpsWindowStarted) {
                        coordinatorHandler.postDelayed(() -> {
                            if (closed || fpsWindow != measurement) return;
                            flushCommandMetrics("initial_fps_window_complete");
                            for (SourceWorker worker : workers) {
                                if (worker != null) worker.finishFpsWindow(measurement);
                            }
                        }, TimeUnit.NANOSECONDS.toMillis(FPS_STATS_WINDOW_NS));
                    }
                });
            }
            if (!collectStats) {
                if (newBuffer) lastAcquiredProducerTimestamp = timestamp;
                return;
            }
            if (acquisitionWindowGeneration != generation
                    || acquisitionWindowFirstFrameNs != measurement.startedNs) {
                acquisitionStats.restart();
                acquisitionStats.previousProducerTimestamp = lastAcquiredProducerTimestamp;
                acquisitionWindowGeneration = generation;
                acquisitionWindowFirstFrameNs = measurement.startedNs;
                acquisitionWindowFinished = false;
            }
            if (newBuffer) lastAcquiredProducerTimestamp = timestamp;
            boolean window = measurement.policyRevision == DiagnosticLogPolicy.revision()
                    && isFpsStatsWindowActive(started, generation, fpsWindow.id,
                    measurement.startedNs, measurement.untilNs);
            if (!acquisitionWindowFinished && measurement.untilNs > 0
                    && started >= measurement.untilNs) {
                acquisitionWindowFinished = true;
                Stats tail = acquisitionStats.finish(measurement.untilNs, 0, 0,
                        null, null, 0, pump.sourceWidth, pump.sourceHeight, "camera-acquire-" + index);
                publishStats(tail, true, generation);
            }
            Stats report = acquisitionStats.recordAcquisition(sample, pump.sourceWidth,
                    pump.sourceHeight, "camera-acquire-" + index);
            publishStats(report, window, generation);
        }

        private void finishAcquisitionStatsOnClose(int sourceWidth, int sourceHeight) {
            if (!refreshAcquisitionStatsPolicy()) return;
            FpsMeasurementWindow measurement = fpsWindow;
            long finishedNs = SystemClock.elapsedRealtimeNanos();
            Stats tail = acquisitionStats.finish(finishedNs, 0, 0,
                    null, null, 0, sourceWidth, sourceHeight,
                    "camera-acquire-" + index);
            if (tail == null) return;
            tail.sourceClosed = true;
            boolean window = isFpsStatsWindowActive(finishedNs, measurement.id, fpsWindow.id,
                    measurement.startedNs, measurement.untilNs);
            publishStats(tail, window, measurement.id);
        }

        private void finishFpsWindow(FpsMeasurementWindow measurement) {
            if (!DiagnosticLogPolicy.extended()
                    || measurement.policyRevision != DiagnosticLogPolicy.revision()) return;
            // Flush on the owning threads even if the OEM stopped delivering frames.
            pump.finishDiagnostics(() -> {
                if (released || !DiagnosticLogPolicy.extended()
                        || measurement.policyRevision != DiagnosticLogPolicy.revision()
                        || fpsWindow != measurement || acquisitionWindowFinished) return;
                acquisitionWindowFinished = true;
                publishStats(acquisitionStats.finish(measurement.untilNs, 0, 0,
                        null, null, 0, pump.sourceWidth, pump.sourceHeight,
                        "camera-acquire-" + index), true, measurement.id);
            });
            handler.post(() -> {
                if (released || !DiagnosticLogPolicy.extended()
                        || measurement.policyRevision != DiagnosticLogPolicy.revision()
                        || fpsWindow != measurement || statsWindowFinished) return;
                statsWindowFinished = true;
                publishOutputStats(stats.finish(measurement.untilNs, targets.size(), 0,
                        targetWidths, targetHeights, 0, pump.sourceWidth, pump.sourceHeight,
                        workerThreadName(index)), true, measurement.id);
            });
        }

        private void signalFrame() {
            if (released || closed) return;
            boolean collectStats = DiagnosticLogPolicy.extended();
            long nowNs = collectStats ? SystemClock.elapsedRealtimeNanos() : 0L;
            boolean post;
            synchronized (frameState) {
                if (collectStats) {
                    pendingFrameSignals++;
                    if (firstPendingSignalNs < 0L) firstPendingSignalNs = nowNs;
                }
                post = !renderQueued;
                renderQueued = true;
            }
            if (post) handler.post(renderTask);
        }

        private void render() {
            CriticalOperationTrace trace = CriticalOperationTrace.begin("camera_render_cycle", DiagnosticEvent::camera, "source_index", index);
            try { renderFrame(); } finally { CriticalOperationTrace.end(trace); }
        }
        private final DiagnosticTimingWindow fenceTiming = new DiagnosticTimingWindow("wait_us", "cpu_us");
        private void awaitFrame(int slot) {
            CriticalOperationTrace.phase("camera_wait_read_fence");
            boolean measured = fenceTiming.enabled();
            long start = measured ? System.nanoTime() : 0, cpu = measured ? android.os.Debug.threadCpuTimeNanos() : 0;
            try { pump.awaitRead(slot); }
            finally { if (measured) {
                Object[] report = fenceTiming.recordContext(SystemClock.elapsedRealtime(), new Object[]{"source_index", index, "slot", slot},
                        (System.nanoTime()-start)/1000, (android.os.Debug.threadCpuTimeNanos()-cpu)/1000);
                if (report != null) DiagnosticEvent.camera("camera_read_fence_metrics", report);
            } }
        }
        private void renderFrame() {
            long framePolicyRevision = DiagnosticLogPolicy.revision();
            boolean collectStats = DiagnosticLogPolicy.extended();
            long callbackStartedNs = collectStats ? SystemClock.elapsedRealtimeNanos() : 0L;
            int frameSignals;
            long queueDelayNs;
            synchronized (frameState) {
                frameSignals = collectStats ? pendingFrameSignals : 0;
                pendingFrameSignals = 0;
                queueDelayNs = !collectStats || firstPendingSignalNs < 0L
                        ? 0L : Math.max(0L, callbackStartedNs - firstPendingSignalNs);
                firstPendingSignalNs = -1L;
                renderQueued = false;
            }
            if (closed || released || sourceFailureReported.get() || pump == null) return;
            int slot = pump.mailbox.acquire();
            if (slot < 0) return;
            boolean transferred = false;
            try {
                renderSnapshot(slot, callbackStartedNs, frameSignals, queueDelayNs,
                        collectStats && framePolicyRevision == DiagnosticLogPolicy.revision(),
                        framePolicyRevision);
                if (!sourceFailureReported.get()) for (Target target : targets) {
                    if (target.recording == null || !target.active || target.retiring) continue;
                    makeCurrent(idleSurface);
                    pump.transferRead(slot);
                    transferred = target.recording.offer(index, pump, slot);
                    if (!transferred) awaitFrame(slot);
                    break;
                }
            } catch (Throwable error) {
                reportSourceFailure(error);
            } finally {
                try { if (!transferred) pump.releaseRead(slot); }
                catch (Throwable error) { reportSourceFailure(error); }
            }
        }

        private void renderSnapshot(int slot, long callbackStartedNs, int frameSignals,
                long queueDelayNs, boolean collectStats, long framePolicyRevision) {
            collectStats &= refreshOutputStatsPolicy()
                    && framePolicyRevision == DiagnosticLogPolicy.revision();
            FpsMeasurementWindow measurement = fpsWindow;
            long windowGeneration = measurement.id;
            if (collectStats && (windowGeneration != statsWindowGeneration
                    || statsWindowFirstFrameNs != measurement.startedNs)) {
                resetOutputStats();
                statsWindowGeneration = windowGeneration;
                statsWindowFirstFrameNs = measurement.startedNs;
                statsWindowFinished = false;
            }
            CameraFramePump.Frame frame = pump.frames[slot];
            long updateNs = 0;
            long producerTimestampNs = frame.producerNs;
            long acquiredFrameTimestampNanos = frame.acquiredNs;
            try {
                makeCurrent(idleSurface);
                awaitFrame(slot);
                textureName = frame.texture;
            } catch (Throwable error) {
                reportSourceFailure(error);
                return;
            }
            int targetCount = 0;
            int swapCount = 0;
            long preSwapTotalNs = 0L;
            long preSwapMaxNs = 0L;
            long swapWaitTotalNs = 0L;
            long swapWaitMaxNs = 0L;
            long drawMaxNs = 0L;
            long targetPixelsCurrent = 0L;
            int targetWidthMax = 0;
            int targetHeightMax = 0;
            int targetDimensionCount = 0;
            for (int i = targets.size() - 1; i >= 0; i--) {
                Target target = targets.get(i);
                if (target.recording != null) continue;
                if (target.quiesced || !shouldRenderTarget(index, target.index, target.active)) continue;
                try {
                    DrawTiming timing = draw(target, acquiredFrameTimestampNanos, collectStats);
                    if (timing == null) continue;
                    if (collectStats) {
                        targetCount++;
                        preSwapTotalNs += timing.preSwapNs;
                        preSwapMaxNs = Math.max(preSwapMaxNs, timing.preSwapNs);
                        swapWaitTotalNs += timing.swapWaitNs;
                        swapWaitMaxNs = Math.max(swapWaitMaxNs, timing.swapWaitNs);
                        drawMaxNs = Math.max(drawMaxNs, timing.preSwapNs + timing.swapWaitNs);
                        targetPixelsCurrent += (long) timing.width * timing.height;
                        targetWidthMax = Math.max(targetWidthMax, timing.width);
                        targetHeightMax = Math.max(targetHeightMax, timing.height);
                        if (targetDimensionCount < targetWidths.length) {
                            targetWidths[targetDimensionCount] = timing.width;
                            targetHeights[targetDimensionCount] = timing.height;
                            targetDimensionCount++;
                        }
                        swapCount++;
                        long age = Math.max(0, System.nanoTime() - acquiredFrameTimestampNanos);
                        outputAgeMaxNs = Math.max(outputAgeMaxNs, age);
                        outputAgeTotalNs += age;
                        outputCpuTotalNs += timing.cpuNs;
                        outputCpuMaxNs = Math.max(outputCpuMaxNs, timing.cpuNs);
                        outputSamples++;
                    }
                } catch (Throwable error) {
                    try { destroyTarget(target); }
                    catch (Throwable cleanup) { error.addSuppressed(cleanup); }
                    targets.remove(i);
                    resetOutputStats();
                    forgetTargetFromWorker(target);
                    Surface failedSurface = target.surface;
                    int failedIndex = target.index;
                    int failedRequestId = target.requestId;
                    int failedProducerEpoch = target.producerEpoch;
                    postCoordinator(() -> listener.onConsumerFailure(
                            failedSurface, failedIndex, failedRequestId,
                            failedProducerEpoch, error));
                }
            }
            try {
                makeCurrent(idleSurface);
                refreshCaptureSize();
            } catch (Throwable error) {
                reportSourceFailure(error);
                return;
            }
            boolean fpsWindowActive = collectStats
                    && measurement.policyRevision == DiagnosticLogPolicy.revision()
                    && isFpsStatsWindowActive(callbackStartedNs, windowGeneration, fpsWindow.id,
                    measurement.startedNs, measurement.untilNs);
            if (collectStats && !statsWindowFinished && measurement.untilNs > 0
                    && callbackStartedNs >= measurement.untilNs) {
                statsWindowFinished = true;
                // Flush only already collected frames; the current frame is outside the window.
                Stats tail = stats.finish(measurement.untilNs, targetCount,
                        targetPixelsCurrent, targetWidths, targetHeights, targetDimensionCount,
                        pump.sourceWidth, pump.sourceHeight, workerThreadName(index));
                publishOutputStats(tail, true, windowGeneration);
            }
            if (!collectStats) return;
            if (targetCount == 0) {
                resetOutputStats();
                return;
            }
            Stats report = stats.record(
                    callbackStartedNs,
                    producerTimestampNs,
                    updateNs,
                    preSwapTotalNs,
                    preSwapMaxNs,
                    swapWaitTotalNs,
                    swapWaitMaxNs,
                    drawMaxNs,
                    swapCount,
                    SystemClock.elapsedRealtimeNanos() - callbackStartedNs,
                    frameSignals,
                    Math.max(0, frameSignals - 1),
                    queueDelayNs,
                    targetCount,
                    targetPixelsCurrent,
                    targetWidthMax,
                    targetHeightMax,
                    targetWidths,
                    targetHeights,
                    targetDimensionCount,
                    pump.sourceWidth,
                    pump.sourceHeight,
                    workerThreadName(index));
            publishOutputStats(report, fpsWindowActive, windowGeneration);
        }

        private void publishOutputStats(Stats report, boolean window, long generation) {
            if (report == null) return;
            report.outputStage = true;
            long dropped = pump.mailbox.dropped();
            report.droppedSnapshots = dropped - droppedAtReport;
            droppedAtReport = dropped;
            report.outputAgeMaxNs = outputAgeMaxNs;
            report.outputAgeTotalNs = outputAgeTotalNs;
            report.outputCpuTotalNs = outputCpuTotalNs;
            report.outputCpuMaxNs = outputCpuMaxNs;
            report.outputSamples = outputSamples;
            outputAgeMaxNs = 0;
            outputAgeTotalNs = outputCpuTotalNs = outputCpuMaxNs = outputSamples = 0;
            publishStats(report, window, generation);
        }

        private void publishStats(Stats report, boolean fpsWindowActive, long windowGeneration) {
            if (report != null && DiagnosticLogPolicy.extended()
                    && fpsWindow.policyRevision == DiagnosticLogPolicy.revision()) {
                FpsMeasurementWindow measurement = fpsWindow;
                report.fpsWindow = fpsWindowActive;
                report.fpsWindowId = fpsWindowActive ? windowGeneration : 0L;
                report.requestedFps = fpsWindowActive ? measurement.requestedFps : 0;
                report.fpsRequestedNs = fpsWindowActive ? measurement.requestedNs : 0;
                report.fpsFirstFrameNs = fpsWindowActive ? measurement.startedNs : 0;
                Stats completed = report;
                if (completed.acquisitionMetrics != null) {
                    if (!coordinatorHandler.post(() -> {
                        completed.sourceRetired = !isCurrentWorker(this);
                        listener.onStats(index, completed);
                    })) {
                        DiagnosticEvent.camera("camera_stats_callback_rejected", "source_index", index,
                                "source_closed", completed.sourceClosed, "fps_window_id", completed.fpsWindowId);
                    }
                } else {
                    postCoordinator(() -> listener.onStats(index, completed));
                }
            }
        }

        private void postCoordinator(Runnable action) {
            if (!coordinatorHandler.post(() -> {
                if (isCurrentWorker(this)) action.run();
            })) {
                DiagnosticEvent.camera("camera_callback_rejected", "source_index", index, "reason", "coordinator_stopped");
            }
        }

        private void reportSourceFailure(Throwable error) {
            if (released || !sourceFailureReported.compareAndSet(false, true)) return;
            postCoordinator(() -> listener.onSourceFailure(index, error));
        }

        private final DiagnosticTimingWindow drawPhases = new DiagnosticTimingWindow("work_us", "cpu_us", "draw_us", "draw_cpu_us", "swap_us", "swap_cpu_us");
        private DrawTiming draw(Target target, long acquiredFrameTimestampNanos, boolean collectStats) throws Exception {
            if (target.quiesced) return null;
            CriticalOperationTrace trace = CriticalOperationTrace.begin("camera_output", DiagnosticEvent::camera,
                    "source_index", index, "request_id", target.requestId, "producer_epoch", target.producerEpoch,
                    "surface_identity", System.identityHashCode(target.surface), "frame_timestamp_ns", acquiredFrameTimestampNanos);
            try { return drawFrame(target, acquiredFrameTimestampNanos, collectStats); }
            finally { CriticalOperationTrace.end(trace); }
        }
        private DrawTiming drawFrame(Target target, long acquiredFrameTimestampNanos,
                boolean collectStats) throws Exception {
            long startedNs = SystemClock.elapsedRealtimeNanos();
            long frameAgeNs = Math.max(0, System.nanoTime() - acquiredFrameTimestampNanos);
            long cpuStartedNs = android.os.Debug.threadCpuTimeNanos();
            CameraGpuOutput.FrameConfiguration frame = target.mapping == null
                    ? null : target.mapping.frameConfiguration();
            boolean paneShaped = android.os.Build.VERSION.SDK_INT == 29;
            CameraDewarpRenderer.MappingRequest rendered = target.mapping == null
                    || target.mapping.lifecycleOnly ? null
                    : target.mesh.prepare(frame.mapping,
                            paneShaped ? target.mapping.captureWidth : frame.width,
                            paneShaped ? target.mapping.captureHeight : frame.height);
            // Keep the last presented buffer until the exact new mapping is ready.
            if (target.mapping != null && !target.mapping.lifecycleOnly && rendered == null) return null;
            EGLSurface output = target.eglSurface;
            if (frame != null && frame.slot == 1) {
                if (target.alternateEglSurface == EGL14.EGL_NO_SURFACE) {
                    target.alternateEglSurface = EGL14.eglCreateWindowSurface(display, config,
                            frame.alternate, new int[]{EGL14.EGL_NONE}, 0);
                    require(target.alternateEglSurface != EGL14.EGL_NO_SURFACE,
                            "alternate downstream EGL surface failed");
                }
                output = target.alternateEglSurface;
            }
            makeCurrent(output);
            if (target.mapping == null) updateTargetSize(target);
            else { target.width = frame.width; target.height = frame.height; }
            // EGL adopts a resized native window on buffer dequeue; never acknowledge the old size.
            boolean sizeReady = true;
            if (frame != null && !target.mapping.lifecycleOnly && target.sizedPresentation != frame.presentation) {
                require(EGL14.eglQuerySurface(display, output, EGL14.EGL_WIDTH, queriedSize, 0),
                        "staged output width query failed");
                sizeReady = queriedSize[0] == frame.width;
                require(EGL14.eglQuerySurface(display, output, EGL14.EGL_HEIGHT, queriedSize, 0),
                        "staged output height query failed");
                sizeReady &= queriedSize[0] == frame.height;
                if (sizeReady) target.sizedPresentation = frame.presentation;
            }
            GLES20.glViewport(0, 0, target.width, target.height);
            GLES20.glUseProgram(program);
            positions.position(0);
            texCoords.position(0);
            GLES20.glEnableVertexAttribArray(positionLocation);
            GLES20.glEnableVertexAttribArray(texCoordLocation);
            boolean corrected = rendered != null && rendered.config.enabled && !target.mesh.rawFallback;
            GLES20.glUniform1i(checkBoundsLocation, corrected ? 1 : 0);
            boolean directGeometry = target.mapping != null && !target.mapping.lifecycleOnly;
            GLES20.glUniformMatrix4fv(outputMatrixLocation, 1, false,
                    directGeometry ? frame.geometry : CameraGpuOutput.IDENTITY, 0);
            // Rotation/Fit can leave uncovered pixels even when fisheye correction is off.
            if (corrected || directGeometry) {
                GLES20.glClearColor(0, 0, 0, 1);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            }
            if (rendered == null) {
                GLES20.glVertexAttribPointer(positionLocation, 2, GLES20.GL_FLOAT, false, 0, positions);
                GLES20.glVertexAttribPointer(texCoordLocation, 2, GLES20.GL_FLOAT, false, 0, texCoords);
            } else {
                target.mesh.vertices.position(0);
                GLES20.glVertexAttribPointer(positionLocation, 2, GLES20.GL_FLOAT, false, 16, target.mesh.vertices);
                target.mesh.vertices.position(2);
                GLES20.glVertexAttribPointer(texCoordLocation, 2, GLES20.GL_FLOAT, false, 16, target.mesh.vertices);
            }
            GLES20.glUniformMatrix4fv(matrixLocation, 1, false, matrix, 0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureName);
            GLES20.glUniform1i(textureLocation, 0);
            if (rendered == null) GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            else {
                target.mesh.indices.position(0);
                GLES20.glDrawElements(GLES20.GL_TRIANGLES, target.mesh.indices.capacity(),
                        GLES20.GL_UNSIGNED_SHORT, target.mesh.indices);
            }
            require(GLES20.glGetError() == GLES20.GL_NO_ERROR, "GPU fanout draw failed");
            if (target.timestampFrames || rendered != null) {
                // Local monotonic time travels with the buffer, independent of the vendor clock.
                require(EGLExt.eglPresentationTimeANDROID(
                        display, output, acquiredFrameTimestampNanos),
                        "downstream frame timestamp failed");
            }
            CriticalOperationTrace.phase("camera_egl_swap");
            long swapCpuStarted = collectStats ? android.os.Debug.threadCpuTimeNanos() : 0;
            long swapStartedNs = SystemClock.elapsedRealtimeNanos();
            if (!EGL14.eglSwapBuffers(display, output)) {
                int eglError = EGL14.eglGetError();
                reportSwapFailure(target, eglError);
                throw new IllegalStateException("downstream buffer swap failed: source="
                        + target.index + " output=" + System.identityHashCode(target.surface)
                        + " request=" + target.requestId + " epoch=" + target.producerEpoch
                        + " retiring=" + target.retiring + " egl=" + eglError);
            }
            target.lastSwapNs = SystemClock.elapsedRealtimeNanos();
            long swapWaitNs = target.lastSwapNs - swapStartedNs;
            if (collectStats) {
                long end = SystemClock.elapsedRealtimeNanos(), cpuEnd = android.os.Debug.threadCpuTimeNanos();
                Object[] report = drawPhases.recordContext(SystemClock.elapsedRealtime(), new Object[]{
                        "source_index", index, "request_id", target.requestId, "producer_epoch", target.producerEpoch,
                        "surface_identity", System.identityHashCode(target.surface), "frame_timestamp_ns", acquiredFrameTimestampNanos},
                        (end-startedNs)/1000, (cpuEnd-cpuStartedNs)/1000,
                        (swapStartedNs-startedNs)/1000, (swapCpuStarted-cpuStartedNs)/1000,
                        swapWaitNs/1000, (cpuEnd-swapCpuStarted)/1000);
                if (report != null) DiagnosticEvent.camera("camera_output_phases", report);
            }
            if (!sizeReady) return null;
            if (rendered != null && target.acknowledgedToken != rendered.token) {
                target.mapping.applied(rendered.token, target.mesh.rawFallback,
                        target.mesh.vertices.capacity() / 4, target.mesh.generationNs);
                target.acknowledgedToken = rendered.token;
            }
            if (target.mapping != null) target.mapping.frame(acquiredFrameTimestampNanos, frame);
            if (outputSizeChanged(target.reportedWidth, target.reportedHeight,
                    target.width, target.height)) {
                target.reportedWidth = target.width;
                target.reportedHeight = target.height;
                int width = target.width, height = target.height;
                postCoordinator(() -> listener.onOutputSizeChanged(
                        target.index, target.requestId, target.producerEpoch, width, height));
            }
            if (swapWaitNs >= TimeUnit.MILLISECONDS.toNanos(100)
                    && swapStartedNs - target.lastStallReportNs >= STALL_REPORT_INTERVAL_NS) {
                target.lastStallReportNs = swapStartedNs;
                try {
                    Object[] evidence = {"request_id", target.requestId, "target_epoch", target.producerEpoch,
                            "width", target.width, "height", target.height,
                            "frame_age_before_draw_ms", frameAgeNs / 1_000_000L,
                            "frame_acquired_monotonic_ns", acquiredFrameTimestampNanos,
                            "pre_swap_ms", (swapStartedNs - startedNs) / 1_000_000L,
                            "draw_cpu_ns", android.os.Debug.threadCpuTimeNanos() - cpuStartedNs,
                            "retiring", target.retiring};
                    postCoordinator(() -> listener.onTargetStall(
                            target.surface, target.index, swapWaitNs, evidence));
                } catch (Throwable error) {
                    DiagnosticEvent.camera("camera_stall_listener_failed", "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(error));
                }
            }
            DrawTiming timing = target.timing;
            timing.cpuNs = collectStats ? android.os.Debug.threadCpuTimeNanos() - cpuStartedNs : 0;
            timing.preSwapNs = collectStats ? swapStartedNs - startedNs : 0L;
            timing.swapWaitNs = collectStats ? swapWaitNs : 0L;
            timing.width = target.width;
            timing.height = target.height;
            return timing;
        }

        private void releaseResources() {
            Throwable first = null;
            try {
                if (display != EGL14.EGL_NO_DISPLAY
                        && context != EGL14.EGL_NO_CONTEXT
                        && idleSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(display, idleSurface, idleSurface, context);
                }
            } catch (Throwable error) {
                first = error;
            }
            for (Target target : new ArrayList<>(targets)) {
                try {
                    destroyTarget(target);
                } catch (Throwable error) {
                    if (first == null) first = error;
                    else if (first != error) first.addSuppressed(error);
                }
            }
            targets.clear();
            CameraFramePump closingPump = pump;
            int sourceWidth = closingPump != null ? closingPump.sourceWidth : 0;
            int sourceHeight = closingPump != null ? closingPump.sourceHeight : 0;
            try { if (closingPump != null) closingPump.close(); }
            catch (Throwable error) {
                if (first == null) first = error;
                else if (first != error) first.addSuppressed(error);
            }
            finally {
                pump = null;
                try { finishAcquisitionStatsOnClose(sourceWidth, sourceHeight); }
                catch (Throwable error) {
                    if (first == null) first = error;
                    else if (first != error) first.addSuppressed(error);
                }
            }
            surface = null;
            if (program != 0) {
                try {
                    GLES20.glDeleteProgram(program);
                } catch (Throwable error) {
                    if (first == null) first = error;
                    else if (first != error) first.addSuppressed(error);
                }
                program = 0;
            }
            try {
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    if (idleSurface != EGL14.EGL_NO_SURFACE) {
                        EGL14.eglDestroySurface(display, idleSurface);
                    }
                    if (context != EGL14.EGL_NO_CONTEXT) {
                        EGL14.eglDestroyContext(display, context);
                    }
                }
            } catch (Throwable error) {
                if (first == null) first = error;
                else if (first != error) first.addSuppressed(error);
            }
            idleSurface = EGL14.EGL_NO_SURFACE;
            context = EGL14.EGL_NO_CONTEXT;
            if (first != null) throw new IllegalStateException("source worker cleanup failed", first);
        }

        private void makeCurrent(EGLSurface value) {
            require(EGL14.eglMakeCurrent(display, value, value, context),
                    "EGL makeCurrent failed");
        }

        private <T> T call(CameraCommandMetrics.Command command, Callable<T> callable)
                throws Exception {
            if (Looper.myLooper() == thread.getLooper()) {
                return runMeasured(command, callable, true);
            }
            SerializedCall<T> call = new SerializedCall<>();
            if (!handler.post(() -> call.run(() ->
                    runMeasured(command, callable, false)))) {
                IllegalStateException error = new IllegalStateException(
                        "camera source worker stopped");
                command.complete(CameraCommandMetrics.Outcome.POST_REJECT,
                        command.collectMetrics() ? SystemClock.elapsedRealtimeNanos() : 0L, error);
                throw error;
            }
            if (!call.await(CALL_TIMEOUT_MS) && call.cancelIfQueued()) {
                TimeoutException error = new TimeoutException(
                        "camera source worker operation queue timed out");
                command.complete(CameraCommandMetrics.Outcome.QUEUED_CANCEL,
                        command.collectMetrics() ? SystemClock.elapsedRealtimeNanos() : 0L, error);
                throw error;
            }
            return call.result();
        }

    }

    private <T> T call(CameraCommandMetrics.Command command, Callable<T> callable)
            throws Exception {
        if (Looper.myLooper() == coordinatorThread.getLooper()) {
            return runMeasured(command, callable, true);
        }
        SerializedCall<T> call = new SerializedCall<>();
        if (!coordinatorHandler.post(() -> call.run(() ->
                runMeasured(command, callable, false)))) {
            IllegalStateException error = new IllegalStateException(
                    "camera source coordinator stopped");
            command.complete(CameraCommandMetrics.Outcome.POST_REJECT,
                    command.collectMetrics() ? SystemClock.elapsedRealtimeNanos() : 0L, error);
            throw error;
        }
        if (!call.await(CALL_TIMEOUT_MS) && call.cancelIfQueued()) {
            TimeoutException error = new TimeoutException(
                    "camera source operation queue timed out");
            command.complete(CameraCommandMetrics.Outcome.QUEUED_CANCEL,
                    command.collectMetrics() ? SystemClock.elapsedRealtimeNanos() : 0L, error);
            throw error;
        }
        return call.result();
    }

    private <T> T callFinal(CameraCommandMetrics.Command command, Callable<T> callable)
            throws Exception {
        if (Looper.myLooper() == coordinatorThread.getLooper()) {
            return runMeasured(command, callable, true);
        }
        SerializedCall<T> call = new SerializedCall<>();
        if (!coordinatorHandler.post(() -> call.run(() ->
                runMeasured(command, callable, false)))) {
            IllegalStateException error = new IllegalStateException(
                    "camera source coordinator stopped before cleanup");
            command.complete(CameraCommandMetrics.Outcome.POST_REJECT,
                    command.collectMetrics() ? SystemClock.elapsedRealtimeNanos() : 0L, error);
            throw error;
        }
        return awaitFinalizer(call);
    }

    private static <T> T runMeasured(CameraCommandMetrics.Command command,
            Callable<T> operation, boolean inline) throws Exception {
        if (command.collectMetrics()) command.started(SystemClock.elapsedRealtimeNanos(), inline);
        try {
            T value = operation.call();
            command.complete(CameraCommandMetrics.Outcome.SUCCESS,
                    command.collectMetrics() ? SystemClock.elapsedRealtimeNanos() : 0L, null);
            return value;
        } catch (Exception error) {
            command.complete(CameraCommandMetrics.Outcome.FAILURE,
                    command.collectMetrics() ? SystemClock.elapsedRealtimeNanos() : 0L, error);
            throw error;
        } catch (Error error) {
            command.complete(CameraCommandMetrics.Outcome.FAILURE,
                    command.collectMetrics() ? SystemClock.elapsedRealtimeNanos() : 0L, error);
            throw error;
        }
    }

    private CameraCommandMetrics.Command command(CameraCommandMetrics.Operation operation,
            int workerIndex, CameraCommandMetrics.Context context) {
        return commandMetrics.begin(operation, workerIndex, context,
                DiagnosticLogPolicy.extended() ? SystemClock.elapsedRealtimeNanos() : 0L);
    }

    private static CameraCommandMetrics.Context context(int sourceIndex, int requestId,
            int producerEpoch, Surface surface, boolean recordingOutput) {
        return new CameraCommandMetrics.Context(sourceIndex, requestId, producerEpoch,
                surface == null ? -1 : System.identityHashCode(surface), recordingOutput);
    }

    private <T> T measure(CameraCommandMetrics.Command command,
            CameraCommandMetrics.Phase phase, Callable<T> operation) throws Exception {
        if (!command.collectMetrics()) {
            try {
                return operation.call();
            } catch (Exception error) {
                command.phase(phase, 0L, 0L, error);
                throw error;
            } catch (Error error) {
                command.phase(phase, 0L, 0L, error);
                throw error;
            }
        }
        long startedNs = SystemClock.elapsedRealtimeNanos();
        try {
            T value = operation.call();
            command.phase(phase, startedNs, SystemClock.elapsedRealtimeNanos(), null);
            return value;
        } catch (Exception error) {
            command.phase(phase, startedNs, SystemClock.elapsedRealtimeNanos(), error);
            throw error;
        } catch (Error error) {
            command.phase(phase, startedNs, SystemClock.elapsedRealtimeNanos(), error);
            throw error;
        }
    }

    private void publishCommandStats(CameraCommandMetrics.Report report) {
        try {
            listener.onCommandStats(report);
        } catch (Throwable error) {
            try {
                DiagnosticEvent.camera("camera_stats_delivery_failed", "operation", report.operation.key,
                        "worker", report.workerIndex, "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(error));
            } catch (Throwable ignored) { }
        }
    }

    private void flushWorkerCommandMetrics(int index, String reason) {
        try {
            long nowNs = DiagnosticLogPolicy.extended()
                    ? SystemClock.elapsedRealtimeNanos() : 0L;
            commandMetrics.flushWorker(index, reason, nowNs);
        } catch (Throwable error) {
            try { DiagnosticEvent.camera("camera_stats_flush_failed", "source_index", index, "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(error)); }
            catch (Throwable ignored) { }
        }
    }

    private void flushCommandMetrics(String reason) {
        try {
            long nowNs = DiagnosticLogPolicy.extended()
                    ? SystemClock.elapsedRealtimeNanos() : 0L;
            commandMetrics.flushAll(reason, nowNs);
        } catch (Throwable error) {
            try { DiagnosticEvent.camera("camera_stats_flush_failed", "reason", reason, "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(error)); }
            catch (Throwable ignored) { }
        }
    }

    static <T> T awaitFinalizer(SerializedCall<T> call) throws Exception {
        return call.result();
    }

    static <T> T callUninterruptibly(Callable<T> callable) throws Exception {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return callable.call();
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    static void closeWorkers(WorkerFinalizer[] finalizers) throws Exception {
        if (finalizers == null) return;
        Throwable first = null;
        for (WorkerFinalizer finalizer : finalizers) {
            if (finalizer == null) continue;
            try {
                finalizer.dispatchClose();
            } catch (Throwable error) {
                if (first == null) first = error;
                else first.addSuppressed(error);
            }
        }
        for (WorkerFinalizer finalizer : finalizers) {
            if (finalizer == null) continue;
            try {
                finalizer.awaitClose();
            } catch (Throwable error) {
                if (first == null) first = error;
                else first.addSuppressed(error);
            }
        }
        if (first instanceof Exception) throw (Exception) first;
        if (first != null) throw new Exception(first);
    }

    static final class SerializedCall<T> {
        private boolean started;
        private boolean cancelled;
        private boolean complete;
        private T value;
        private Throwable error;

        synchronized void run(Callable<T> callable) {
            if (cancelled) return;
            started = true;
            try {
                value = callable.call();
            } catch (Throwable failure) {
                error = failure;
            } finally {
                complete = true;
                notifyAll();
            }
        }

        synchronized boolean await(long timeoutMs) throws InterruptedException {
            if (!complete) wait(timeoutMs);
            return complete;
        }

        synchronized boolean cancelIfQueued() {
            if (complete || started) return false;
            cancelled = true;
            complete = true;
            notifyAll();
            return true;
        }

        synchronized T result() throws Exception {
            while (!complete) wait();
            if (cancelled) throw new TimeoutException("camera source operation cancelled");
            if (error instanceof Exception) throw (Exception) error;
            if (error != null) throw new Exception(error);
            return value;
        }
    }

    static FloatBuffer buffer(float[] values) {
        FloatBuffer result = ByteBuffer.allocateDirect(values.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        result.put(values).position(0);
        return result;
    }

    private static void requireIndex(int index) {
        if (index < 0 || index > MAX_INDEX) {
            throw new IllegalArgumentException("Preview index must be 0..4");
        }
    }

    private static void require(boolean value, String message) {
        if (!value) throw new IllegalStateException(message);
    }

    static final class Stats {
        final long intervalNs;
        final int callbacks;
        final int frameSignals;
        final int renderedFrames;
        final int coalescedFrames;
        final long queueDelayTotalNs;
        final long queueDelayAvgNs;
        final long queueDelayMaxNs;
        final String workerName;
        final int callbackGaps;
        final long callbackGapTotalNs;
        final long callbackGapMaxNs;
        final long updateTotalNs;
        final long updateMaxNs;
        final int producerTimestampRepeated;
        final int producerTimestampInvalid;
        final int swaps;
        final long preSwapTotalNs;
        final long preSwapMaxNs;
        final long swapWaitTotalNs;
        final long swapWaitMaxNs;
        final long drawMaxNs;
        final long renderTotalNs;
        final long renderMaxNs;
        final int targetsCurrent;
        final int targetsMax;
        final long targetPixelsCurrent;
        final long targetPixelsMax;
        final int targetWidthMax;
        final int targetHeightMax;
        final String targetDimensions;
        final int sourceWidth;
        final int sourceHeight;
        boolean fpsWindow;
        long fpsWindowId;
        int requestedFps;
        long fpsRequestedNs;
        long fpsFirstFrameNs;
        boolean outputStage;
        long droppedSnapshots;
        long outputAgeMaxNs;
        long outputAgeTotalNs, outputCpuTotalNs, outputCpuMaxNs;
        int outputSamples;
        AcquisitionMetrics acquisitionMetrics;
        boolean sourceClosed;
        boolean sourceRetired;

        Stats(
                long intervalNs,
                int callbacks,
                int frameSignals,
                int renderedFrames,
                int coalescedFrames,
                long queueDelayTotalNs,
                long queueDelayMaxNs,
                String workerName,
                int callbackGaps,
                long callbackGapTotalNs,
                long callbackGapMaxNs,
                long updateTotalNs,
                long updateMaxNs,
                int producerTimestampRepeated,
                int producerTimestampInvalid,
                int swaps,
                long preSwapTotalNs,
                long preSwapMaxNs,
                long swapWaitTotalNs,
                long swapWaitMaxNs,
                long drawMaxNs,
                long renderTotalNs,
                long renderMaxNs,
                int targetsCurrent,
                int targetsMax,
                long targetPixelsCurrent,
                long targetPixelsMax,
                int targetWidthMax,
                int targetHeightMax,
                String targetDimensions,
                int sourceWidth,
                int sourceHeight) {
            this.intervalNs = intervalNs;
            this.callbacks = callbacks;
            this.frameSignals = frameSignals;
            this.renderedFrames = renderedFrames;
            this.coalescedFrames = coalescedFrames;
            this.queueDelayTotalNs = queueDelayTotalNs;
            this.queueDelayAvgNs = renderedFrames <= 0
                    ? 0L : queueDelayTotalNs / renderedFrames;
            this.queueDelayMaxNs = queueDelayMaxNs;
            this.workerName = workerName;
            this.callbackGaps = callbackGaps;
            this.callbackGapTotalNs = callbackGapTotalNs;
            this.callbackGapMaxNs = callbackGapMaxNs;
            this.updateTotalNs = updateTotalNs;
            this.updateMaxNs = updateMaxNs;
            this.producerTimestampRepeated = producerTimestampRepeated;
            this.producerTimestampInvalid = producerTimestampInvalid;
            this.swaps = swaps;
            this.preSwapTotalNs = preSwapTotalNs;
            this.preSwapMaxNs = preSwapMaxNs;
            this.swapWaitTotalNs = swapWaitTotalNs;
            this.swapWaitMaxNs = swapWaitMaxNs;
            this.drawMaxNs = drawMaxNs;
            this.renderTotalNs = renderTotalNs;
            this.renderMaxNs = renderMaxNs;
            this.targetsCurrent = targetsCurrent;
            this.targetsMax = targetsMax;
            this.targetPixelsCurrent = targetPixelsCurrent;
            this.targetPixelsMax = targetPixelsMax;
            this.targetWidthMax = targetWidthMax;
            this.targetHeightMax = targetHeightMax;
            this.targetDimensions = targetDimensions;
            this.sourceWidth = sourceWidth;
            this.sourceHeight = sourceHeight;
        }
    }

    static final class FpsMeasurementWindow {
        final long id, requestedNs, policyRevision;
        final int requestedFps;
        volatile long startedNs, untilNs;
        private volatile boolean firstFrameAcknowledged;

        FpsMeasurementWindow(long id, int requestedFps, long requestedNs) {
            this(id, requestedFps, requestedNs, DiagnosticLogPolicy.revision());
        }

        FpsMeasurementWindow(long id, int requestedFps, long requestedNs,
                long policyRevision) {
            this.id = id;
            this.requestedFps = requestedFps;
            this.requestedNs = requestedNs;
            this.policyRevision = policyRevision;
        }

        boolean start(long elapsedNs, long producerTimestampNs) {
            if (id <= 0 || startedNs != 0 || producerTimestampNs <= 0 || elapsedNs < requestedNs)
                return false;
            synchronized (this) {
                if (startedNs != 0) return false;
                untilNs = elapsedNs + FPS_STATS_WINDOW_NS;
                startedNs = elapsedNs;
                return true;
            }
        }

        boolean firstFrameAcknowledged() {
            return firstFrameAcknowledged;
        }

        synchronized boolean acknowledgeFirstFrame() {
            if (firstFrameAcknowledged) return false;
            firstFrameAcknowledged = true;
            return true;
        }
    }

    static final class StatsWindow {
        private long startedNs = -1L;
        private long previousCallbackNs = -1L;
        private int callbacks;
        private int frameSignals;
        private int renderedFrames;
        private int coalescedFrames;
        private long queueDelayTotalNs;
        private long queueDelayMaxNs;
        private int callbackGaps;
        private long callbackGapTotalNs;
        private long callbackGapMaxNs;
        private long updateTotalNs;
        private long updateMaxNs;
        private long previousProducerTimestamp = -1L;
        private int producerTimestampRepeated;
        private int producerTimestampInvalid;
        private int swaps;
        private long preSwapTotalNs;
        private long preSwapMaxNs;
        private long swapWaitTotalNs;
        private long swapWaitMaxNs;
        private long drawMaxNs;
        private long renderTotalNs;
        private long renderMaxNs;
        private int targetsMax;
        private long targetPixelsMax;
        private int targetWidthMax;
        private int targetHeightMax;
        private String targetDimensions = "";
        private final AcquisitionMetricsWindow acquisition = new AcquisitionMetricsWindow();

        void restart() {
            reset(-1L);
        }

        Stats recordAcquisition(CameraFramePump.Acquisition sample,
                int sourceWidth, int sourceHeight, String workerName) {
            if (startedNs < 0L) startedNs = sample.startedNs;
            acquisition.record(sample);
            return record(sample.startedNs, sample.producerTimestampNs, sample.updateNs,
                    0, 0, 0, 0, 0, 0,
                    sample.inputCycleNs, sample.signals, Math.max(0, sample.signals - 1),
                    0, 0, 0, 0, 0, null, null, 0,
                    sourceWidth, sourceHeight, workerName);
        }

        Stats record(
                long callbackNs,
                long producerTimestampNs,
                long updateNs,
                long framePreSwapTotalNs,
                long framePreSwapMaxNs,
                long frameSwapWaitTotalNs,
                long frameSwapWaitMaxNs,
                long frameDrawMaxNs,
                int frameSwaps,
                long renderNs,
                int targetsCurrent,
                long targetPixelsCurrent,
                int frameTargetWidthMax,
                int frameTargetHeightMax,
                int[] frameTargetWidths,
                int[] frameTargetHeights,
                int frameTargetCount,
                int sourceWidth,
                int sourceHeight) {
            return record(callbackNs, producerTimestampNs, updateNs,
                    framePreSwapTotalNs, framePreSwapMaxNs, frameSwapWaitTotalNs,
                    frameSwapWaitMaxNs, frameDrawMaxNs, frameSwaps, renderNs,
                    1, 0, 0L, targetsCurrent, targetPixelsCurrent,
                    frameTargetWidthMax, frameTargetHeightMax, frameTargetWidths,
                    frameTargetHeights, frameTargetCount, sourceWidth, sourceHeight, "");
        }

        Stats record(
                long callbackNs,
                long producerTimestampNs,
                long updateNs,
                long framePreSwapTotalNs,
                long framePreSwapMaxNs,
                long frameSwapWaitTotalNs,
                long frameSwapWaitMaxNs,
                long frameDrawMaxNs,
                int frameSwaps,
                long renderNs,
                int frameSignalCount,
                int frameCoalescedCount,
                long frameQueueDelayNs,
                int targetsCurrent,
                long targetPixelsCurrent,
                int frameTargetWidthMax,
                int frameTargetHeightMax,
                int[] frameTargetWidths,
                int[] frameTargetHeights,
                int frameTargetCount,
                int sourceWidth,
                int sourceHeight,
                String workerName) {
            if (startedNs < 0L) startedNs = callbackNs;
            if (previousCallbackNs >= 0L) {
                long gap = Math.max(0L, callbackNs - previousCallbackNs);
                callbackGaps++;
                callbackGapTotalNs += gap;
                callbackGapMaxNs = Math.max(callbackGapMaxNs, gap);
            }
            previousCallbackNs = callbackNs;
            callbacks++;
            frameSignals += Math.max(0, frameSignalCount);
            renderedFrames++;
            coalescedFrames += Math.max(0, frameCoalescedCount);
            queueDelayTotalNs += Math.max(0L, frameQueueDelayNs);
            queueDelayMaxNs = Math.max(queueDelayMaxNs, frameQueueDelayNs);
            recordProducerTimestamp(producerTimestampNs);
            updateTotalNs += Math.max(0L, updateNs);
            updateMaxNs = Math.max(updateMaxNs, updateNs);
            swaps += Math.max(0, frameSwaps);
            preSwapTotalNs += Math.max(0L, framePreSwapTotalNs);
            preSwapMaxNs = Math.max(preSwapMaxNs, framePreSwapMaxNs);
            swapWaitTotalNs += Math.max(0L, frameSwapWaitTotalNs);
            swapWaitMaxNs = Math.max(swapWaitMaxNs, frameSwapWaitMaxNs);
            drawMaxNs = Math.max(drawMaxNs, frameDrawMaxNs);
            renderTotalNs += Math.max(0L, renderNs);
            renderMaxNs = Math.max(renderMaxNs, renderNs);
            targetsMax = Math.max(targetsMax, targetsCurrent);
            targetPixelsMax = Math.max(targetPixelsMax, targetPixelsCurrent);
            targetWidthMax = Math.max(targetWidthMax, frameTargetWidthMax);
            targetHeightMax = Math.max(targetHeightMax, frameTargetHeightMax);
            if (callbackNs - startedNs < STATS_INTERVAL_NS) return null;
            return finish(callbackNs, targetsCurrent, targetPixelsCurrent,
                    frameTargetWidths, frameTargetHeights, frameTargetCount,
                    sourceWidth, sourceHeight, workerName);
        }

        Stats finish(long endNs, int targetsCurrent, long targetPixelsCurrent,
                int[] frameTargetWidths, int[] frameTargetHeights, int frameTargetCount,
                int sourceWidth, int sourceHeight, String workerName) {
            if (callbacks == 0 || startedNs < 0L || endNs <= startedNs) return null;
            targetDimensions = formatDimensions(
                    frameTargetWidths, frameTargetHeights, frameTargetCount);
            Stats result = new Stats(
                    endNs - startedNs,
                    callbacks, frameSignals, renderedFrames, coalescedFrames,
                    queueDelayTotalNs, queueDelayMaxNs, workerName,
                    callbackGaps, callbackGapTotalNs, callbackGapMaxNs,
                    updateTotalNs, updateMaxNs,
                    producerTimestampRepeated, producerTimestampInvalid,
                    swaps, preSwapTotalNs, preSwapMaxNs, swapWaitTotalNs,
                    swapWaitMaxNs, drawMaxNs, renderTotalNs, renderMaxNs,
                    targetsCurrent, targetsMax, targetPixelsCurrent, targetPixelsMax,
                    targetWidthMax, targetHeightMax, targetDimensions,
                    sourceWidth, sourceHeight);
            result.acquisitionMetrics = acquisition.finish();
            long lastProducerTimestamp = previousProducerTimestamp;
            long lastCallbackNs = previousCallbackNs;
            reset(endNs);
            previousProducerTimestamp = lastProducerTimestamp;
            previousCallbackNs = lastCallbackNs;
            return result;
        }

        private static String formatDimensions(int[] widths, int[] heights, int count) {
            if (widths == null || heights == null || count <= 0) return "";
            int safeCount = Math.min(count, Math.min(widths.length, heights.length));
            StringBuilder value = new StringBuilder(safeCount * 12);
            for (int i = 0; i < safeCount; i++) {
                if (i > 0) value.append(';');
                value.append(widths[i]).append('x').append(heights[i]);
            }
            return value.toString();
        }

        private void recordProducerTimestamp(long timestamp) {
            // Vendor units/clock are unverified: only equality and ordering are meaningful.
            if (timestamp <= 0L) {
                producerTimestampInvalid++;
                return;
            }
            if (previousProducerTimestamp > 0L) {
                if (timestamp == previousProducerTimestamp) {
                    producerTimestampRepeated++;
                } else if (timestamp < previousProducerTimestamp) {
                    producerTimestampInvalid++;
                    return;
                }
            }
            previousProducerTimestamp = timestamp;
        }

        private void reset(long callbackNs) {
            startedNs = callbackNs;
            previousCallbackNs = -1L;
            previousProducerTimestamp = -1L;
            callbacks = 0;
            frameSignals = 0;
            renderedFrames = 0;
            coalescedFrames = 0;
            queueDelayTotalNs = 0L;
            queueDelayMaxNs = 0L;
            callbackGaps = 0;
            callbackGapTotalNs = 0L;
            callbackGapMaxNs = 0L;
            updateTotalNs = 0L;
            updateMaxNs = 0L;
            producerTimestampRepeated = 0;
            producerTimestampInvalid = 0;
            swaps = 0;
            preSwapTotalNs = 0L;
            preSwapMaxNs = 0L;
            swapWaitTotalNs = 0L;
            swapWaitMaxNs = 0L;
            drawMaxNs = 0L;
            renderTotalNs = 0L;
            renderMaxNs = 0L;
            targetsMax = 0;
            targetPixelsMax = 0L;
            targetWidthMax = 0;
            targetHeightMax = 0;
            targetDimensions = "";
            acquisition.restart();
        }
    }

    static final class AcquisitionMetrics {
        final int inputCalls, signals, allocations, snapshotCopies;
        final int invalidTimestamps, repeatedTimestamps;
        final int skippedNoPreparedBuffer, skippedGpuBusy, skippedMailboxBusy;
        final long queueTotalNs, queueMaxNs;
        final long preparationTotalNs, preparationMaxNs;
        final long updateTotalNs, updateMaxNs;
        final long copyTotalNs, copyMaxNs;
        final long fenceTotalNs, fenceMaxNs;
        final long releaseTotalNs, releaseMaxNs;
        final long cycleTotalNs, cycleMaxNs;

        AcquisitionMetrics(AcquisitionMetricsWindow value) {
            inputCalls = value.inputCalls;
            signals = value.signals;
            allocations = value.allocations;
            snapshotCopies = value.snapshotCopies;
            invalidTimestamps = value.invalidTimestamps;
            repeatedTimestamps = value.repeatedTimestamps;
            skippedNoPreparedBuffer = value.skippedNoPreparedBuffer;
            skippedGpuBusy = value.skippedGpuBusy;
            skippedMailboxBusy = value.skippedMailboxBusy;
            queueTotalNs = value.queueTotalNs;
            queueMaxNs = value.queueMaxNs;
            preparationTotalNs = value.preparationTotalNs;
            preparationMaxNs = value.preparationMaxNs;
            updateTotalNs = value.updateTotalNs;
            updateMaxNs = value.updateMaxNs;
            copyTotalNs = value.copyTotalNs;
            copyMaxNs = value.copyMaxNs;
            fenceTotalNs = value.fenceTotalNs;
            fenceMaxNs = value.fenceMaxNs;
            releaseTotalNs = value.releaseTotalNs;
            releaseMaxNs = value.releaseMaxNs;
            cycleTotalNs = value.cycleTotalNs;
            cycleMaxNs = value.cycleMaxNs;
        }
    }

    private static final class AcquisitionMetricsWindow {
        int inputCalls, signals, allocations, snapshotCopies;
        int invalidTimestamps, repeatedTimestamps;
        int skippedNoPreparedBuffer, skippedGpuBusy, skippedMailboxBusy;
        long queueTotalNs, queueMaxNs;
        long preparationTotalNs, preparationMaxNs;
        long updateTotalNs, updateMaxNs;
        long copyTotalNs, copyMaxNs;
        long fenceTotalNs, fenceMaxNs;
        long releaseTotalNs, releaseMaxNs;
        long cycleTotalNs, cycleMaxNs;

        void record(CameraFramePump.Acquisition sample) {
            inputCalls++;
            signals += Math.max(0, sample.signals);
            if (sample.allocated) allocations++;
            if (sample.copied) snapshotCopies++;
            if (sample.invalidTimestamp) invalidTimestamps++;
            if (sample.repeatedTimestamp) repeatedTimestamps++;
            if (sample.noPreparedBuffer) skippedNoPreparedBuffer++;
            if (sample.gpuBusy) skippedGpuBusy++;
            if (sample.mailboxBusy) skippedMailboxBusy++;
            queueTotalNs += add(sample.queueNs);
            queueMaxNs = Math.max(queueMaxNs, sample.queueNs);
            preparationTotalNs += add(sample.preparationNs);
            preparationMaxNs = Math.max(preparationMaxNs, sample.preparationNs);
            updateTotalNs += add(sample.updateNs);
            updateMaxNs = Math.max(updateMaxNs, sample.updateNs);
            releaseTotalNs += add(sample.releaseNs);
            releaseMaxNs = Math.max(releaseMaxNs, sample.releaseNs);
            cycleTotalNs += add(sample.inputCycleNs);
            cycleMaxNs = Math.max(cycleMaxNs, sample.inputCycleNs);
            if (sample.copied) {
                copyTotalNs += add(sample.copyNs);
                copyMaxNs = Math.max(copyMaxNs, sample.copyNs);
                fenceTotalNs += add(sample.fenceNs);
                fenceMaxNs = Math.max(fenceMaxNs, sample.fenceNs);
            }
        }

        AcquisitionMetrics finish() {
            if (inputCalls == 0) return null;
            AcquisitionMetrics result = new AcquisitionMetrics(this);
            restart();
            return result;
        }

        void restart() {
            inputCalls = signals = allocations = snapshotCopies = 0;
            invalidTimestamps = repeatedTimestamps = 0;
            skippedNoPreparedBuffer = skippedGpuBusy = skippedMailboxBusy = 0;
            queueTotalNs = queueMaxNs = preparationTotalNs = preparationMaxNs = 0L;
            updateTotalNs = updateMaxNs = copyTotalNs = copyMaxNs = 0L;
            fenceTotalNs = fenceMaxNs = releaseTotalNs = releaseMaxNs = 0L;
            cycleTotalNs = cycleMaxNs = 0L;
        }

        private static long add(long durationNs) {
            return Math.max(0L, durationNs);
        }
    }

    private static final class DrawTiming {
        long cpuNs;
        long preSwapNs;
        long swapWaitNs;
        int width;
        int height;
    }

    private final class Target {
        final SourceWorker worker;
        final Surface surface;
        final int index;
        final EGLSurface eglSurface;
        EGLSurface alternateEglSurface = EGL14.EGL_NO_SURFACE;
        final int requestId;
        final int producerEpoch;
        long lastStallReportNs, lastSwapNs;
        int width;
        int height;
        int reportedWidth = -1;
        int reportedHeight = -1;
        boolean active = true;
        volatile boolean quiesced;
        boolean timestampFrames;
        boolean retiring;
        CameraGpuOutput.Binding mapping;
        MotionRecordingOutput recording;
        final MappingMesh mesh;
        final DrawTiming timing = new DrawTiming();
        long acknowledgedToken = -1;
        long sizedPresentation = -1;

        Target(SourceWorker worker, Surface surface, int index, EGLSurface eglSurface,
                int requestId, int producerEpoch) {
            this.worker = worker;
            this.mesh = new MappingMesh(meshCache, worker::signalFrame);
            this.surface = surface;
            this.index = index;
            this.eglSurface = eglSurface;
            this.requestId = requestId;
            this.producerEpoch = producerEpoch;
        }
    }

    static final class MappingMesh {
        private final CameraMeshCache cache;
        private final Runnable ready;
        private CameraDewarpConfig pendingConfig;
        private int pendingWidth, pendingHeight, appliedWidth, appliedHeight;
        private CompletableFuture<CameraMeshCache.Prepared> pending;
        CameraDewarpRenderer.MappingRequest applied;
        FloatBuffer vertices;
        ShortBuffer indices;
        boolean rawFallback;
        long generationNs;

        MappingMesh(CameraMeshCache cache, Runnable ready) {
            this.cache = cache;
            this.ready = ready;
        }

        CameraDewarpRenderer.MappingRequest prepare(
                CameraDewarpRenderer.MappingRequest next, int width, int height) {
            if (next == applied && width == appliedWidth && height == appliedHeight) return applied;
            if (applied != null && applied.config.sameMapping(next.config)
                    && width == appliedWidth && height == appliedHeight) {
                generationNs = 0;
                applied = next;
                return applied;
            }
            if (pending == null || !pendingConfig.sameMapping(next.config)
                    || width != pendingWidth || height != pendingHeight) {
                pendingConfig = next.config;
                pendingWidth = width;
                pendingHeight = height;
                pending = cache.request(next.config, width, height);
                pending.whenComplete((value, error) -> ready.run());
            }
            if (!pending.isDone()) return null;
            CameraMeshCache.Prepared mesh = pending.join();
            vertices = mesh.vertices();
            indices = mesh.indices();
            rawFallback = mesh.rawFallback();
            generationNs = mesh.generationNs();
            appliedWidth = width;
            appliedHeight = height;
            applied = next;
            return applied;
        }

    }
}
