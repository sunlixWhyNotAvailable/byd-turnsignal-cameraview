package com.byd.extend;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRouting;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.LoudnessEnhancer;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import org.json.JSONObject;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.IntConsumer;

/** Blocking helper-owned PCM player. The caller serializes play requests on its worker. */
final class AvasAudioPlayer implements AutoCloseable {
    private final AvasNavStream nav;
    private static final int REQUESTED_ROUTE_FLAGS = 0x20000;
    private static final long EXTERIOR_NAV_PREP_MS = 300;
    private static final long NAV_STATE_SAMPLE_MS = 250;
    private final AudioManager manager;
    private final Context context;
    private final AvasShellSettings settings;
    private final AvasExteriorRoute route;
    private final AvasNavigationRoute navigationRoute;
    private final Consumer<JSONObject> log;
    private final AvasEngineCueGate cueGate;
    private final AtomicLong generation = new AtomicLong();
    private final Object trackLock = new Object();
    private final Object exteriorSessionLock = new Object();
    private AudioTrack activeTrack;
    private AudioTrack activeMicrophoneTrack;
    private String activeMicrophoneSession = "";
    private ExteriorGain activeMicrophoneGain;
    private AvasFocusMaintainer activeFocusMaintainer;
    private AudioFocusRequest exteriorSessionFocus;
    private volatile int exteriorSessionUsers;
    private boolean navigationPriority;
    private int exteriorPriorityUsers;
    private int exteriorSessionSavedVolume;
    private boolean navigationSessionActive;
    private final Set<ExteriorGain> exteriorOutputs = new HashSet<>();
    private final AvasNavigationMonitor navigationMonitor;
    private volatile boolean navigationBlocked;
    private volatile boolean exteriorSuspended;
    private boolean exteriorReleaseFailed;
    private volatile boolean closed;
    private volatile String navigationReason = "disabled";

