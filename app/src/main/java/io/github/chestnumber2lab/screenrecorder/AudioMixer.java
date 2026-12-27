package io.github.chestnumber2lab.screenrecorder;

/**
 * Lines up one or two live sound sources with the video clock and mixes them to stereo.
 * A source that falls behind is filled with silence, so sound and picture cannot drift apart.
 */
class AudioMixer {
    static final int RATE = 44100, CHUNK = 1024;
    /** How long to wait for sound to arrive from the hardware before giving up on it. */
    static final int LATENCY = RATE * 15 / 100;
    private static final int SLACK = RATE / 10;

    /** Stereo samples from one source, waiting to be mixed. */
    static class Source {
        private final short[] ring = new short[RATE * 2 * 4]; // 4 seconds
        private int head, size; // in shorts
        private final int channels;
        private final float gain;

        Source(int channels, float gain) { this.channels = channels; this.gain = gain; }

        private void add(short[] in, int count, int maxFrames) {
            for (int i = 0; i + channels <= count; i += channels) {
                if (size >= Math.min(maxFrames * 2L, ring.length)) return;
                int at = (head + size) % ring.length;
                ring[at] = in[i];
                ring[at + 1] = in[i + channels - 1];
                size += 2;
            }
        }

        private void dropOldest(int frames) {
            int n = Math.min(size, frames * 2);
            head = (head + n) % ring.length;
            size -= n;
        }

        int frames() { return size / 2; }
    }

    private final Source[] sources;
    private long written; // frames

    AudioMixer(Source... sources) { this.sources = sources; }

    static long toFrames(long us) { return us * RATE / 1000000; }
    long writtenUs() { return written * 1000000 / RATE; }

    /**
     * Takes samples just read from a source. While paused, only sound still on its way
     * from before the pause is kept.
     */
    void add(Source s, short[] in, int count, long elapsedUs, boolean paused) {
        int due = (int) Math.max(0, Math.min(RATE * 4L, toFrames(elapsedUs) - written));
        s.add(in, count, paused ? due : Integer.MAX_VALUE);
        if (!paused && s.frames() > due + SLACK) s.dropOldest(s.frames() - due);
    }

    /** True when the next chunk should be mixed now. When ending, don't wait for late sound. */
    boolean ready(long elapsedUs, boolean ending) {
        long due = toFrames(elapsedUs) - written;
        return ending ? due > 0 : due >= CHUNK + LATENCY;
    }

    /** Mixes the next CHUNK frames of stereo into out. */
    void mix(short[] out) {
        for (int i = 0; i < CHUNK * 2; i++) {
            float sum = 0;
            for (Source s : sources)
                if (i < s.size) sum += s.ring[(s.head + i) % s.ring.length] * s.gain;
            out[i] = (short) Math.max(-32768, Math.min(32767, Math.round(sum)));
        }
        for (Source s : sources) s.dropOldest(CHUNK);
        written += CHUNK;
    }
}
