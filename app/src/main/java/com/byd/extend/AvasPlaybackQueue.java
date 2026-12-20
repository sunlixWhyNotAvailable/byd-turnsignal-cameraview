package com.byd.extend;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/** One worker queue for exterior playback and short in-cabin NAV auditions. */
final class AvasPlaybackQueue {
    enum Kind { AUTOMATIC_EXTERIOR, MANUAL_EXTERIOR, AUDITION_NAV }

    static final class Request {
        final long id;
        final Kind kind;
        final String profile;
        final String asset;
        final String session;
        final boolean manual;
        final AvasAudioDiagnostics.Context diagnostics;
        final AtomicBoolean cancelled;
        final AvasLockCycle.Reservation reservation;

        private Request(long id, Kind kind, String profile, String asset, String session,
                AvasAudioDiagnostics.Context diagnostics, AvasLockCycle.Reservation reservation) {
            this.id = id;
            this.kind = kind;
            this.profile = profile;
            this.asset = asset;
            this.session = session;
            this.manual = kind == Kind.MANUAL_EXTERIOR;
            this.diagnostics = diagnostics;
            this.reservation = reservation;
            this.cancelled = reservation == null ? new AtomicBoolean() : reservation.cancelled;
        }

        void release(String reason) {
            if (reservation != null) reservation.release(reason);
        }

        boolean audition() { return kind == Kind.AUDITION_NAV; }
        boolean automatic() { return kind == Kind.AUTOMATIC_EXTERIOR; }
    }

    private final Deque<Request> requests = new ArrayDeque<>();
    private Request active;
    private long nextId;
    private boolean closed;
    private final LongSupplier clock;
    private final int helperPid;

    AvasPlaybackQueue() { this(() -> System.nanoTime() / 1_000_000L, 0); }

    AvasPlaybackQueue(LongSupplier clock, int helperPid) {
        this.clock = clock;
        this.helperPid = helperPid;
    }

    synchronized Request enqueue(String profile, boolean manual) {
        return enqueueExterior(profile, manual);
    }

    synchronized Request enqueueExterior(String profile, boolean manual) {
        if (closed || manual && hasManual(profile)) return null;
        return addExterior(profile, manual, null);
    }

    synchronized Request enqueueAutomatic(AvasConfig.Profile profile, AvasLockCycle cycle) {
        if (closed || !profile.enabled) return null;
        if (!profile.oncePerPowerCycle) return addExterior(profile.id, false, null);
        AvasLockCycle.Reservation ticket = cycle.reserve(profile.id);
        return ticket == null ? null : addExterior(profile.id, false, ticket);
    }

    private Request addExterior(String profile, boolean manual, AvasLockCycle.Reservation reservation) {
        stopAllAuditionsLocked();
        Kind kind = manual ? Kind.MANUAL_EXTERIOR : Kind.AUTOMATIC_EXTERIOR;
        long acceptedMs = clock.getAsLong();
        long id = ++nextId;
        Request request = new Request(id, kind, profile, "", "",
                new AvasAudioDiagnostics.Context(id, profile, manual ? "manual" : "automatic",
                        helperPid, acceptedMs, clock.getAsLong()), reservation);
        requests.addLast(request);
        notifyAll();
        return request;
    }

    /** Replaces an earlier note, but is rejected while any exterior work is busy. */
    synchronized Request enqueueAudition(String profile, String asset, String session) {
        if (closed || exteriorBusy()) return null;
        stopAllAuditionsLocked();
        long acceptedMs = clock.getAsLong();
        long id = ++nextId;
        Request request = new Request(id, Kind.AUDITION_NAV, profile, asset, session,
                new AvasAudioDiagnostics.Context(id, profile, "audition", helperPid,
                        acceptedMs, clock.getAsLong()), null);
        requests.addLast(request);
        notifyAll();
        return request;
    }

    synchronized Request take() throws InterruptedException {
        while (!closed && requests.isEmpty()) wait();
        if (closed) return null;
        active = requests.removeFirst();
        return active;
    }