    AvasAudioPlayer(Context context, Consumer<JSONObject> log, AvasEngineCueGate cueGate) throws Exception {
        this.context = context;
        this.log = log;
        this.cueGate = cueGate;
        manager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (manager == null) throw new IllegalStateException("AudioManager unavailable");
        nav = AvasNavStream.resolve(this::event);
        settings = new AvasShellSettings(context);
        route = new AvasExteriorRoute(context, log);
        navigationRoute = new AvasNavigationRoute(manager, log);
        try {
            restore(null);
        } catch (Exception failure) {
            try {
                settings.close();
            } catch (Exception cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
        navigationMonitor = new AvasNavigationMonitor(manager, nav, this::navigationChanged);
    }

    void setNavigationPriority(boolean enabled) {
        synchronized (exteriorSessionLock) {
            navigationPriority = enabled;
            navigationMonitor.configure(enabled && exteriorSessionUsers > 0);
        }
    }

    boolean hasExteriorSession() { return exteriorSessionUsers > 0; }

    void navigationVolumeChanged() {
        ExteriorGain[] outputs;
        synchronized (exteriorSessionLock) {
            if (exteriorOutputs.isEmpty()) return;
            outputs = exteriorOutputs.toArray(new ExteriorGain[0]);
        }
        // Do not hold the session lock while entering a gain's lock (close uses the reverse order).
        for (ExteriorGain output : outputs) output.refreshNavigationVolume();
    }

    private void navigationChanged(boolean blocked, String reason) {
        synchronized (navigationMonitor) {
            if (closed || navigationBlocked == blocked && navigationReason.equals(reason)) return;
            navigationBlocked = blocked;
            navigationReason = reason;
        }
        // Never run route/focus Binder calls on the playback callback stack.
        navigationMonitor.execute(this::reconcileNavigation);
    }

    private void reconcileNavigation() {
        long started = SystemClock.elapsedRealtime();
        synchronized (exteriorSessionLock) {
            event("avas_navigation_priority", "phase", "decision", "blocked", navigationBlocked,
                    "reason", navigationReason, "active_sources", exteriorSessionUsers);
            if (closed || exteriorSessionUsers == 0) return;
            try {
                if (navigationBlocked) {
                    if (exteriorSuspended && !exteriorReleaseFailed) return;
                    exteriorSuspended = true;
                    pauseExteriorOutputs();
                    stopFocusMaintainer(activeFocusMaintainer);
                    restore(exteriorSessionFocus, null);
                    exteriorReleaseFailed = false;
                    event("avas_navigation_priority", "phase", "released", "reason", navigationReason,
                            "active_sources", exteriorSessionUsers, "latency_ms",
                            SystemClock.elapsedRealtime() - started);
                } else if (exteriorSuspended) {
                    if (exteriorReleaseFailed) restore(exteriorSessionFocus, null);
                    prepareExteriorRoute(exteriorSessionFocus, null);
                    if (navigationBlocked) {
                        restore(exteriorSessionFocus, null);
                        return;
                    }
                    exteriorReleaseFailed = false;
                    exteriorSuspended = false;
                    for (ExteriorGain output : exteriorOutputs) output.resumeAfterNavigation();
                    if (exteriorPriorityUsers > 0) ensureFocusMaintainer(null).start();
                    event("avas_navigation_priority", "phase", "resumed", "reason", navigationReason,
                            "active_sources", exteriorSessionUsers, "latency_ms",
                            SystemClock.elapsedRealtime() - started);
                }
            } catch (Exception failure) {
                exteriorSuspended = true;
                exteriorReleaseFailed = true;
                pauseExteriorOutputs();
                stopFocusMaintainer(activeFocusMaintainer);
                try { restore(exteriorSessionFocus, null, failure instanceof AvasExteriorRoute.Rejected); }
                catch (Exception cleanup) { failure.addSuppressed(cleanup); }
                event("avas_navigation_priority", "phase", "route_error", "reason", navigationReason,
                        "released", false, "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(failure));
            } finally { exteriorSessionLock.notifyAll(); }
        }
    }

    private boolean exteriorPaused() { return navigationBlocked || exteriorSuspended; }

    private void pauseExteriorOutputs() {
        for (ExteriorGain output : exteriorOutputs) {
            try { output.pauseForNavigation(); }
            catch (RuntimeException failure) {
                // One failed/cancelled player must not prevent releasing the shared OEM route.
                event("avas_navigation_priority", "phase", "track_pause_error",
                        "source", output.source, "error", failure.toString());
            }
        }
    }

    private void awaitExterior(BooleanSupplier cancelled) throws InterruptedException {
        synchronized (exteriorSessionLock) {
            while (!closed && exteriorPaused() && !cancelled.getAsBoolean()) {
                exteriorSessionLock.wait(100);
            }
        }
    }

    private void playExterior(ExteriorGain output, BooleanSupplier cancelled) {
        synchronized (exteriorSessionLock) {
            output.cancelled = cancelled;
            output.started = true;
            if (!closed && !cancelled.getAsBoolean() && !exteriorPaused()) output.output.play();
            else output.navigationPaused = true;
        }
    }

    // Owned exclusively by the serial event worker. Each WAV still has its own track and gain.
    private AvasAudioDiagnostics.Context heldEvent;

    boolean holdingEventRoute(AvasAudioDiagnostics.Context owner) { return heldEvent == owner; }

    void finishEventRoute() throws Exception {
        AvasAudioDiagnostics.Context owner = heldEvent;
        if (owner == null) return;
        heldEvent = null;
        releaseExteriorSession(owner);
    }

    void play(File wav, int volume, BooleanSupplier cancelled,
            AvasAudioDiagnostics.Context diagnostics, AvasPlaybackQueue.Kind kind,
            AvasLockCycle.Reservation reservation, IntSupplier currentVolume,
            BooleanSupplier queued) throws Exception {
        int navStream = nav.require();
        long startedMs = SystemClock.elapsedRealtime();
        AvasWav.Header header = AvasWav.read(wav);
        int initialVolume = clamp(volume);
        long ticket = generation.incrementAndGet();
        AudioFocusRequest focus = null;
        AvasFocusMaintainer focusMaintainer = null;
        AudioTrack output = null;
        ExteriorGain exteriorGain = null;
        Exception playbackFailure = null;
        long framesWritten = 0;
        long silenceFrames = 0;
        long fileFrames = 0;
        long tailFrames = 0;
        SessionDiagnostics session = new SessionDiagnostics(diagnostics);
        NavStateMonitor navState = null;
        AvasNavSourceGate navGate = null;
        AvasNavSourcePlayback.Trace gateTrace = new AvasNavSourcePlayback.Trace();
        boolean exteriorLease = false;
        int savedVolume = 0;
        try {
            restoreUnownedExteriorSession(diagnostics);
            if (cancelled(ticket, cancelled)) return;
            navGate = newNavSourceGate();
            navGate.start();
            navState = new NavStateMonitor(diagnostics);
            navState.start();
            event(diagnostics, "avas_audio_preparation", "preparation_t_ms",
                    SystemClock.elapsedRealtime(), "silence_planned_frames", silenceFrames);
            AudioAttributes attributes = MusicPlaybackSource.attributes(
                    new AudioAttributes.Builder().setLegacyStreamType(navStream)
                            .setFlags(REQUESTED_ROUTE_FLAGS), MusicPlaybackSource.EVENT).build();
            IntConsumer focusCallback = AvasAudioDiagnostics.bind(diagnostics,
                    (captured, change) -> event(captured, "avas_focus_change", "value", change));
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .setLegacyStreamType(navStream).build())
                    .setOnAudioFocusChangeListener(focusCallback::accept,
                            new Handler(Looper.getMainLooper())).build();

            long routeStartMs = SystemClock.elapsedRealtime();
            boolean consecutive = heldEvent != null && navGate.refreshForHandoff();
            if (cancelled(ticket, cancelled)) return;
            if (consecutive) {
                event(diagnostics, "avas_route_shared", "reason", "consecutive_event");
                heldEvent = null;
            } else {
                if (heldEvent != null) {
                    event(diagnostics, "avas_route_reacquire", "reason", "nav_source_not_ready",
                            "evidence", navGate.evidence());
                    finishEventRoute();
                    if (cancelled(ticket, cancelled)) return;
                }
                acquireExteriorSession(focus, diagnostics);
            }
            exteriorLease = true;
            long routeMs = SystemClock.elapsedRealtime() - routeStartMs;
            savedVolume = exteriorSessionSavedVolume;
            awaitExterior(() -> cancelled(ticket, cancelled));
            if (cancelled(ticket, cancelled)) return;
            navState.phase("track_prepare");
            if (cancelled(ticket, cancelled)) return;

            int channelMask = header.channels == 1
                    ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
            int minimum = AudioTrack.getMinBufferSize(
                    header.sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT);
            if (minimum <= 0) throw new IllegalStateException("Invalid AudioTrack buffer " + minimum);
            int bufferBytes = align(Math.max(minimum, header.frameSize * 256), header.frameSize);
            output = new AudioTrack.Builder().setAudioAttributes(attributes)
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(header.sampleRate)
                            .setChannelMask(channelMask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(bufferBytes).build();
            if (output.getState() != AudioTrack.STATE_INITIALIZED) {
                throw new IllegalStateException("AudioTrack not initialized");
            }
            registerPlaybackSource(output, MusicPlaybackSource.EVENT);
            event(diagnostics, "avas_track_state", "phase", "created", "state",
                    safeTrackState(output), "play_state", safePlayState(output),
                    "buffer_bytes", bufferBytes, "transfer_mode", "stream",
                    "session_id", output.getAudioSessionId());
            synchronized (trackLock) {
                if (ticket != generation.get()) return;
                activeTrack = output;
            }
            focusMaintainer = ensureFocusMaintainer(diagnostics);
            session.bind(output);
            exteriorGain = new ExteriorGain(output, currentVolume, initialVolume, diagnostics,
                    MusicPlaybackSource.EVENT);
            exteriorGain.prepare();
            byte[] zeroPcm = AvasPlaybackPlan.zeroPcm(bufferBytes);
            byte[] scaled = new byte[bufferBytes];
            long[] timing = new long[4];
            ExteriorGain playbackGain = exteriorGain;
            AvasFocusMaintainer maintainedFocus = focusMaintainer;
            AudioTrack playbackOutput = output;
            AvasNavSourcePlayback.Result gateResult = AvasNavSourcePlayback.await(navGate,
                    bufferBytes / header.frameSize,
                    Math.max(1, Math.min(bufferBytes / header.frameSize, header.sampleRate / 50)),
                    () -> cancelled(ticket, cancelled), new AvasNavSourcePlayback.ZeroWriter() {
                        @Override public long prefill(long frames) throws Exception {
                            return AvasAudioPlayer.this.prefill(playbackOutput, zeroPcm,
                                    header.frameSize, ticket, cancelled, playbackGain, session)
                                    / header.frameSize;
                        }

                        @Override public long write(long frames) throws Exception {
                            return writeZeros(playbackOutput, zeroPcm,
                                    Math.toIntExact(frames * header.frameSize), header.frameSize,
                                    ticket, cancelled, playbackGain, session) / header.frameSize;
                        }
                    }, () -> {
                    awaitExterior(() -> cancelled(ticket, cancelled));
                    if (cancelled(ticket, cancelled)) return -1;
                    timing[1] = SystemClock.elapsedRealtime();
                    playExterior(playbackGain, () -> cancelled(ticket, cancelled));
                    timing[2] = SystemClock.elapsedRealtime();
                    maintainedFocus.start();
                    return timing[1];
            }, SystemClock::elapsedRealtime, gateTrace,
                    () -> awaitExterior(() -> cancelled(ticket, cancelled)));
            silenceFrames = gateResult.silenceFrames;
            framesWritten = silenceFrames;
            if (gateResult.cancelled) return;
            // Emit after playback; diagnostic I/O must not delay these critical calls.
            event(diagnostics, "avas_play_call_timing", "play_called_ms", timing[1],
                    "play_returned_ms", timing[2], "consecutive_event", consecutive,
                    "route_acquire_ms", routeMs, "prepare_to_play_ms", timing[1] - startedMs);
            navState.phase("playback");
            event(diagnostics, "avas_track_state", "phase", "played", "state",
                    safeTrackState(output), "play_state", safePlayState(output));
            event(diagnostics, "avas_mute_volume", "phase", "exterior_playback",
                    "saved_volume", savedVolume, "shared_volume_changed", false,
                    "actual_volume", safeStreamVolume(), "muted", safeStreamMute());
            event(diagnostics, "avas_play_begin", "file", wav.getName(), "volume", initialVolume,
                    "sampleRate", header.sampleRate, "channels", header.channels,
                    "requestedFlags", "0x20000", "javaFlags", attributes.getFlags(),
                    "attributes", attributes.toString());
            event(diagnostics, "avas_nav_source_gate", "phase", "initial", "status",
                    gateResult.initial.status, "value", gateResult.initial.value,
                    "ready", gateResult.initial.valid() && gateResult.initial.value == 0,
                    "fallback_polling", navGate.fallbackPolling());
            event(diagnostics, "avas_nav_source_gate", "phase", "final", "status",
                    gateResult.finalSnapshot.status, "value", gateResult.finalSnapshot.value,
                    "ready", true, "zero_output_started_ms", gateResult.zeroStartedMs,
                    "gate_opened_ms", gateResult.gateOpenedMs);
            logNavSourceDiagnostics(diagnostics, navGate, gateTrace);
            byte[] pcm = new byte[align(Math.max(bufferBytes, 4096), header.frameSize)];
            if (scaled.length < pcm.length) scaled = new byte[pcm.length];
            try (FileInputStream input = new FileInputStream(wav)) {
                skipFully(input, header.dataOffset);
                if (!cueGate.awaitEventStart(() -> cancelled(ticket, cancelled))) return;
                long remaining = header.dataBytes;
                while (remaining > 0 && !cancelled(ticket, cancelled)) {
                    int wanted = (int) Math.min(pcm.length, remaining);
                    readFully(input, pcm, wanted);
                    int written = write(output, pcm, scaled, wanted, header.frameSize, ticket,
                            cancelled, currentVolume, initialVolume, exteriorGain, "wav", session, reservation);
                    fileFrames += written / header.frameSize;
                    framesWritten += written / header.frameSize;
                    remaining -= written;
                    if (written < wanted) break;
                }
            }
            long requiredTail = AvasPlaybackPlan.tailPaddingFrames(framesWritten,
                    bufferBytes / header.frameSize);
            if (requiredTail > 0 && !cancelled(ticket, cancelled)) {
                int bytes = Math.toIntExact(requiredTail * header.frameSize);
                byte[] tail = AvasPlaybackPlan.zeroPcm(bytes);
                int written = write(output, tail, scaled, bytes, header.frameSize, ticket,
                        cancelled, currentVolume, initialVolume, exteriorGain, "tail", session);
                tailFrames = written / header.frameSize;
                framesWritten += tailFrames;
            }
            drain(output, framesWritten, ticket, cancelled, session, exteriorGain, 3000);
            event(diagnostics, "avas_play_end", "interrupted", cancelled(ticket, cancelled),
                    "framesWritten", framesWritten, "silenceFrames", silenceFrames,
                    "fileFrames", fileFrames, "tailFrames", tailFrames,
                    "nav_source_observed", navGate.value(),
                    "playbackHead", safePlaybackHead(output));
            if (kind == AvasPlaybackQueue.Kind.AUTOMATIC_EXTERIOR && !cancelled(ticket, cancelled)
                    && !exteriorPaused() && queued.getAsBoolean()) {
                heldEvent = diagnostics;
                exteriorLease = false;
            }
        } catch (Exception failure) {
            if (navGate != null) logNavSourceDiagnostics(diagnostics, navGate, gateTrace);
            playbackFailure = failure;
            throw failure;
        } finally {
            if (navState != null) navState.phase("cleanup");
            if (navGate != null) {
                try { navGate.close(); }
                catch (Exception cleanupFailure) {
                    if (playbackFailure != null) playbackFailure.addSuppressed(cleanupFailure);
                    event(diagnostics, "avas_nav_source_gate", "phase", "unregister_error",
                            "error", cleanupFailure.toString());
                }
            }
            synchronized (trackLock) {
                if (activeTrack == output) activeTrack = null;
            }
            session.finalSample(output);
            session.unbind(output);
            release(output);
            if (exteriorGain != null) exteriorGain.close();
            try {
                if (exteriorLease) releaseExteriorSession(diagnostics);
            } catch (Exception cleanupFailure) {
                if (playbackFailure != null) playbackFailure.addSuppressed(cleanupFailure);
                else throw cleanupFailure;
            } finally {
                if (navState != null) navState.finish();
            }
        }
    }

    void playMicrophone(String sessionId, ParcelFileDescriptor pcmReadFd, int format,
            BooleanSupplier stopped, IntSupplier currentVolume, Runnable onActive)
            throws Exception {
        if (!TurnSignalShellProtocol.isAvasSessionAllowed(sessionId)
                || !TurnSignalShellProtocol.isAvasMicrophoneFormatAllowed(format)
                || pcmReadFd == null || stopped == null || currentVolume == null) {
            throw new IllegalArgumentException("invalid AVAS microphone stream");
        }
        int sampleRate = 16_000;
        int frameSize = 2;
        int minimum = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) throw new IllegalStateException("Invalid microphone AudioTrack buffer " + minimum);
        int bufferBytes = align(Math.max(minimum, frameSize * 256), frameSize);
        AudioAttributes attributes = MusicPlaybackSource.attributes(
                new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .setLegacyStreamType(nav.require()).setFlags(REQUESTED_ROUTE_FLAGS),
                MusicPlaybackSource.MICROPHONE).build();
        IntConsumer focusCallback = AvasAudioDiagnostics.bind(null,
                (captured, change) -> event(captured, "avas_focus_change", "value", change));
        AudioFocusRequest focus = new AudioFocusRequest.Builder(
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener(focusCallback::accept,
                        new Handler(Looper.getMainLooper())).build();
        AudioTrack output = null;
        ExteriorGain gain = null;
        boolean exteriorLease = false;
        SessionDiagnostics session = new SessionDiagnostics(null);
        Exception playbackFailure = null;
        try {
            if (stopped.getAsBoolean()) return;
            restoreUnownedExteriorSession(null);
            acquireExteriorSession(focus, null);
            exteriorLease = true;
            output = new AudioTrack.Builder().setAudioAttributes(attributes)
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(bufferBytes).build();
            if (output.getState() != AudioTrack.STATE_INITIALIZED) {
                throw new IllegalStateException("Microphone AudioTrack not initialized");
            }
            registerPlaybackSource(output, MusicPlaybackSource.MICROPHONE);
            synchronized (trackLock) {
                if (stopped.getAsBoolean()) return;
                activeMicrophoneTrack = output;
                activeMicrophoneSession = sessionId;
            }
            gain = new ExteriorGain(output, currentVolume, currentVolume.getAsInt(), null,
                    MusicPlaybackSource.MICROPHONE);
            synchronized (trackLock) {
                activeMicrophoneGain = gain;
            }
            gain.prepare();
            session.bind(output);
            AvasFocusMaintainer maintainedFocus = ensureFocusMaintainer(null);
            if (stopped.getAsBoolean()) return;
            playExterior(gain, stopped);
            maintainedFocus.start();
            if (onActive != null) onActive.run();
            byte[] pcm = new byte[4096 + frameSize];
            int carry = 0;
            while (!stopped.getAsBoolean()) {
                int count = readMicrophoneChunk(pcmReadFd, pcm, carry,
                        pcm.length - carry, stopped);
                if (count == -1) break;
                if (count == -2) break;
                if (count == 0) continue;
                int available = carry + count;
                int aligned = available - (available % frameSize);
                int offset = 0;
                while (offset < aligned && !stopped.getAsBoolean()) {
                    gain.update();
                    if (exteriorPaused()) { offset = aligned; break; }
                    int written;
                    synchronized (exteriorSessionLock) {
                        // Consume the live pipe during NAV; never replay buffered speech afterward.
                        if (exteriorPaused()) { offset = aligned; break; }
                        written = output.write(pcm, offset, aligned - offset, AudioTrack.WRITE_NON_BLOCKING);
                    }
                    if (written < 0) {
                        if (stopped.getAsBoolean()) break;
                        throw new IllegalStateException("Microphone AudioTrack write=" + written);
                    }
                    if (written == 0) {
                        Thread.sleep(1);
                        continue;
                    }
                    if (written % frameSize != 0) {
                        throw new IllegalStateException("Microphone AudioTrack split a PCM frame");
                    }
                    offset += written;
                }
                carry = available - aligned;
                if (carry != 0) pcm[0] = pcm[aligned];
            }
            if (!stopped.getAsBoolean() && carry != 0) {
                throw new IOException("Microphone PCM ended on a partial frame");
            }
        } catch (Exception failure) {
            playbackFailure = failure;
            throw failure;
        } finally {
            synchronized (trackLock) {
                if (activeMicrophoneTrack == output) activeMicrophoneTrack = null;
                if (sessionId.equals(activeMicrophoneSession)) {
                    activeMicrophoneSession = "";
                    activeMicrophoneGain = null;
                }
            }
            session.finalSample(output);
            session.unbind(output);
            release(output);
            if (gain != null) gain.close();
            if (exteriorLease) {
                try {
                    releaseExteriorSession(null);
                } catch (Exception cleanupFailure) {
                    if (playbackFailure != null) playbackFailure.addSuppressed(cleanupFailure);
                    else throw cleanupFailure;
                }
            }
        }
    }

    void setMicrophoneVolume(String sessionId, int volume) throws Exception {
        if (!TurnSignalShellProtocol.isAvasMicrophoneVolumeAllowed(volume)) {
            throw new IllegalArgumentException("invalid AVAS microphone volume");
        }
        ExteriorGain gain;
        synchronized (trackLock) {
            if (!sessionId.equals(activeMicrophoneSession)) return;
            gain = activeMicrophoneGain;
        }
        if (gain != null) gain.update();
    }

    void stopMicrophone(String sessionId) {
        synchronized (exteriorSessionLock) {
            synchronized (trackLock) {
                if (!sessionId.equals(activeMicrophoneSession) || activeMicrophoneTrack == null) return;
                if (activeMicrophoneGain != null) activeMicrophoneGain.started = false;
                try {
                    activeMicrophoneTrack.pause();
                    activeMicrophoneTrack.flush();
                } catch (Exception ignored) {
                }
                MusicPlaybackSource.released(activeMicrophoneTrack);
                try { activeMicrophoneTrack.release(); } catch (Exception ignored) {}
            }
        }
    }

    private void acquireExteriorSession(AudioFocusRequest focus,
            AvasAudioDiagnostics.Context diagnostics) throws Exception {
        synchronized (exteriorSessionLock) {
            if (navigationSessionActive) {
                throw new IllegalStateException("Navigation audio session is active");
            }
            if (exteriorSessionUsers > 0) {
                if (focus != null) {
                    if (exteriorPriorityUsers == 0) {
                        int granted = exteriorPaused() ? AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                                : manager.requestAudioFocus(focus);
                        event(diagnostics, "avas_focus_request", "result", granted,
                                "phase", "shared_priority_acquired");
                        exteriorSessionFocus = focus;
                    }
                    exteriorPriorityUsers++;
                }
                int users = ++exteriorSessionUsers;
                event(diagnostics, "avas_route_shared", "active_sources", users);
                return;
            }
            try {
                navigationMonitor.configure(navigationPriority);
                exteriorSuspended = navigationBlocked;
                if (!exteriorSuspended) prepareExteriorRoute(focus, diagnostics);
                exteriorSessionFocus = focus;
                exteriorSessionUsers = 1;
                exteriorPriorityUsers = focus == null ? 0 : 1;
            } catch (Exception failure) {
                navigationMonitor.configure(false);
                try {
                    boolean rejected = failure instanceof AvasExteriorRoute.Rejected;
                    restore(focus, diagnostics, rejected);
                    if (rejected) ((AvasExteriorRoute.Rejected) failure).restored = true;
                }
                catch (Exception cleanupFailure) { failure.addSuppressed(cleanupFailure); }
                throw failure;
            }
        }
    }

    private int captureNavVolume() throws Exception {
        int navStream = nav.require();
        return AvasNavVolumePolicy.capture(
                () -> manager.isStreamMute(navStream),
                () -> ((Number) AudioManager.class.getMethod("getLastAudibleStreamVolume", int.class)
                        .invoke(manager, navStream)).intValue(),
                () -> manager.getStreamVolume(navStream),
                value -> settings.putInt(nav.savedKey(AvasShellSettings.SAVED_MUTE), value),
                value -> settings.putInt(nav.savedKey(AvasShellSettings.SAVED_NAV), value));
    }

    private void capNavVolume() throws Exception {
        int navStream = nav.require();
        AvasNavVolumePolicy.cap(value -> manager.setStreamVolume(navStream, value, 0),
                () -> manager.getStreamVolume(navStream));
    }

    private void prepareExteriorRoute(AudioFocusRequest focus,
            AvasAudioDiagnostics.Context diagnostics) throws Exception {
        settings.putInt(AvasShellSettings.DIRTY, AvasShellSettings.EXTERIOR_UNACQUIRED);
        exteriorSessionSavedVolume = captureNavVolume();
        capNavVolume();
        route.naviFocus(true, diagnostics);
        int granted = focus == null ? AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                : manager.requestAudioFocus(focus);
        event(diagnostics, "avas_focus_request", "result", granted, "requested", focus != null);
        Thread.sleep(EXTERIOR_NAV_PREP_MS);
        route.prepare(focus, diagnostics, dirty -> settings.putInt(AvasShellSettings.DIRTY, dirty));
        capNavVolume();
        event(diagnostics, "avas_mute_volume", "phase", "exterior_capped",
                "saved_volume", exteriorSessionSavedVolume, "actual_volume", safeStreamVolume());
    }

    /** Keep event-only recovery at its original position, before NAV gating starts. */
    private void restoreUnownedExteriorSession(AvasAudioDiagnostics.Context diagnostics)
            throws Exception {
        synchronized (exteriorSessionLock) {
            if (exteriorSessionUsers == 0 && !navigationSessionActive) {
                restore(null, diagnostics);
            }
        }
    }

    private void releaseExteriorSession(AvasAudioDiagnostics.Context diagnostics) throws Exception {
        releaseExteriorSession(diagnostics, true);
    }

    private void releaseExteriorSession(AvasAudioDiagnostics.Context diagnostics, boolean priority)
            throws Exception {
        synchronized (exteriorSessionLock) {
            if (exteriorSessionUsers <= 0) return;
            int users = --exteriorSessionUsers;
            if (users == 0) navigationMonitor.configure(false);
            if (priority && exteriorPriorityUsers > 0) exteriorPriorityUsers--;
            if (users > 0 && exteriorPriorityUsers == 0 && exteriorSessionFocus != null) {
                stopFocusMaintainer(activeFocusMaintainer);
                manager.abandonAudioFocusRequest(exteriorSessionFocus);
                exteriorSessionFocus = null;
            }
            AudioFocusRequest focus = exteriorSessionFocus;
            if (!releaseExteriorSessionIfLast(users, () -> {
                exteriorSessionFocus = null;
                stopFocusMaintainer(activeFocusMaintainer);
                restore(focus, diagnostics);
                exteriorSuspended = false;
                exteriorReleaseFailed = false;
            })) {
                event(diagnostics, "avas_route_shared", "active_sources", users);
                return;
            }
        }
    }

    /** One continuous engine sink. Interior deliberately does not acquire the OEM NAV route. */
    EngineOutput openEngineOutput(boolean exterior, BooleanSupplier cancelled) throws Exception {
        return new EngineOutput(exterior, cancelled, null, 100);
    }

    EngineOutput openEngineOutput(boolean exterior, BooleanSupplier cancelled,
            IntSupplier currentVolume, int initialVolume) throws Exception {
        return new EngineOutput(exterior, cancelled, currentVolume, initialVolume);
    }

    final class EngineOutput implements AutoCloseable {
        private final boolean exterior;
        private final BooleanSupplier cancelled;
        private AudioTrack track;
        private ExteriorGain gain;
        private boolean leased;
        private final AvasPcmTransfer.PlaybackHead playback = new AvasPcmTransfer.PlaybackHead();

        private EngineOutput(boolean exterior, BooleanSupplier cancelled,
                IntSupplier currentVolume, int initialVolume) throws Exception {
            this.exterior = exterior;
            this.cancelled = cancelled;
            try {
                if (exterior) {
                    nav.require();
                    // An audition cancelled by engine startup still owns NAV until its cleanup.
                    long deadline = SystemClock.elapsedRealtime() + 3000;
                    while (!cancelled.getAsBoolean()) {
                        boolean busy;
                        synchronized (exteriorSessionLock) { busy = navigationSessionActive; }
                        if (!busy) break;
                        if (SystemClock.elapsedRealtime() >= deadline) {
                            throw new IOException("Navigation audition did not release its route");
                        }
                        Thread.sleep(10);
                    }
                    if (cancelled.getAsBoolean()) throw new IOException("Engine startup cancelled");
                    restoreUnownedExteriorSession(null);
                    acquireExteriorSession(null, null);
                    leased = true;
                }
                AudioAttributes.Builder attributesBuilder = new AudioAttributes.Builder();
                if (exterior) {
                    attributesBuilder.setLegacyStreamType(nav.require()).setFlags(REQUESTED_ROUTE_FLAGS);
                } else {
                    attributesBuilder.setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC);
                }
                AudioAttributes attributes = MusicPlaybackSource.attributes(
                        attributesBuilder, MusicPlaybackSource.ENGINE).build();
                int minimum = AudioTrack.getMinBufferSize(48_000, AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT);
                if (minimum <= 0) throw new IOException("Engine AudioTrack buffer unavailable");
                int bufferBytes = align(Math.max(minimum, 1920), 2);
                track = new AudioTrack.Builder().setAudioAttributes(attributes)
                        .setAudioFormat(new AudioFormat.Builder().setSampleRate(48_000)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                        .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(bufferBytes).build();
                if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                    throw new IOException("Engine AudioTrack not initialized");
                }
                registerPlaybackSource(track, MusicPlaybackSource.ENGINE);
                if (exterior) {
                    gain = new ExteriorGain(track, currentVolume, clamp(initialVolume), null,
                            MusicPlaybackSource.ENGINE);
                    gain.flushed = playback::flushed;
                    gain.prepare();
                    if (!exteriorPaused()) prepareExterior(bufferBytes);
                    else playExterior(gain, cancelled);
                } else track.play();
                event("avas_engine_output", "phase", "opened", "exterior", exterior,
                        "session", track.getAudioSessionId(), "buffer_bytes", bufferBytes,
                        "track_volume", trackVolumePercent(),
                        "pcm_multiplier", exterior ? 1 : JSONObject.NULL,
                        "pcm_volume_source", exterior ? "neutral" : "runtime",
                        "loudness_enabled", loudnessEnabled(),
                        "loudness_gain_mb", loudnessGainMb());
            } catch (Exception error) {
                try { close(); } catch (Exception cleanup) { error.addSuppressed(cleanup); }
                throw error;
            }
        }

        private void prepareExterior(int bufferBytes) throws Exception {
            AvasNavSourceGate gate = newNavSourceGate();
            try {
                gate.start();
                short[] silence = new short[bufferBytes / 2];
                AvasNavSourcePlayback.await(gate, silence.length, Math.min(960, silence.length),
                        cancelled, new AvasNavSourcePlayback.ZeroWriter() {
                            @Override public long prefill(long frames) {
                                int count = track.write(silence, 0, (int) frames,
                                        AudioTrack.WRITE_NON_BLOCKING);
                                if (count < 0) throw new IllegalStateException("Engine prefill=" + count);
                                synchronized (exteriorSessionLock) { playback.submitted += count; }
                                return count;
                            }
                            @Override public long write(long frames) throws Exception {
                                return EngineOutput.this.write(silence, (int) frames);
                            }
                        }, () -> {
                            if (cancelled.getAsBoolean()) return -1;
                            playExterior(gain, cancelled);
                            return SystemClock.elapsedRealtime();
                        }, SystemClock::elapsedRealtime, new AvasNavSourcePlayback.Trace(),
                        () -> awaitExterior(cancelled));
            } finally { gate.close(); }
        }

        int write(short[] pcm, int frames) throws Exception {
            if (gain != null) gain.update();
            int offset = 0;
            long deadline = SystemClock.elapsedRealtime() + 2000;
            while (offset < frames && !cancelled.getAsBoolean()) {
                if (exterior && exteriorPaused()) return offset;
                int count;
                if (exterior) {
                    synchronized (exteriorSessionLock) {
                        if (exteriorPaused()) return offset;
                        count = track.write(pcm, offset, frames - offset, AudioTrack.WRITE_NON_BLOCKING);
                        if (count > 0) playback.submitted += count;
                    }
                } else {
                    count = track.write(pcm, offset, frames - offset, AudioTrack.WRITE_NON_BLOCKING);
                    if (count > 0) playback.submitted += count;
                }
                if (count < 0) throw new IOException("Engine PCM write=" + count);
                if (count > 0) {
                    offset += count;
                    observePlaybackHead();
                    deadline = SystemClock.elapsedRealtime() + 2000;
                } else {
                    if (SystemClock.elapsedRealtime() >= deadline) throw new IOException("Engine PCM stalled");
                    Thread.sleep(1);
                }
            }
            return offset;
        }

        void drain() throws Exception {
            if (track == null) return;
            long deadline = SystemClock.elapsedRealtime() + 2000;
            while (!cancelled.getAsBoolean()) {
                observePlaybackHead();
                if (playback.completed(playback.submitted)) break;
                if (exterior && exteriorPaused()) {
                    deadline = SystemClock.elapsedRealtime() + 2000;
                    Thread.sleep(10);
                    continue;
                }
                if (SystemClock.elapsedRealtime() >= deadline) throw new IOException("Engine drain stalled");
                Thread.sleep(2);
            }
            if (exterior && !cancelled.getAsBoolean()) {
                awaitPresentation(track, Integer.toUnsignedLong(track.getPlaybackHeadPosition()),
                        cancelled, null);
            }
        }

        long submittedFrames() { return playback.submitted; }

        boolean playedThrough(long frame) {
            observePlaybackHead();
            return playback.completed(frame);
        }

        boolean suspended() { return exterior && exteriorPaused(); }
        long discardedFrames() { observePlaybackHead(); return playback.discarded; }

        private void observePlaybackHead() {
            if (track == null) return;
            if (!exterior) {
                playback.observe(track.getPlaybackHeadPosition());
                return;
            }
            if (exteriorPaused()) return;
            synchronized (exteriorSessionLock) {
                playback.observe(track.getPlaybackHeadPosition());
            }
        }

        int trackVolumePercent() {
            return gain == null ? (exterior ? -1 : 100) : gain.appliedVolume();
        }

        boolean loudnessEnabled() {
            return gain != null && gain.loudnessEnabled();
        }

        int loudnessGainMb() {
            return gain == null ? 0 : gain.targetGainMb();
        }

        @Override public void close() throws Exception {
            AudioTrack current = track;
            observePlaybackHead();
            track = null;
            ExteriorGain currentGain = gain;
            gain = null;
            if (current != null) {
                try {
                    event("avas_engine_output", "phase", "closed", "exterior", exterior,
                            "frames", playback.submitted, "submitted_frames", playback.submitted,
                            "drained_frames", playback.drained,
                            "discarded_frames", playback.discarded,
                            "underruns", current.getUnderrunCount());
                } catch (RuntimeException ignored) {
                } finally { release(current); }
            }
            if (currentGain != null) currentGain.close();
            if (leased) {
                leased = false;
                releaseExteriorSession(null, false);
            }
        }
    }

    interface ExteriorSessionCleanup { void release() throws Exception; }

    static boolean releaseExteriorSessionIfLast(int remainingUsers,
            ExteriorSessionCleanup cleanup) throws Exception {
        if (remainingUsers > 0) return false;
        cleanup.release();
        return true;
    }

    private AvasFocusMaintainer ensureFocusMaintainer(AvasAudioDiagnostics.Context diagnostics) {
        synchronized (exteriorSessionLock) {
            if (exteriorSessionUsers <= 0 || exteriorSessionFocus == null) {
                throw new IllegalStateException("Exterior audio route is not active");
            }
            synchronized (trackLock) {
                if (activeFocusMaintainer == null) {
                    AudioFocusRequest focus = exteriorSessionFocus;
                    activeFocusMaintainer = new AvasFocusMaintainer(
                            () -> exteriorPaused() ? AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                                    : manager.requestAudioFocus(focus),
                            AudioManager.AUDIOFOCUS_REQUEST_GRANTED,
                            report -> focusReport(diagnostics, report));
                }
                return activeFocusMaintainer;
            }
        }
    }

    /** Poll at a short fixed interval so stop/helper shutdown never waits on a silent pipe. */
    private static int readMicrophoneChunk(ParcelFileDescriptor descriptor, byte[] target,
            int offset, int length, BooleanSupplier stopped) throws IOException {
        FileDescriptor fd = descriptor.getFileDescriptor();
        try {
            int flags = pipeFlags(fd, OsConstants.F_GETFL, 0);
            if ((flags & OsConstants.O_NONBLOCK) == 0) {
                pipeFlags(fd, OsConstants.F_SETFL, flags | OsConstants.O_NONBLOCK);
            }
        } catch (ErrnoException failure) {
            throw new IOException("Could not make AVAS PCM pipe nonblocking", failure);
        }
        StructPollfd poll = new StructPollfd();
        poll.fd = fd;
        poll.events = (short) (OsConstants.POLLIN | OsConstants.POLLERR | OsConstants.POLLHUP);
        StructPollfd[] fds = { poll };
        while (!stopped.getAsBoolean()) {
            try {
                if (Os.poll(fds, 100) == 0) continue;
                int count = Os.read(fd, target, offset, length);
                return count == 0 ? -1 : count;
            } catch (ErrnoException failure) {
                if (failure.errno == OsConstants.EAGAIN) continue;
                throw new IOException("Could not read AVAS PCM pipe", failure);
            }
        }
        return -2;
    }

    private static volatile java.lang.reflect.Method legacyPipeFlags;

    private static int pipeFlags(FileDescriptor fd, int operation, int flags) throws IOException, ErrnoException {
        if (android.os.Build.VERSION.SDK_INT >= 30) return Os.fcntlInt(fd, operation, flags);
        try {
            java.lang.reflect.Method method = legacyPipeFlags;
            if (method == null) legacyPipeFlags = method = Os.class.getMethod(
                    "fcntlInt", FileDescriptor.class, int.class, int.class);
            return (Integer) MotionMediaProvider.invoke(method, null, fd, operation, flags);
        } catch (ErrnoException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IOException("Legacy AVAS pipe flags failed", failure);
        }
    }

    /** Standard cabin media output: no OEM route writes or changes to shared stream volume. */
    void playInterior(File wav, int volume, BooleanSupplier cancelled,
            AvasAudioDiagnostics.Context diagnostics, AvasLockCycle.Reservation reservation,
            IntSupplier currentVolume) throws Exception {
        AvasWav.Header header = AvasWav.read(wav);
        int initialVolume = clamp(volume);
        long ticket = generation.incrementAndGet();
        AudioTrack output = null;
        AudioFocusRequest focus = null;
        Exception playbackFailure = null;
        SessionDiagnostics session = new SessionDiagnostics(diagnostics);
        long framesWritten = 0;
        try {
            if (cancelled(ticket, cancelled)) return;
            AudioAttributes attributes = MusicPlaybackSource.attributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC),
                    MusicPlaybackSource.EVENT).build();
            IntConsumer focusCallback = AvasAudioDiagnostics.bind(diagnostics,
                    (captured, change) -> event(captured, "avas_focus_change", "value", change));
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attributes)
                    .setOnAudioFocusChangeListener(focusCallback::accept,
                            new Handler(Looper.getMainLooper())).build();
            int granted = manager.requestAudioFocus(focus);
            event(diagnostics, "avas_focus_request", "result", granted, "route", "interior_media");
            if (granted != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                throw new IllegalStateException("Cabin media audio focus denied");
            }
            int channelMask = header.channels == 1
                    ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
            int minimum = AudioTrack.getMinBufferSize(
                    header.sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT);
            if (minimum <= 0) throw new IllegalStateException("Invalid AudioTrack buffer " + minimum);
            int bufferBytes = align(Math.max(minimum, header.frameSize * 256), header.frameSize);
            output = new AudioTrack.Builder().setAudioAttributes(attributes)
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(header.sampleRate)
                            .setChannelMask(channelMask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(bufferBytes).build();
            if (output.getState() != AudioTrack.STATE_INITIALIZED) {
                throw new IllegalStateException("AudioTrack not initialized");
            }
            registerPlaybackSource(output, MusicPlaybackSource.EVENT);
            synchronized (trackLock) {
                if (cancelled(ticket, cancelled)) return;
                activeTrack = output;
            }
            session.bind(output);
            output.setVolume(1f);
            output.play();
            event(diagnostics, "avas_play_begin", "file", wav.getName(), "volume", initialVolume,
                    "route", "interior_media", "sampleRate", header.sampleRate,
                    "channels", header.channels, "buffer_bytes", bufferBytes);
            byte[] pcm = new byte[align(Math.max(bufferBytes, 4096), header.frameSize)];
            byte[] scaled = new byte[pcm.length];
            try (FileInputStream input = new FileInputStream(wav)) {
                skipFully(input, header.dataOffset);
                long remaining = header.dataBytes;
                while (remaining > 0 && !cancelled(ticket, cancelled)) {
                    int wanted = (int) Math.min(pcm.length, remaining);
                    readFully(input, pcm, wanted);
                    int written = write(output, pcm, scaled, wanted, header.frameSize, ticket,
                            cancelled, currentVolume, initialVolume, null, "wav", session, reservation);
                    framesWritten += written / header.frameSize;
                    remaining -= written;
                    if (written < wanted) break;
                }
            }
            long fileFrames = framesWritten;
            long tailFrames = AvasPlaybackPlan.tailPaddingFrames(framesWritten,
                    bufferBytes / header.frameSize);
            if (tailFrames > 0 && !cancelled(ticket, cancelled)) {
                byte[] tail = AvasPlaybackPlan.zeroPcm(Math.toIntExact(tailFrames * header.frameSize));
                framesWritten += write(output, tail, scaled, tail.length, header.frameSize, ticket,
                        cancelled, currentVolume, initialVolume, null, "tail", session) / header.frameSize;
            }
            drain(output, framesWritten, ticket, cancelled, session);
            if (!cancelled(ticket, cancelled)) {
                awaitPresentation(output, framesWritten, () -> cancelled(ticket, cancelled), diagnostics);
            }
            event(diagnostics, "avas_play_end", "route", "interior_media",
                    "interrupted", cancelled(ticket, cancelled), "fileFrames", fileFrames,
                    "framesWritten", framesWritten,
                    "playbackHead", safePlaybackHead(output));
        } catch (Exception failure) {
            playbackFailure = failure;
            throw failure;
        } finally {
            synchronized (trackLock) {
                if (activeTrack == output) activeTrack = null;
            }
            session.finalSample(output);
            session.unbind(output);
            release(output);
            try {
                // Exterior engine/microphone sessions may still own the separate OEM route.
                if (focus != null) manager.abandonAudioFocusRequest(focus);
            } catch (Exception cleanupFailure) {
                if (playbackFailure != null) playbackFailure.addSuppressed(cleanupFailure);
                else throw cleanupFailure;
            }
        }
    }

