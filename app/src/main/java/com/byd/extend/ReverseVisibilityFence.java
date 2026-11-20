package com.byd.extend;

/** Rejects pending reveals as soon as the Reverse stop arrives over Binder. */
final class ReverseVisibilityFence {
    private int requestId;
    private boolean cancelled;

    synchronized void prepare(int request) {
        if (request <= 0) throw new IllegalArgumentException("invalid reverse request id");
        if (requestId == request) return;
        requestId = request;
        cancelled = false;
    }

    synchronized void cancel(int request) {
        if (requestId == request) cancelled = true;
    }

    synchronized boolean permits(int request) {
        return request > 0 && requestId == request && !cancelled;
    }
}
