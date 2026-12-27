package io.github.chestnumber2lab.screenrecorder;

/** Turns clock time into video time, with the paused stretches cut out. All values in microseconds. */
class Timeline {
    private long start, pausedTotal, pauseAt, resumeAt;
    private boolean paused;

    synchronized void start(long now) { start = now; resumeAt = now; }

    synchronized void pause(long now) {
        if (paused) return;
        paused = true;
        pauseAt = now;
    }

    synchronized void resume(long now) {
        if (!paused) return;
        paused = false;
        pausedTotal += now - pauseAt;
        resumeAt = now;
    }

    synchronized boolean isPaused() { return paused; }

    /** Length of the video so far. */
    synchronized long elapsed(long now) {
        return Math.max(0, (paused ? pauseAt : now) - start - pausedTotal);
    }

    /** Video time of a frame drawn at clock time t, or -1 if it belongs to a pause. */
    synchronized long map(long t) {
        if (paused && t >= pauseAt) return -1;
        if (t < resumeAt && resumeAt != start) return -1;
        return Math.max(0, t - start - pausedTotal);
    }
}
