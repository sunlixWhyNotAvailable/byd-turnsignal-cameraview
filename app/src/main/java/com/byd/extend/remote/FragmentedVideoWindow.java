package com.byd.extend.remote;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.UUID;

/** Bounded HLS window with independently addressable, timed fMP4 fragments. */
public final class FragmentedVideoWindow extends OutputStream {
    private static final int MAX_BOX = 8 * 1024 * 1024;
    private static final int MAX_SEGMENTS = 8;
    private final byte[] header = new byte[8];
    private int headerBytes, remaining;
    private String boxType;
    private ByteArrayOutputStream box;
    private final ByteArrayOutputStream init = new ByteArrayOutputStream();
    private byte[] fragment;
    private final HlsFragment hls = new HlsFragment();
    private byte[] initialization;
    private final ArrayDeque<Segment> segments = new ArrayDeque<>();
    private final ArrayDeque<Long> sampleTimesUs = new ArrayDeque<>();
    private long selectionRevision, selectionAfterUs = Long.MAX_VALUE;
    private final java.util.function.BiConsumer<Long, Long> onSelectionReady;
    private Selection selected;
    private long mirrorRevision, mirrorAfterUs = Long.MAX_VALUE;
    private long sequence;
    private boolean closed;
    private IOException writeFailure;
    private final Runnable onReady;
    private final String streamId;
    // Stable mapping from the encoded timeline to both native HLS and hls.js presentation time.
    // WebKit rounds getStartDate to seconds; an integral origin keeps the mapping aligned.
    private final long programOriginMs = System.currentTimeMillis() / 1000 * 1000;
    public FragmentedVideoWindow() { this(UUID.randomUUID().toString(), () -> {}); }
    public FragmentedVideoWindow(Runnable onReady) { this(UUID.randomUUID().toString(), onReady); }
    public FragmentedVideoWindow(String streamId, Runnable onReady) {
        this(streamId, onReady, (revision, segment) -> {});
    }
    public FragmentedVideoWindow(String streamId, Runnable onReady,
            java.util.function.BiConsumer<Long, Long> onSelectionReady) {
        this.streamId = UUID.fromString(streamId).toString();
        this.onReady = onReady;
        this.onSelectionReady = onSelectionReady;
    }
    public String getStreamId() { return streamId; }
    synchronized long selectionRevision() { return selectionRevision; }
    public String getPlaylistPath() { return "/media/" + streamId + "/live.m3u8"; }
    static boolean isPlaylistResource(String path) {
        return path.equals("/live.m3u8") || path.matches("/live-[0-9]{1,18}\\.m3u8");
    }
    public String resourcePath(String path) {
        String prefix = "/media/" + streamId;
        return path.startsWith(prefix + "/") ? path.substring(prefix.length()) : null;
    }
    public synchronized boolean isReady() { return initialization != null && !segments.isEmpty(); }

    /** Encoder input timestamps, before muxing; never infer layout from HTTP acceptance. */
    public synchronized void sample(long presentationTimeUs) { sampleTimesUs.add(presentationTimeUs); }

    public synchronized void select(long revision, long afterUs) {
        if (revision < selectionRevision) return;
        selectionRevision = revision;
        selectionAfterUs = afterUs;
        trackSelection();
    }

    public synchronized void keepSelection(long revision) {
        if (revision <= selectionRevision) return;
        selectionRevision = revision;
        if (!segments.isEmpty())
            selectionAfterUs = Math.max(selectionAfterUs, segments.getLast().firstSampleUs);
        trackSelection();
    }

    // Keep the original segment boundary even after it slides out of the playback window.
    private void trackSelection() {
        selected = null;
        long first = selectionSegment(selectionRevision);
        if (first >= 0) selectionReady(first);
    }

    private void selectionReady(long first) {
        selected = new Selection(selectionRevision, first);
        onSelectionReady.accept(selectionRevision, first);
    }