    /** Plays one file through the proven OEM in-cabin NAV route. */
    void playNavigation(File wav, int volume, BooleanSupplier cancelled,
            AvasAudioDiagnostics.Context diagnostics,
            IntSupplier currentVolume) throws Exception {
        int navStream = nav.require();
        AvasWav.Header header = AvasWav.read(wav);
        int initialVolume = clamp(volume);
        long ticket = generation.incrementAndGet();
        AudioFocusRequest focus = null;
        AudioTrack output = null;
        Exception playbackFailure = null;
        long framesWritten = 0;
        long silenceFrames = 0;
        long fileFrames = 0;
        long tailFrames = 0;
        SessionDiagnostics session = new SessionDiagnostics(diagnostics);
        AvasNavSourceGate navGate = null;
        AvasNavSourcePlayback.Trace gateTrace = new AvasNavSourcePlayback.Trace();
        synchronized (exteriorSessionLock) {
            if (exteriorSessionUsers > 0 || navigationSessionActive) {
                throw new IllegalStateException("Exterior microphone audio is active");
            }
            navigationSessionActive = true;
        }
        try {
            restore(null);
            if (cancelled(ticket, cancelled)) return;
            navGate = newNavSourceGate();
            navGate.start();
            event(diagnostics, "avas_audio_preparation", "preparation_t_ms",
                    SystemClock.elapsedRealtime(), "route", "navigation",
                    "silence_planned_frames", 0);
            AudioAttributes attributes = MusicPlaybackSource.attributes(new AudioAttributes.Builder()
                    .setLegacyStreamType(navStream).setFlags(REQUESTED_ROUTE_FLAGS),
                    MusicPlaybackSource.EVENT).build();
            IntConsumer focusCallback = AvasAudioDiagnostics.bind(diagnostics,
                    (captured, change) -> event(captured, "avas_focus_change", "value", change));
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(attributes)
                    .setOnAudioFocusChangeListener(focusCallback::accept,
                            new Handler(Looper.getMainLooper())).build();
            int granted = manager.requestAudioFocus(focus);
            event(diagnostics, "avas_focus_request", "result", granted, "route", "navigation");
            if (granted != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                throw new IllegalStateException("Navigation audio focus denied");
            }
            int maximum = manager.getStreamMaxVolume(navStream);
            if (maximum <= 0) throw new IllegalStateException("No NAV stream on this firmware");
            int previous = captureNavVolume();
            manager.setStreamVolume(navStream, maximum, 0);
            event(diagnostics, "avas_mute_volume", "phase", "navigation", "saved_volume",
                    previous, "requested_volume", maximum,
                    "actual_volume", safeStreamVolume());
            navigationRoute.prepare(dirty -> settings.putInt(AvasShellSettings.DIRTY, dirty));
            if (cancelled(ticket, cancelled)) return;

            int channelMask = header.channels == 1
                    ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
            int minimum = AudioTrack.getMinBufferSize(
                    header.sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT);
            if (minimum <= 0) throw new IllegalStateException("Invalid AudioTrack buffer " + minimum);
            int bufferBytes = align(Math.max(minimum, header.frameSize * 256), header.frameSize);
            output = new AudioTrack.Builder().setAudioAttributes(attributes)
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(header.sampleRate)
                            .setChannelMask(channelMask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(bufferBytes).build();
            if (output.getState() != AudioTrack.STATE_INITIALIZED) {
                throw new IllegalStateException("AudioTrack not initialized");
            }
            registerPlaybackSource(output, MusicPlaybackSource.EVENT);
            event(diagnostics, "avas_track_state", "phase", "created", "state",
                    safeTrackState(output), "play_state", safePlayState(output),
                    "buffer_bytes", bufferBytes);
            synchronized (trackLock) {
                if (ticket != generation.get()) return;
                activeTrack = output;
            }
            session.bind(output);
            output.setVolume(1f);
            byte[] zeroPcm = AvasPlaybackPlan.zeroPcm(bufferBytes);
            byte[] scaled = new byte[bufferBytes];
            AudioTrack playbackOutput = output;
            AvasNavSourcePlayback.Result gateResult = AvasNavSourcePlayback.await(navGate,
                    bufferBytes / header.frameSize,
                    Math.max(1, Math.min(bufferBytes / header.frameSize, header.sampleRate / 50)),
                    () -> cancelled(ticket, cancelled), new AvasNavSourcePlayback.ZeroWriter() {
                        @Override public long prefill(long frames) throws Exception {
                            return AvasAudioPlayer.this.prefill(playbackOutput, zeroPcm,
                                    header.frameSize, ticket, cancelled, null, session)
                                    / header.frameSize;
                        }

                        @Override public long write(long frames) throws Exception {
                            return writeZeros(playbackOutput, zeroPcm,
                                    Math.toIntExact(frames * header.frameSize), header.frameSize,
                                    ticket, cancelled, null, session) / header.frameSize;
                        }
                    }, () -> {
                        long playCalledMs = SystemClock.elapsedRealtime();
                        playbackOutput.play();
                        return playCalledMs;
                    }, SystemClock::elapsedRealtime, gateTrace);
            silenceFrames = gateResult.silenceFrames;
            framesWritten = silenceFrames;
            if (gateResult.cancelled) return;
            event(diagnostics, "avas_track_state", "phase", "played", "state",
                    safeTrackState(output), "play_state", safePlayState(output));
            event(diagnostics, "avas_play_begin", "file", wav.getName(), "volume", initialVolume,
                    "route", "navigation", "savedNav", previous, "navMax", maximum,
                    "sampleRate", header.sampleRate, "channels", header.channels,
                    "requestedFlags", "0x20000", "javaFlags", attributes.getFlags());
            event(diagnostics, "avas_nav_source_gate", "phase", "initial", "status",
                    gateResult.initial.status, "value", gateResult.initial.value,
                    "ready", gateResult.initial.valid() && gateResult.initial.value == 0,
                    "fallback_polling", navGate.fallbackPolling());
            event(diagnostics, "avas_nav_source_gate", "phase", "final", "status",
                    gateResult.finalSnapshot.status, "value", gateResult.finalSnapshot.value,
                    "ready", true, "zero_output_started_ms", gateResult.zeroStartedMs,
                    "gate_opened_ms", gateResult.gateOpenedMs);
            logNavSourceDiagnostics(diagnostics, navGate, gateTrace);

            byte[] pcm = new byte[align(Math.max(bufferBytes, 4096), header.frameSize)];
            if (scaled.length < pcm.length) scaled = new byte[pcm.length];
            try (FileInputStream input = new FileInputStream(wav)) {
                skipFully(input, header.dataOffset);
                if (!cueGate.awaitEventStart(() -> cancelled(ticket, cancelled))) return;
                long remaining = header.dataBytes;
                while (remaining > 0 && !cancelled(ticket, cancelled)) {
                    int wanted = (int) Math.min(pcm.length, remaining);
                    readFully(input, pcm, wanted);
                    int written = write(output, pcm, scaled, wanted, header.frameSize, ticket,
                            cancelled, currentVolume, initialVolume, null, "wav", session);
                    long writtenFrames = written / header.frameSize;
                    framesWritten += writtenFrames;
                    fileFrames += writtenFrames;
                    remaining -= written;
                    if (written < wanted) break;
                }
            }
            long requiredTail = AvasPlaybackPlan.tailPaddingFrames(framesWritten,
                    bufferBytes / header.frameSize);
            if (requiredTail > 0 && !cancelled(ticket, cancelled)) {
                int bytes = Math.toIntExact(requiredTail * header.frameSize);
                byte[] tail = AvasPlaybackPlan.zeroPcm(bytes);
                int written = write(output, tail, scaled, bytes, header.frameSize, ticket,
                        cancelled, currentVolume, initialVolume, null, "tail", session);
                tailFrames = written / header.frameSize;
                framesWritten += tailFrames;
            }
            drain(output, framesWritten, ticket, cancelled, session);
            event(diagnostics, "avas_play_end", "route", "navigation",
                    "interrupted", cancelled(ticket, cancelled), "framesWritten", framesWritten,
                    "silenceFrames", silenceFrames, "fileFrames", fileFrames,
                    "tailFrames", tailFrames,
                    "nav_source_observed", navGate.value(),
                    "playbackHead", safePlaybackHead(output));
        } catch (Exception failure) {
            if (navGate != null) logNavSourceDiagnostics(diagnostics, navGate, gateTrace);
            playbackFailure = failure;
            throw failure;
        } finally {
            if (navGate != null) {
                try { navGate.close(); }
                catch (Exception cleanupFailure) {
                    if (playbackFailure != null) playbackFailure.addSuppressed(cleanupFailure);
                    event(diagnostics, "avas_nav_source_gate", "phase", "unregister_error",
                            "error", cleanupFailure.toString());
                }
            }
            synchronized (trackLock) {
                if (activeTrack == output) activeTrack = null;
            }
            session.finalSample(output);
            session.unbind(output);
            release(output);
            try {
                restore(focus, diagnostics);
            } catch (Exception cleanupFailure) {
                if (playbackFailure != null) playbackFailure.addSuppressed(cleanupFailure);
                else throw cleanupFailure;
            } finally {
                synchronized (exteriorSessionLock) {
                    navigationSessionActive = false;
                }
            }
        }
    }

    void stop() {
        generation.incrementAndGet();
        AvasFocusMaintainer focusMaintainer;
        synchronized (trackLock) {
            focusMaintainer = activeFocusMaintainer;
            activeFocusMaintainer = null;
        }
        if (focusMaintainer != null) focusMaintainer.close();
        synchronized (exteriorSessionLock) {
            synchronized (trackLock) {
                if (activeTrack != null) {
                    try {
                        activeTrack.pause();
                        activeTrack.flush();
                    } catch (Exception ignored) {
                    }
                }
                if (activeMicrophoneTrack != null) {
                    if (activeMicrophoneGain != null) activeMicrophoneGain.started = false;
                    try {
                        activeMicrophoneTrack.pause();
                        activeMicrophoneTrack.flush();
                        MusicPlaybackSource.released(activeMicrophoneTrack);
                        activeMicrophoneTrack.release();
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }

    @Override
    public void close() {
        synchronized (exteriorSessionLock) {
            closed = true;
            exteriorSessionLock.notifyAll();
        }
        navigationMonitor.close();
        stop();
        try {
            settings.close();
        } catch (Exception failure) {
            event("avas_settings_provider_release_error", "error", failure.toString());
        }
    }

    private static final AvasPcmTransfer.Clock PCM_CLOCK = new AvasPcmTransfer.Clock() {
        @Override public long now() { return SystemClock.elapsedRealtime(); }
        @Override public void sleep(long millis) throws InterruptedException { Thread.sleep(millis); }
    };

    private int write(AudioTrack output, byte[] pcm, byte[] scaled, int length, int frameSize,
            long ticket, BooleanSupplier externalCancellation, IntSupplier currentVolume,
            int initialVolume, ExteriorGain exteriorGain, String phase, SessionDiagnostics diagnostics)
            throws Exception {
        return write(output, pcm, scaled, length, frameSize, ticket, externalCancellation,
                currentVolume, initialVolume, exteriorGain, phase, diagnostics, null);
    }

    private int write(AudioTrack output, byte[] pcm, byte[] scaled, int length, int frameSize,
            long ticket, BooleanSupplier externalCancellation, IntSupplier currentVolume,
            int initialVolume, ExteriorGain exteriorGain, String phase, SessionDiagnostics diagnostics,
            AvasLockCycle.Reservation reservation) throws Exception {
        return AvasPcmTransfer.write(length, frameSize,
                () -> cancelled(ticket, externalCancellation), new AvasPcmTransfer.Output() {
            @Override public void awaitReady() throws Exception {
                if (exteriorGain != null) awaitExterior(() -> cancelled(ticket, externalCancellation));
            }
            @Override public int write(int offset, int writable) throws Exception {
                IntSupplier transfer;
                if (exteriorGain != null) {
                    exteriorGain.update();
                    // Keep original PCM peaks intact: amplification belongs to this track's effect.
                    transfer = () -> {
                        synchronized (exteriorSessionLock) {
                            return exteriorPaused() ? 0
                                    : output.write(pcm, offset, writable, AudioTrack.WRITE_NON_BLOCKING);
                        }
                    };
                } else {
                    int volume = currentVolume == null ? initialVolume : clamp(currentVolume.getAsInt());
                    AvasWav.scalePcm16(pcm, offset, scaled, 0, writable, volume);
                    transfer = () -> output.write(scaled, 0, writable, AudioTrack.WRITE_NON_BLOCKING);
                }
                if (!"wav".equals(phase) || diagnostics.firstWavWrite) return transfer.getAsInt();
                return cueGate.writeEventStart(() -> cancelled(ticket, externalCancellation),
                        () -> exteriorGain != null && exteriorPaused(),
                        reservation == null ? transfer : () -> reservation.writeFirstWav(transfer, frameSize));
            }
            @Override public void written(int offset, int count) {
                if (exteriorGain != null && "wav".equals(phase)) {
                    diagnostics.exteriorPcm(pcm, offset, count);
                }
                diagnostics.positiveWrite(output, phase, count / frameSize);
            }
            @Override public void idle() { diagnostics.initialSample(output); }
        }, PCM_CLOCK);
    }

    private int prefill(AudioTrack output, byte[] zeroPcm, int frameSize, long ticket,
            BooleanSupplier externalCancellation, ExteriorGain exteriorGain,
            SessionDiagnostics diagnostics) throws Exception {
        if (cancelled(ticket, externalCancellation)) return 0;
        if (exteriorGain != null) awaitExterior(() -> cancelled(ticket, externalCancellation));
        if (exteriorGain != null) exteriorGain.update();
        int written = output.write(zeroPcm, 0, zeroPcm.length, AudioTrack.WRITE_BLOCKING);
        if (written < 0) throw new IllegalStateException("AudioTrack prefill=" + written);
        if (written % frameSize != 0) throw new IllegalStateException("AudioTrack split a PCM frame");
        if (written != zeroPcm.length && !cancelled(ticket, externalCancellation)) {
            throw new IllegalStateException("AudioTrack partial prefill=" + written
                    + "/" + zeroPcm.length);
        }
        if (written > 0) diagnostics.positiveWrite(output, "silence", written / frameSize);
        return written;
    }

    /** One bounded non-blocking zero write so the absolute NAV_SOURCE deadline remains authoritative. */
    private int writeZeros(AudioTrack output, byte[] zeroPcm, int length, int frameSize,
            long ticket, BooleanSupplier externalCancellation, ExteriorGain exteriorGain,
            SessionDiagnostics diagnostics) throws Exception {
        if (cancelled(ticket, externalCancellation)) return 0;
        int written;
        if (exteriorGain != null) {
            exteriorGain.update();
            synchronized (exteriorSessionLock) {
                // The gate's waiter accounts for NAV pauses in its admission deadline.
                written = exteriorPaused() ? 0
                        : output.write(zeroPcm, 0, length, AudioTrack.WRITE_NON_BLOCKING);
            }
        } else written = output.write(zeroPcm, 0, length, AudioTrack.WRITE_NON_BLOCKING);
        if (written < 0) {
            if (cancelled(ticket, externalCancellation)) return 0;
            throw new IllegalStateException("AudioTrack zero write=" + written);
        }
        if (written % frameSize != 0) throw new IllegalStateException("AudioTrack split a PCM frame");
        if (written > 0) diagnostics.positiveWrite(output, "silence", written / frameSize);
        return written;
    }

    private void drain(AudioTrack output, long framesWritten, long ticket,
            BooleanSupplier externalCancellation, SessionDiagnostics diagnostics) throws Exception {
        drain(output, framesWritten, ticket, externalCancellation, diagnostics, null, 3000);
    }

    private void drain(AudioTrack output, long framesWritten, long ticket,
            BooleanSupplier externalCancellation, SessionDiagnostics diagnostics,
            ExteriorGain exteriorGain, long timeoutMillis) throws Exception {
        AvasPcmTransfer.drain(framesWritten, timeoutMillis,
                () -> cancelled(ticket, externalCancellation),
                () -> Integer.toUnsignedLong(output.getPlaybackHeadPosition()), () -> {
                    if (exteriorGain != null) exteriorGain.update();
                    diagnostics.initialSample(output);
                }, PCM_CLOCK, () -> {
                    if (exteriorGain != null) awaitExterior(() -> cancelled(ticket, externalCancellation));
                });
        if (exteriorGain != null && !cancelled(ticket, externalCancellation)) {
            awaitPresentation(output, framesWritten, () -> cancelled(ticket, externalCancellation),
                    diagnostics.context);
        }
    }

    private void awaitPresentation(AudioTrack output, long frames, BooleanSupplier cancelled,
            AvasAudioDiagnostics.Context diagnostics) throws Exception {
        AudioTimestamp stamp = new AudioTimestamp();
        long sampled = System.nanoTime();
        boolean timestamp = false;
        try { timestamp = output.getTimestamp(stamp); } catch (RuntimeException ignored) { }
        long waitNs = AvasOutputCompletion.remainingNs(frames, output.getSampleRate(),
                timestamp ? stamp.framePosition : -1, timestamp ? stamp.nanoTime : -1,
                sampled, output.getBufferSizeInFrames());
        event(diagnostics, "avas_output_completion", "frames", frames,
                "timestamp_available", timestamp, "timestamp_frame", stamp.framePosition,
                "timestamp_nano", stamp.nanoTime, "sampled_nano", sampled,
                "remaining_ns", waitNs, "sample_rate", output.getSampleRate());
        long until = sampled + waitNs;
        while (!cancelled.getAsBoolean() && System.nanoTime() < until) Thread.sleep(5);
    }

    private void restore(AudioFocusRequest focus) throws Exception {
        restore(focus, null);
    }

    private void stopFocusMaintainer(AvasFocusMaintainer owned) {
        if (owned == null) return;
        synchronized (trackLock) {
            if (activeFocusMaintainer == owned) activeFocusMaintainer = null;
        }
        owned.close();
    }

    private void focusReport(AvasAudioDiagnostics.Context diagnostics,
            AvasFocusMaintainer.Report report) {
        event(diagnostics, "avas_focus_maintenance", "phase", report.phase,
                "result", report.result, "successes", report.successes,
                "failures", report.failures, "error", report.error);
    }

    private void restore(AudioFocusRequest focus, AvasAudioDiagnostics.Context diagnostics)
            throws Exception {
        restore(focus, diagnostics, false);
    }

    private void restore(AudioFocusRequest focus, AvasAudioDiagnostics.Context diagnostics,
            boolean rejected) throws Exception {
        Exception failure = null;
        boolean interrupted = Thread.interrupted();
        int dirty = 0;
        try {
            // A failed marker update cannot turn a known rejection into a PAD/RADIO switch.
            dirty = rejected ? AvasShellSettings.EXTERIOR_UNACQUIRED : settings.getInt(AvasShellSettings.DIRTY, 0);
        } catch (Exception settingsFailure) {
            failure = settingsFailure;
        }
        if (dirty == AvasShellSettings.EXTERIOR_DIRTY
                || dirty == AvasShellSettings.EXTERIOR_CHANNEL0_DIRTY
                || dirty == AvasShellSettings.EXTERIOR_DEVICE3_DIRTY
                || dirty == AvasShellSettings.EXTERIOR_UNACQUIRED
                || dirty == AvasShellSettings.EXTERIOR_SHARED) {
            try {
                route.release(focus, diagnostics, dirty);
            } catch (Exception routeFailure) {
                failure = routeFailure;
            }
        } else if (AvasNavigationRecovery.requiresRelease(dirty)) {
            try {
                navigationRoute.release(focus, dirty,
                        next -> settings.putInt(AvasShellSettings.DIRTY, next));
            } catch (Exception routeFailure) {
                failure = routeFailure;
            }
        } else if (dirty != AvasShellSettings.CLEAN
                && dirty != AvasShellSettings.NAVIGATION_REJECTED) {
            failure = new IllegalStateException("Unknown AVAS route marker " + dirty);
        } else if (focus != null) {
            try {
                manager.abandonAudioFocusRequest(focus);
            } catch (Exception focusFailure) {
                failure = combine(failure, focusFailure);
            }
        }
        interrupted |= Thread.interrupted();
        try {
            if (nav.available()) restoreNavVolume(diagnostics);
        } catch (Exception stateFailure) {
            failure = combine(failure, stateFailure);
        }
        if (failure == null) {
            try {
                settings.putInt(AvasShellSettings.DIRTY, AvasShellSettings.CLEAN);
            } catch (Exception markerFailure) {
                failure = markerFailure;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        if (failure != null) throw failure;
    }

    private void restoreNavVolume(AvasAudioDiagnostics.Context diagnostics) throws Exception {
        int navStream = nav.require();
        String volumeKey = nav.savedKey(AvasShellSettings.SAVED_NAV);
        String muteKey = nav.savedKey(AvasShellSettings.SAVED_MUTE);
        int savedNav = settings.getInt(volumeKey, -1);
        int savedMute = settings.getInt(muteKey, -1);
        AvasNavVolumePolicy.restore(savedNav, savedMute,
                value -> manager.setStreamVolume(navStream, value, 0),
                () -> settings.putInt(volumeKey, -1),
                () -> manager.isStreamMute(navStream),
                muted -> route.mute(navStream, muted, diagnostics),
                () -> settings.putInt(muteKey, -1));
        if (savedNav >= 0) {
            event(diagnostics, "avas_nav_restored", "volume", savedNav,
                    "actual", safeStreamVolume());
        }
        if (savedMute >= 0) {
            event(diagnostics, "avas_mute_volume", "phase", "restored", "volume",
                    safeStreamVolume(), "muted", safeStreamMute());
        }
    }

    private static Exception combine(Exception first, Exception next) {
        if (first == null) return next;
        first.addSuppressed(next);
        return first;
    }

    private boolean cancelled(long ticket, BooleanSupplier external) {
        return ticket != generation.get() || external != null && external.getAsBoolean();
    }

    private AvasNavSourceGate newNavSourceGate() {
        return new AvasNavSourceGate(new AvasNavSourceTransport(context),
                new AvasNavSourceGate.Clock() {
                    @Override public long now() { return SystemClock.elapsedRealtime(); }
                    @Override public void sleep(long millis) throws InterruptedException {
                        Thread.sleep(millis);
                    }
                });
    }

    private void logNavSourceDiagnostics(AvasAudioDiagnostics.Context diagnostics,
            AvasNavSourceGate gate, AvasNavSourcePlayback.Trace trace) {
        AvasNavSourceGate.Diagnostics state = gate.diagnostics();
        if (!"open".equals(trace.outcome) || gate.hadFailure()) {
            event(diagnostics, "avas_nav_source_failure_evidence", "outcome", trace.outcome,
                    "route_focus_timeline", diagnostics == null ? "no_request_context" : diagnostics.timeline(),
                    "evidence", gate.evidence(), "registration_error", state.lastError,
                    "initial_status", trace.initialStatus, "initial_value", trace.initialValue,
                    "final_status", trace.finalStatus, "final_value", trace.finalValue,
                    "play_called_ms", trace.playCalledMs, "zero_output_started_ms", trace.zeroStartedMs,
                    "gate_opened_ms", trace.gateOpenedMs, "silence_frames", trace.silenceFrames);
        }
        event(diagnostics, "avas_nav_source_listener", "registration_failed",
                state.registrationFailed, "registration_finished_ms", state.registrationFinishedMs,
                "callback_count", state.callbacks, "callback_error_count", state.callbackErrors,
                "last_callback_ms", state.lastCallbackMs,
                "last_callback_value", state.lastCallbackValue, "last_error", state.lastError,
                "zero_callback_count", state.zeroCallbacks,
                "one_callback_count", state.oneCallbacks,
                "first_zero_callback_ms", state.firstZeroCallbackMs,
                "fallback_polling", gate.fallbackPolling());
        event(diagnostics, "avas_nav_source_get", "read_started_ms", state.getStartedMs,
                "read_finished_ms", state.getFinishedMs,
                "read_duration_ms", state.getStartedMs < 0 || state.getFinishedMs < 0
                        ? -1 : state.getFinishedMs - state.getStartedMs,
                "stale", state.getStale, "observed_value", gate.value(),
                "ready", gate.ready());
        event(diagnostics, "avas_nav_source_gate_timeline", "outcome", trace.outcome,
                "initial_status", trace.initialStatus, "initial_value", trace.initialValue,
                "final_status", trace.finalStatus, "final_value", trace.finalValue,
                "play_called_ms", trace.playCalledMs,
                "zero_output_started_ms", trace.zeroStartedMs,
                "gate_opened_ms", trace.gateOpenedMs,
                "silence_frames", trace.silenceFrames);
    }

    private static int clamp(int volume) {
        return Math.max(0, Math.min(100, volume));
    }

    private static int align(int value, int frameSize) {
        return value - value % frameSize;
    }

    private Object safeStreamVolume() {
        try { return manager.getStreamVolume(nav.require()); }
        catch (Throwable failure) { return "unavailable:" + failure; }
    }

    private Object safeStreamMute() {
        try { return manager.isStreamMute(nav.require()); }
        catch (Throwable failure) { return "unavailable:" + failure; }
    }

    private static long safePlaybackHead(AudioTrack output) {
        AvasAudioDiagnostics.Snapshot snapshot = AvasAudioDiagnostics.safeProbe(() ->
                AvasAudioDiagnostics.Snapshot.ready(
                        Integer.toUnsignedLong(output.getPlaybackHeadPosition())));
        return snapshot.available ? snapshot.playbackHead : -1;
    }

    private static Object safeTrackState(AudioTrack output) {
        try { return output.getState(); }
        catch (Throwable failure) { return "unavailable:" + failure; }
    }

    private static Object safePlayState(AudioTrack output) {
        try { return output.getPlayState(); }
        catch (Throwable failure) { return "unavailable:" + failure; }
    }

    private static void skipFully(FileInputStream input, long bytes) throws Exception {
        long remaining = bytes;
        while (remaining > 0) {
            long skipped = input.skip(remaining);
            if (skipped <= 0) {
                if (input.read() < 0) throw new IllegalStateException("Unexpected end of WAV header");
                skipped = 1;
            }
            remaining -= skipped;
        }
    }

    private static void readFully(FileInputStream input, byte[] target, int length) throws Exception {
        int offset = 0;
        while (offset < length) {
            int count = input.read(target, offset, length - offset);
            if (count < 0) throw new IllegalStateException("Unexpected end of WAV PCM");
            if (count > 0) offset += count;
        }
    }

    private static void release(AudioTrack output) {
        if (output == null) return;
        MusicPlaybackSource.released(output);
        // Discard queued PCM while the exterior route/effect still belongs to this track.
        try { output.setVolume(0f); } catch (Exception ignored) { }
        try {
            output.pause();
            output.flush();
        } catch (Exception ignored) {
        }
        try {
            output.release();
        } catch (Exception ignored) {
        }
    }

    private void registerPlaybackSource(AudioTrack track, String source) {
        int id = MusicPlaybackSource.register(track, source);
        event("avas_playback_source", "source", source, "player_id", id,
                "identity_registered", id > 0);
    }

    private void event(String kind, Object... fields) {
        event((AvasAudioDiagnostics.Context) null, kind, fields);
    }

    private void event(AvasAudioDiagnostics.Context context, String kind, Object... fields) {
        if (context != null) context.record(SystemClock.elapsedRealtime(), kind, fields);
        if (!DiagnosticLogPolicy.shouldProduce(kind)) return;
        if (log == null) return;
        try {
            JSONObject event = new JSONObject().put("kind", kind);
            if (context != null) {
                event.put("request", context.requestId).put("profile", context.profile)
                        .put("source", context.source).put("helper_pid", context.helperPid)
                        .put("accepted_t_ms", context.acceptedMs)
                        .put("enqueued_t_ms", context.enqueuedMs);
            }
            for (int i = 0; i + 1 < fields.length; i += 2) event.put(String.valueOf(fields[i]), fields[i + 1]);
            log.accept(event);
        } catch (Throwable ignored) {
        }
    }

    private final class NavStateMonitor {
        private final AvasAudioDiagnostics.Context diagnostics;
        private final ScheduledExecutorService executor;
        private volatile String phase = "preparation";
        private ScheduledFuture<?> sampling;
        private boolean finished;

        NavStateMonitor(AvasAudioDiagnostics.Context diagnostics) {
            this.diagnostics = diagnostics;
            executor = Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "avas-nav-state");
                thread.setDaemon(true);
                return thread;
            });
        }

        void start() {
            if (!DiagnosticLogPolicy.extended()) return;
            sampling = executor.scheduleWithFixedDelay(this::sample, 0,
                    NAV_STATE_SAMPLE_MS, TimeUnit.MILLISECONDS);
        }

        void phase(String next) {
            phase = next;
        }

        synchronized void finish() {
            if (finished) return;
            finished = true;
            if (sampling != null) sampling.cancel(false);
            phase = "post_cleanup";
            executor.execute(this::sample);
            executor.shutdown();
        }

        private void sample() {
            route.logNavigationState(diagnostics, phase);
        }
    }

    /** Worker-owned effect: unique to one exterior track, never attached to NAV audition. */
    private final class ExteriorGain implements AutoCloseable {
        private final AudioTrack output;
        private final IntSupplier currentVolume;
        private final int initialVolume;
        private final AvasAudioDiagnostics.Context diagnostics;
        private LoudnessEnhancer loudness;
        private int appliedVolume = -1;
        private AvasExteriorVolume navVolume;
        private float appliedAttenuation = -1f;
        private boolean disposed;
        private final String source;
        private BooleanSupplier cancelled = () -> false;
        private boolean started;
        private boolean navigationPaused;
        private IntConsumer flushed = head -> { };

        ExteriorGain(AudioTrack output, IntSupplier currentVolume, int initialVolume,
                AvasAudioDiagnostics.Context diagnostics, String source) {
            this.output = output;
            this.currentVolume = currentVolume;
            this.initialVolume = initialVolume;
            this.diagnostics = diagnostics;
            this.source = source;
        }

        synchronized void prepare() {
            synchronized (exteriorSessionLock) { exteriorOutputs.add(this); }
            int volume = volume();
            // Until the native NAV curve is available, stay silent. The app forwards volume edges.
            output.setVolume(0f);
            try {
                navVolume = new AvasExteriorVolume(manager, nav.require(), output, () -> {
                    try { update(); }
                    catch (RuntimeException failure) {
                        event(diagnostics, "avas_exterior_gain_error", "error", failure.toString());
                    }
                },
                        error -> event(diagnostics, "avas_nav_compensation", "available", error.isEmpty(),
                                "error", error, "fallback", error.isEmpty() ? "" : "exterior_silent"));
                navVolume.start();
            } catch (Exception failure) {
                event(diagnostics, "avas_nav_compensation", "available", false,
                        "error", failure.toString(), "fallback", "exterior_silent");
            }
            // A failed optional effect must not prevent ordinary PCM playback or route cleanup.
            try {
                int sessionId = output.getAudioSessionId();
                if (sessionId <= 0) throw new IllegalStateException("No private audio session");
                loudness = new LoudnessEnhancer(sessionId);
                loudness.setTargetGain(AvasPlaybackPlan.exteriorTargetGainMb(volume));
                int result = loudness.setEnabled(true);
                if (result != AudioEffect.SUCCESS || !loudness.getEnabled()) {
                    throw new IllegalStateException("LoudnessEnhancer enable=" + result);
                }
                event(diagnostics, "avas_loudness_state", "phase", "enabled",
                        "session_id", sessionId, "target_gain_mb", loudness.getTargetGain());
            } catch (Exception failure) {
                unavailable(failure);
            }
            applyVolume(volume);
        }

        synchronized void update() {
            if (disposed) return;
            int volume = volume();
            float attenuation = navVolume == null ? 0f : navVolume.attenuation();
            if (volume == appliedVolume && attenuation == appliedAttenuation) return;
            if (loudness != null) {
                try {
                    loudness.setTargetGain(AvasPlaybackPlan.exteriorTargetGainMb(volume));
                } catch (Exception failure) {
                    unavailable(failure);
                }
            }
            applyVolume(volume);
        }

        synchronized int appliedVolume() { return appliedVolume; }

        synchronized void refreshNavigationVolume() {
            if (!disposed && navVolume != null) navVolume.refresh();
        }

        synchronized boolean loudnessEnabled() { return loudness != null; }

        synchronized int targetGainMb() {
            return loudness == null ? 0
                    : AvasPlaybackPlan.exteriorTargetGainMb(appliedVolume);
        }

        private int volume() {
            return currentVolume == null ? initialVolume : clamp(currentVolume.getAsInt());
        }

        private void applyVolume(int volume) {
            float attenuation = navVolume == null ? 0f : navVolume.attenuation();
            float playerVolume = AvasPlaybackPlan.exteriorPlayerVolume(volume, loudness != null) * attenuation;
            int result = output.setVolume(playerVolume);
            if (result != AudioTrack.SUCCESS) {
                throw new IllegalStateException("Exterior player volume=" + result);
            }
            appliedVolume = volume;
            appliedAttenuation = attenuation;
            event(diagnostics, "avas_exterior_gain", "volume", volume,
                    "nav_compensation", attenuation, "shared_volume_changed", true,
                    "player_volume", playerVolume, "loudness_enabled", loudness != null,
                    "target_gain_mb", loudness == null ? 0
                            : AvasPlaybackPlan.exteriorTargetGainMb(volume), "pcm_multiplier", 1);
        }

        private void unavailable(Exception failure) {
            releaseLoudness();
            event(diagnostics, "avas_loudness_state", "phase", "unavailable",
                    "fallback", "unboosted_pcm", "error", failure.toString());
        }

        @Override public synchronized void close() {
            disposed = true;
            synchronized (exteriorSessionLock) { exteriorOutputs.remove(this); }
            if (navVolume != null) navVolume.close();
            navVolume = null;
            releaseLoudness();
        }

        private void pauseForNavigation() {
            if (!started || cancelled.getAsBoolean()) return;
            output.pause();
            if (!MusicPlaybackSource.EVENT.equals(source)) {
                int head = output.getPlaybackHeadPosition();
                output.flush();
                flushed.accept(head);
            }
            navigationPaused = true;
        }

        private void resumeAfterNavigation() {
            if (navigationPaused && started && !cancelled.getAsBoolean()) {
                output.play();
                navigationPaused = false;
            }
        }

        private void releaseLoudness() {
            LoudnessEnhancer owned = loudness;
            loudness = null;
            if (owned == null) return;
            try {
                owned.release();
                event(diagnostics, "avas_loudness_state", "phase", "released");
            } catch (Exception failure) {
                event(diagnostics, "avas_loudness_state", "phase", "release_error",
                        "error", failure.toString());
            }
        }
    }

    private final class SessionDiagnostics {
        private final AvasAudioDiagnostics.Context context;
        private AvasAudioDiagnostics.SampleGate gate;
        private boolean firstPositiveWrite;
        private boolean firstWavWrite;
        private boolean firstProgress;
        private int initialUnderruns = -1;
        private String routedDevice = "";
        private boolean finalSampled;
        private long silenceSubmittedFrames;
        private long fileSubmittedFrames;
        private long tailSubmittedFrames;
        private AvasAudioDiagnostics.PcmLevels exteriorLevels;
        private boolean pcmLevelsFailed;
        private final AudioRouting.OnRoutingChangedListener routingListener = routing -> {
            if (routing instanceof AudioTrack) routedDeviceChanged((AudioTrack) routing,
                    "callback", SystemClock.elapsedRealtime());
        };

        SessionDiagnostics(AvasAudioDiagnostics.Context context) { this.context = context; }

        void bind(AudioTrack output) {
            gate = new AvasAudioDiagnostics.SampleGate(SystemClock.elapsedRealtime());
            try {
                initialUnderruns = output.getUnderrunCount();
                event(context, "avas_underrun_baseline", "available", true,
                        "underruns", initialUnderruns);
            } catch (Throwable failure) {
                event(context, "avas_underrun_baseline", "available", false,
                        "error", String.valueOf(failure));
            }
            try {
                output.addOnRoutingChangedListener(routingListener,
                        new Handler(Looper.getMainLooper()));
            } catch (Throwable failure) {
                event(context, "avas_routing_listener", "available", false,
                        "error", String.valueOf(failure));
            }
        }

        void unbind(AudioTrack output) {
            if (output == null) return;
            try {
                output.removeOnRoutingChangedListener(routingListener);
            } catch (Throwable failure) {
                event(context, "avas_routing_listener", "phase", "remove", "available", false,
                        "error", String.valueOf(failure));
            }
        }

        void positiveWrite(AudioTrack output, String phase, long frames) {
            if ("silence".equals(phase)) silenceSubmittedFrames += frames;
            else if ("wav".equals(phase)) fileSubmittedFrames += frames;
            else if ("tail".equals(phase)) tailSubmittedFrames += frames;
            if (!firstPositiveWrite) {
                firstPositiveWrite = true;
                event(context, "avas_first_positive_write", "phase", phase, "frames", frames,
                        "write_t_ms", SystemClock.elapsedRealtime());
            }
            if ("wav".equals(phase) && !firstWavWrite) {
                firstWavWrite = true;
                event(context, "avas_first_wav_submission", "frames", frames,
                        "submission_t_ms", SystemClock.elapsedRealtime());
            }
            initialSample(output);
        }

        void initialSample(AudioTrack output) {
            if (!DiagnosticLogPolicy.extended()) return;
            long now = SystemClock.elapsedRealtime();
            if (gate == null) gate = new AvasAudioDiagnostics.SampleGate(now);
            if (!gate.initial(now)) return;
            sample(output, "initial", now);
        }

        void finalSample(AudioTrack output) {
            if (output == null || finalSampled) return;
            finalSampled = true;
            sample(output, "final", SystemClock.elapsedRealtime());
            if (exteriorLevels != null && !pcmLevelsFailed) {
                event(context, "avas_pcm_levels", "position", "before_native_gain",
                        "accepted_samples", exteriorLevels.samples, "peak", exteriorLevels.peak,
                        "rms", exteriorLevels.rms(), "post_effect_pcm", "not_observable",
                        "physical_output", "unknown");
            }
        }

        void exteriorPcm(byte[] pcm, int offset, int count) {
            if (!DiagnosticLogPolicy.extended()) return;
            if (pcmLevelsFailed) return;
            try {
                if (exteriorLevels == null) exteriorLevels = new AvasAudioDiagnostics.PcmLevels();
                exteriorLevels.record(pcm, offset, count);
            } catch (Exception failure) {
                pcmLevelsFailed = true;
                event(context, "avas_pcm_levels_unavailable", "error", failure.toString());
            }
        }

        private void sample(AudioTrack output, String phase, long now) {
            AvasAudioDiagnostics.Snapshot head = AvasAudioDiagnostics.safeProbe(() ->
                    AvasAudioDiagnostics.Snapshot.ready(
                            Integer.toUnsignedLong(output.getPlaybackHeadPosition())));
            boolean timestampAvailable = false;
            long timestampFrame = -1;
            long timestampNano = -1;
            String timestampError = "";
            try {
                AudioTimestamp timestamp = new AudioTimestamp();
                timestampAvailable = output.getTimestamp(timestamp);
                if (timestampAvailable) {
                    timestampFrame = timestamp.framePosition;
                    timestampNano = timestamp.nanoTime;
                }
            } catch (Throwable failure) {
                timestampError = String.valueOf(failure);
            }
            int underruns = -1;
            String underrunError = "";
            try {
                underruns = output.getUnderrunCount();
                if (initialUnderruns < 0) initialUnderruns = underruns;
            } catch (Throwable failure) {
                underrunError = String.valueOf(failure);
            }
            String device = routedDeviceChanged(output, phase, now);
            event(context, "avas_audio_sample", "phase", phase, "sample_t_ms", now,
                    "playback_head_available", head.available, "playback_head", head.playbackHead,
                    "playback_head_error", head.error, "timestamp_available", timestampAvailable,
                    "timestamp_frame", timestampFrame, "timestamp_nano", timestampNano,
                    "timestamp_error", timestampError, "routed_device", device,
                    "underruns", underruns, "underrun_error", underrunError,
                    "underrun_delta", underruns >= 0 && initialUnderruns >= 0
                            ? Math.max(0, underruns - initialUnderruns) : -1,
                    "silence_submitted_frames", silenceSubmittedFrames,
                    "file_submitted_frames", fileSubmittedFrames,
                    "tail_submitted_frames", tailSubmittedFrames);
            if (!firstProgress && (head.available && head.playbackHead > 0
                    || timestampAvailable && timestampFrame > 0)) {
                firstProgress = true;
                if (gate != null) gate.progress();
                event(context, "avas_first_track_progress", "playback_head", head.playbackHead,
                        "timestamp_available", timestampAvailable, "timestamp_frame",
                        timestampFrame, "timestamp_nano", timestampNano, "progress_t_ms", now);
            }
        }

        private String routedDeviceChanged(AudioTrack output, String phase, long now) {
            String currentDevice;
            try {
                AudioDeviceInfo device = output.getRoutedDevice();
                currentDevice = device == null ? "unavailable"
                        : device.getId() + ":" + device.getType() + ":" + device.getProductName();
            } catch (Throwable failure) {
                currentDevice = "error:" + failure;
            }
            if (!currentDevice.equals(routedDevice)) {
                event(context, "avas_routed_device_changed", "phase", phase, "from",
                        routedDevice.isEmpty() ? "unavailable" : routedDevice,
                        "to", currentDevice, "change_t_ms", now);
                routedDevice = currentDevice;
            }
            return currentDevice;
        }
    }
}