    synchronized void finish(Request request) {
        if (active == request) {
            active = null;
            request.release(request.cancelled.get() ? "cancelled" : "no_wav_submitted");
        }
    }

    synchronized boolean nextUsesExterior(AvasConfig config) {
        Request next = requests.peekFirst();
        if (closed || next == null || !next.automatic() || next.cancelled.get()) return false;
        AvasConfig.Profile profile = config.profile(next.profile);
        return profile.enabled && !profile.internalSpeaker;
    }

    /** Never wait, skip a request or reorder events while the previous route is held. */
    synchronized Request takeNextExterior(AvasConfig config) {
        if (active != null || !nextUsesExterior(config)) return null;
        active = requests.removeFirst();
        return active;
    }

    synchronized void stopManual(String profile) {
        requests.removeIf(request -> request.kind == Kind.MANUAL_EXTERIOR
                && request.profile.equals(profile));
        if (active != null && active.kind == Kind.MANUAL_EXTERIOR
                && active.profile.equals(profile)) active.cancelled.set(true);
    }

    synchronized void stopAudition(String session) {
        requests.removeIf(request -> request.audition() && request.session.equals(session));
        if (active != null && active.audition() && active.session.equals(session)) {
            active.cancelled.set(true);
        }
    }

    synchronized void stopAllAuditions() { stopAllAuditionsLocked(); }

    synchronized void removeAuditionsForAssets(Set<String> deleted) {
        requests.removeIf(request -> request.audition() && deleted.contains(request.asset));
        if (active != null && active.audition() && deleted.contains(active.asset)) {
            active.cancelled.set(true);
        }
    }

    synchronized void retainAutomaticProfiles(Set<String> enabled) {
        requests.removeIf(request -> {
            if (!request.automatic() || (enabled.contains(request.profile) && !request.cancelled.get())) return false;
            request.release("profile_disabled");
            return true;
        });
        if (active != null && active.automatic() && !enabled.contains(active.profile)) {
            active.cancelled.set(true);
        }
    }

    synchronized String state(String profile) {
        if (active != null && !active.cancelled.get() && active.profile.equals(profile)
                && active.kind == Kind.MANUAL_EXTERIOR) return "manual_playing";
        // The UI state also drives Stop. A queued manual audition must remain
        // cancellable even while the same profile's automatic sound is playing.
        for (Request request : requests) {
            if (request.kind == Kind.MANUAL_EXTERIOR && request.profile.equals(profile)) {
                return "manual_queued";
            }
        }
        if (active != null && !active.cancelled.get() && active.profile.equals(profile)
                && active.automatic()) return "automatic_playing";
        for (Request request : requests) {
            if (request.automatic() && !request.cancelled.get() && request.profile.equals(profile))
                return "automatic_queued";
        }
        return "idle";
    }

    synchronized String auditionState(String session) {
        if (active != null && active.audition() && !active.cancelled.get()
                && active.session.equals(session)) return "playing";
        for (Request request : requests) {
            if (request.audition() && request.session.equals(session)) return "queued";
        }
        return "idle";
    }

    synchronized int pendingCount() { return requests.size(); }

    synchronized void close() {
        closed = true;
        for (Request request : requests) request.release("queue_closed");
        requests.clear();
        if (active != null) active.cancelled.set(true);
        notifyAll();
    }

    private boolean exteriorBusy() {
        if (active != null && !active.audition()) return true;
        for (Request request : requests) if (!request.audition()) return true;
        return false;
    }

    private void stopAllAuditionsLocked() {
        requests.removeIf(Request::audition);
        if (active != null && active.audition()) active.cancelled.set(true);
    }

    private boolean hasManual(String profile) {
        if (active != null && active.kind == Kind.MANUAL_EXTERIOR
                && active.profile.equals(profile) && !active.cancelled.get()) return true;
        for (Request request : requests) {
            if (request.kind == Kind.MANUAL_EXTERIOR && request.profile.equals(profile)) return true;
        }
        return false;
    }
}