    synchronized Selection selectionFor(long revision, long segment) {
        return selected != null && selected.revision == revision && segment >= selected.first ? selected : null;
    }

    // Capture this object at request time. Late writes still belong to their original selection.
    static final class Selection {
        final long revision, first;
        private boolean attempted, sent;
        Selection(long revision, long first) { this.revision = revision; this.first = first; }
        synchronized boolean recordHttp(boolean complete) {
            if (sent || attempted && !complete) return false;
            attempted = true;
            sent = complete;
            return true;
        }
        synchronized String stage() { return sent ? "http_written" : attempted ? "http_failed" : "encoded"; }
    }

    public synchronized String selectionStage(long revision) {
        return selected != null && selected.revision == revision ? selected.stage() : "awaiting_segment";
    }

    public synchronized long selectionSegment(long revision) {
        if (revision != selectionRevision) return -1;
        for (Segment segment : segments)
            if (segment.firstSampleUs >= selectionAfterUs) return segment.id;
        return -1;
    }

    public synchronized long selectionProgramTimeMs(long revision) {
        long id = selectionSegment(revision);
        for (Segment segment : segments) if (segment.id == id) return segment.programTimeMs;
        return -1;
    }

    public synchronized void mirrorChanged(long revision, long afterUs) {
        mirrorRevision = revision;
        mirrorAfterUs = afterUs;
    }

    public synchronized long mirrorProgramTimeMs(long revision) {
        if (revision != mirrorRevision) return -1;
        for (Segment segment : segments)
            if (segment.firstSampleUs >= mirrorAfterUs) return segment.programTimeMs;
        return -1;
    }

    public synchronized String missingSegmentDiagnostic(String path) {
        String resource = resourcePath(path);
        String requested = resource != null && resource.matches("/segment/[0-9]{1,19}\\.m4s")
                ? resource.substring(9, resource.length() - 4) : "unknown";
        return "segment=" + requested + " retainedFirst=" + (segments.isEmpty() ? -1 : segments.getFirst().id)
                + " retainedLast=" + (segments.isEmpty() ? -1 : segments.getLast().id);
    }

    private static final class Segment {
        final long id;
        final double duration;
        final byte[] bytes;
        final long firstSampleUs;
        final long programTimeMs;
        Segment(long id, double duration, byte[] bytes, long firstSampleUs, long programTimeMs) {
            this.id = id; this.duration = duration; this.bytes = bytes; this.firstSampleUs = firstSampleUs;
            this.programTimeMs = programTimeMs;
        }
    }

    @Override public void write(int value) throws IOException { write(new byte[]{(byte) value}, 0, 1); }

    @Override public synchronized void write(byte[] bytes, int offset, int length) throws IOException {
        if (offset < 0 || length < 0 || offset > bytes.length - length)
            throw new IndexOutOfBoundsException();
        if (closed) throw new IOException("Video window closed");
        if (writeFailure != null) throw new IOException("Video fragment write failed", writeFailure);
        try {
            while (length > 0) {
                if (headerBytes < 8) {
                    int count = Math.min(length, 8 - headerBytes);
                    System.arraycopy(bytes, offset, header, headerBytes, count);
                    headerBytes += count; offset += count; length -= count;
                    if (headerBytes < 8) continue;
                    long size = 0;
                    for (int i = 0; i < 4; i++) size = (size << 8) | (header[i] & 255);
                    if (size < 8 || size > MAX_BOX) throw new IOException("Unsupported MP4 box size");
                    boxType = new String(header, 4, 4, StandardCharsets.US_ASCII);
                    remaining = (int) size - 8;
                    box = new ByteArrayOutputStream((int) size);
                    box.write(header);
                }
                int count = Math.min(length, remaining);
                box.write(bytes, offset, count);
                offset += count; length -= count; remaining -= count;
                if (remaining == 0) {
                    completeBox(boxType, box.toByteArray());
                    headerBytes = 0; box = null;
                }
            }
        } catch (IOException failure) {
            writeFailure = failure;
            throw failure;
        }
    }

