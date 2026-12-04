package com.byd.extend;

import java.io.Closeable;
import java.io.IOException;

/** A cancellation handle belongs to one command, never to the next borrower of its socket. */
final class AdbCommandScope implements LocalAdbClient.OperationCancellation, AutoCloseable {
    private final LocalAdbClient.OperationCancellation owner;
    private Closeable connection;
    private boolean released, cancelled;
    private IOException closeFailure;
    private final Closeable handle = this::cancel;

    AdbCommandScope(LocalAdbClient.OperationCancellation owner) { this.owner = owner; }

    @Override public synchronized boolean isCancellationRequested() {
        return cancelled || owner != null && owner.isCancellationRequested();
    }

    @Override public void registerActiveConnection(Closeable value) {
        synchronized (this) {
            if (released || cancelled) {
                closeConnection(value);
                return;
            }
            connection = value;
        }
        if (owner != null) owner.registerActiveConnection(handle);
        if (isCancellationRequested()) cancel();
    }

    @Override public void clearActiveConnection(Closeable value) {
        synchronized (this) {
            if (connection != value) return;
            connection = null;
        }
        if (owner != null) owner.clearActiveConnection(handle);
    }

    private synchronized void cancel() {
        if (released) return;
        cancelled = true;
        closeConnection(connection);
    }

    @Override public void close() {
        synchronized (this) {
            released = true;
            connection = null;
        }
        if (owner != null) owner.clearActiveConnection(handle);
    }

    synchronized IOException closeFailure() { return closeFailure; }

    private void closeConnection(Closeable value) {
        if (value == null) return;
        try { value.close(); }
        catch (IOException error) {
            if (closeFailure == null) closeFailure = error;
            else if (closeFailure != error) closeFailure.addSuppressed(error);
        }
    }
}
