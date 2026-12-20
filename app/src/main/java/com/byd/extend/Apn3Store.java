package com.byd.extend;

import org.json.JSONObject;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Registry v1. The stable lock covers every mutation, including the fresh read before a write. */
final class Apn3Store {
    // Android uses process-wide POSIX locks. No sibling thread may even close a second
    // descriptor for this inode while our transaction owns the interprocess lock.
    private static final java.util.concurrent.locks.ReentrantLock local =
            new java.util.concurrent.locks.ReentrantLock(true);
    static final String FILE = "registry.json";
    private static final int LIMIT = 1024 * 1024;
    private final Path dir, registry, lock;
    private final String boot;
    private final Trust trust;
    private volatile String lastRevision;

    interface Trust { void check(Path path, boolean directory) throws Exception; }
    interface Work<T> { T apply(JSONObject state) throws Exception; }

    Apn3Store(Path directory, String boot, Trust trust) throws Exception {
        if (boot.isEmpty()) throw new IOException("Missing kernel boot ID");
        this.boot = boot;
        this.dir = directory;
        this.trust = trust;
        registry = dir.resolve(FILE);
        lock = dir.resolve("registry.lock");
        try { Files.createDirectory(dir); }
        catch (FileAlreadyExistsException existing) { /* validate below */ }
        check(dir, true);
    }

    private void check(Path path, boolean directory) throws Exception {
        if (directory ? !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                : !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Unsafe APN3 registry path " + path);
        trust.check(path, directory);
    }

    private static FileLock take(FileChannel channel, boolean wait) throws Exception {
        long start = System.nanoTime();
        do {
            try {
                FileLock held = channel.tryLock();
                if (held != null) return held;
            } catch (OverlappingFileLockException busy) { /* same VM, independent sessions */ }
            if (!wait) throw new RegistryBusy("APN3 registry lock busy");
            Thread.sleep(10);
        } while (System.nanoTime() - start < TimeUnit.SECONDS.toNanos(3));
        throw new RegistryBusy("Timed out waiting for APN3 registry lock");
    }

    static final class RegistryBusy extends IOException {
        RegistryBusy(String message) { super(message); }
    }

    static final class RegistryReplaced extends IOException {
        RegistryReplaced(String message) { super(message); }
    }

    <T> T locked(Work<T> work) throws Exception { return locked(work, true); }

    <T> T locked(Work<T> work, boolean wait) throws Exception {
        return locked(work, wait, true);
    }

    private <T> T locked(Work<T> work, boolean wait, boolean rememberRevision) throws Exception {
        long started = System.nanoTime();
        Apn3Timing timing = Apn3Timing.current();
        try {
            if (local.isHeldByCurrentThread() || !local.tryLock(wait ? 3 : 0, TimeUnit.SECONDS))
                throw new RegistryBusy("APN3 local lock busy");
        } finally {
            if (timing != null) timing.lockWait += System.nanoTime() - started;
        }
        try { return transaction(work, timing, wait, rememberRevision); }
        finally { local.unlock(); }
    }

    private static FileLock timedLock(FileChannel file, Apn3Timing timing, boolean wait) throws Exception {
        long started = System.nanoTime();
        try { return take(file, wait); }
        finally {
            if (timing != null) timing.lockWait += System.nanoTime() - started;
        }
    }

    private <T> T transaction(Work<T> work, Apn3Timing timing, boolean wait, boolean rememberRevision) throws Exception {
        check(dir, true);
        if (!Files.notExists(lock, LinkOption.NOFOLLOW_LINKS)) check(lock, false);
        try (FileChannel file = FileChannel.open(lock, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            check(lock, false);
            try (FileLock ignored = timedLock(file, timing, wait)) {
                long acquired = System.nanoTime();
                try {
                    JSONObject state = read();
                    T result = work.apply(state);
                    if (rememberRevision) lastRevision = state.optString("revision");
                    return result;
                } finally {
                    if (timing != null) timing.unlock(acquired);
                }
            }
        }
    }

    // v1 writers replace the whole file atomically. A snapshot never grants write access.
    JSONObject snapshot() throws Exception {
        check(dir, true);
        try {
            return read();
        } catch (RegistryReplaced detached) {
            // A peer renamed its complete registry over the inode seen by lstat.
            // Recheck under the writer lock once, without consuming the observer's revision.
            try { return locked(state -> state, true, false); }
            catch (Exception failure) {
                failure.addSuppressed(detached);
                throw failure;
            }
        }
    }

    boolean changed() throws Exception {
        return !snapshot().optString("revision").equals(lastRevision);
    }

    private JSONObject read() throws Exception {
        if (!Files.notExists(registry, LinkOption.NOFOLLOW_LINKS)) {
            check(registry, false);
            if (Files.size(registry) > LIMIT) throw new IOException("Oversize APN3 registry");
            JSONObject state = new JSONObject(new String(Files.readAllBytes(registry), StandardCharsets.UTF_8));
            if (!Integer.valueOf(1).equals(state.get("version"))) throw new IOException("Unknown APN3 registry format");
            if (boot.equals(state.getString("boot"))) {
                UUID.fromString(state.getString("revision"));
                state.getJSONObject("routes");
                return state;
            }
        }
        return new JSONObject().put("version", 1).put("boot", boot).put("generation", "")
                .put("phase", "DRAINING").put("routes", new JSONObject());
    }

    void save(JSONObject state) throws Exception {
        long started = System.nanoTime();
        try { write(state); }
        finally {
            Apn3Timing timing = Apn3Timing.current();
            if (timing != null) timing.save += System.nanoTime() - started;
        }
    }

    private void write(JSONObject state) throws Exception {
        String revision = UUID.randomUUID().toString();
        byte[] bytes = state.put("revision", revision).toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > LIMIT) throw new IOException("APN3 registry exceeds size limit");
        Path temp = dir.resolve("registry.tmp");
        if (!Files.notExists(temp, LinkOption.NOFOLLOW_LINKS)) check(temp, false);
        try (FileChannel output = FileChannel.open(temp, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            check(temp, false);
            output.truncate(0);
            ByteBuffer data = ByteBuffer.wrap(bytes);
            while (data.hasRemaining()) output.write(data);
            output.force(true);
        }
        Files.move(temp, registry, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        lastRevision = revision;
    }
}