    private void completeBox(String type, byte[] bytes) throws IOException {
        switch (type) {
            case "ftyp":
            case "moov":
                if (initialization != null || init.size() + bytes.length > 1024 * 1024)
                    throw new IOException("Invalid video initialization");
                if ("ftyp".equals(type)) bytes = HlsFragment.compatibleBrands(bytes);
                else hls.initialize(bytes);
                init.write(bytes);
                if ("moov".equals(type)) initialization = init.toByteArray();
                break;
            case "moof":
                if (initialization == null || fragment != null)
                    throw new IOException("Invalid video fragment order");
                fragment = bytes;
                break;
            case "mdat":
                if (fragment == null) throw new IOException("Video payload without fragment");
                if (fragment.length + bytes.length > MAX_BOX)
                    throw new IOException("Video fragment exceeds memory budget");
                HlsFragment.Result normalized = hls.normalize(fragment, bytes.length - 8);
                ByteArrayOutputStream output = new ByteArrayOutputStream(normalized.moof.length + bytes.length);
                output.write(normalized.moof); output.write(bytes);
                long firstSampleUs = sampleTimesUs.isEmpty() ? -1 : sampleTimesUs.getFirst();
                if (!sampleTimesUs.isEmpty() && sampleTimesUs.size() < normalized.samples)
                    throw new IOException("Missing encoded timestamps for video fragment");
                for (int i = 0; i < normalized.samples && !sampleTimesUs.isEmpty(); i++) sampleTimesUs.removeFirst();
                segments.add(new Segment(sequence++, normalized.seconds, output.toByteArray(), firstSampleUs,
                        programOriginMs + Math.round(normalized.startSeconds * 1000)));
                while (segments.size() > MAX_SEGMENTS) segments.removeFirst();
                fragment = null;
                if (selected == null && firstSampleUs >= selectionAfterUs) selectionReady(sequence - 1);
                if (sequence == 1) onReady.run();
                break;
            case "free":
            case "mfra":
            case "sidx":
                break;
            default: throw new IOException("Unexpected MP4 box: " + type);
        }
    }

    public synchronized byte[] initialization() { return initialization; }
    public synchronized byte[] segment(long id) {
        for (Segment segment : segments) if (segment.id == id) return segment.bytes;
        return null;
    }

    public synchronized String playlist() { return playlist(0); }

    public synchronized String playlist(long fromSequence) {
        if (initialization == null || segments.isEmpty() || segments.getLast().id < fromSequence) return null;
        double max = 1;
        for (Segment segment : segments) max = Math.max(max, segment.duration);
        StringBuilder out = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:")
                .append((int) Math.ceil(max)).append("\n#EXT-X-MEDIA-SEQUENCE:")
                .append(Math.max(fromSequence, segments.getFirst().id)).append("\n#EXT-X-MAP:URI=\"init.mp4\"\n");
        for (Segment segment : segments) if (segment.id >= fromSequence) out.append(String.format(Locale.ROOT,
                "#EXT-X-PROGRAM-DATE-TIME:%s\n#EXTINF:%.6f,\nsegment/%d.m4s\n",
                java.time.Instant.ofEpochMilli(segment.programTimeMs), segment.duration, segment.id));
        return out.toString();
    }

    @Override public synchronized void close() throws IOException {
        closed = true;
        // Media3 closes its stream in finally; retain the write failure it would otherwise mask.
        if (writeFailure != null) throw new IOException("Video fragment write failed", writeFailure);
        if (headerBytes != 0 || fragment != null) throw new IOException("Truncated video fragment: headerBytes="
                + headerBytes + " box=" + boxType + " remaining=" + remaining + " pendingMoof=" + (fragment != null));
    }

    public synchronized void clear() {
        segments.clear(); sampleTimesUs.clear(); initialization = null; init.reset(); fragment = null;
        box = null; headerBytes = remaining = 0; closed = true;
    }
}
