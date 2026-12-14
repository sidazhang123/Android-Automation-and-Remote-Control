package dev.lowlatency.remote.control;

/** An accepted discrete input can trigger at most one mirror rebuild. */
final class InputFrameWatch {
    private long inputAt = -1, expectedSource, due;
    private boolean sawRefresh;

    void input(long now, long source) {
        inputAt = now;
        expectedSource = source;
        due = now + 900;
        sawRefresh = false;
    }

    boolean afterRefresh(long now, long source) {
        if (inputAt < 0 || sawRefresh || now - inputAt > 8000) return false;
        sawRefresh = true;
        // If an animation progressed shortly after the input but then stalled,
        // sample again after the receiver's first recovery request.
        if (expectedSource != source) due = now + 900;
        expectedSource = source;
        return true;
    }

    long remaining(long now, long lastRebind) {
        return Math.max(due, lastRebind + 4000) - now;
    }

    boolean waitingForSource(long current) { return inputAt >= 0 && expectedSource == current; }
    void clear() { inputAt = -1; }
}
