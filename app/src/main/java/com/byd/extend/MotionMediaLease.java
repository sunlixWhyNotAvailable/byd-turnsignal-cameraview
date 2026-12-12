package com.byd.extend;

import android.content.Context;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Cross-process active-writer marker used to distinguish a live segment from crash recovery. */
final class MotionMediaLease implements Closeable {
    static final class Busy extends IOException {
        Busy() { super("Motion segment is already active"); }
    }

    // On POSIX, closing a second descriptor for the lock file can release our own process lock.
    private static final java.util.Set<File> LOCAL = new java.util.HashSet<>();
    private boolean closed;
    private final File path;
    private final RandomAccessFile file;
    private final FileChannel channel;
    private final FileLock lock;

    private MotionMediaLease(File path, RandomAccessFile file, FileChannel channel, FileLock lock) {
        this.path = path;
        this.file = file;
        this.channel = channel;
        this.lock = lock;
    }

    static MotionMediaLease acquire(Context context, String uri) throws IOException {
        return acquire(new File(context.getFilesDir(), "motion/leases"), uri);
    }

    static synchronized MotionMediaLease acquire(File leaseDirectory, String uri) throws IOException {
        File path = lockPath(leaseDirectory, uri);
        if (LOCAL.contains(path)) throw new Busy();
        File parent = path.getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()))
            throw new IOException("Cannot create Motion recording lease directory");
        RandomAccessFile file = new RandomAccessFile(path, "rw");
        FileChannel channel = file.getChannel();
        try {
            FileLock lock = channel.tryLock();
            if (lock == null) throw new Busy();
            LOCAL.add(path);
            return new MotionMediaLease(path, file, channel, lock);
        } catch (OverlappingFileLockException active) {
            try { channel.close(); } catch (IOException ignored) { }
            try { file.close(); } catch (IOException ignored) { }
            throw new IOException("Motion segment is already active", active);
        } catch (IOException failure) {
            try { channel.close(); } catch (IOException ignored) { }
            try { file.close(); } catch (IOException ignored) { }
            throw failure;
        }
    }

    static boolean isHeld(Context context, String uri) {
        return isHeld(new File(context.getFilesDir(), "motion/leases"), uri);
    }

    static synchronized boolean isHeld(File leaseDirectory, String uri) {
        File path = lockPath(leaseDirectory, uri);
        if (LOCAL.contains(path)) return true;
        if (!path.exists()) return false;
        try (RandomAccessFile file = new RandomAccessFile(path, "rw"); FileChannel channel = file.getChannel()) {
            try {
                FileLock probe = channel.tryLock();
                if (probe == null) return true;
                probe.release();
                return false;
            } catch (OverlappingFileLockException active) {
                return true;
            }
        } catch (IOException unavailable) {
            // A lease that cannot be checked is not considered safe to recover or publish.
            return true;
        }
    }

    private static File lockPath(File leaseDirectory, String uri) {
        String hash;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(uri.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder value = new StringBuilder(digest.length * 2);
            for (byte item : digest) value.append(String.format(java.util.Locale.ROOT, "%02x", item & 0xff));
            hash = value.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        return new File(leaseDirectory, hash + ".lock");
    }

    @Override public void close() throws IOException {
        synchronized (MotionMediaLease.class) {
            if (closed) return;
            closed = true;
            LOCAL.remove(path);
            try { lock.release(); }
            finally {
                try { channel.close(); }
                finally { file.close(); }
            }
        }
    }
}
