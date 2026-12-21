package com.byd.extend;

/** One side. Only a confirmed active-to-clear transition starts the hold. */
final class BlindObjectHold {
    private boolean active;
    private long clearedAt;
    private long deadline;

    boolean update(boolean eligible, boolean valid, int raw, int seconds, long now) {
        if (!eligible || !valid || !BlindSpotWarningRuntime.isValidRaw(raw)) {
            clear();
            return false;
        }
        if (BlindSpotWarningRuntime.isActiveRaw(true, raw)) {
            active = true;
            deadline = 0;
            return true;
        }
        if (active) {
            active = false;
            clearedAt = now;
        } else if (deadline == 0) {
            return false;
        }
        deadline = clearedAt + seconds * 1000L;
        if (deadline <= now) deadline = 0;
        return deadline != 0;
    }

    long nextDeadline() { return deadline; }

    void clear() {
        active = false;
        deadline = 0;
    }
}
