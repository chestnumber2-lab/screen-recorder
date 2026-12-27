package io.github.chestnumber2lab.screenrecorder;

/** Desktop checks of the pause and sound-sync arithmetic. Run by test/unit.sh. */
public class ClockTest {
    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    public static void main(String[] a) {
        Timeline t = new Timeline();
        long s = 5000000;
        t.start(s);
        check(t.map(s - 10) == 0, "frame just before start");
        check(t.map(s + 1000000) == 1000000, "plain");
        t.pause(s + 2000000);
        check(t.map(s + 1900000) == 1900000, "late frame from before the pause");
        check(t.map(s + 2500000) == -1, "frame in pause");
        check(t.elapsed(s + 9000000) == 2000000, "clock stands still");
        t.resume(s + 5000000);
        check(t.map(s + 4900000) == -1, "late frame from the pause");
        check(t.map(s + 5100000) == 2100000, "after resume");
        t.pause(s + 6000000); t.resume(s + 7000000);
        check(t.elapsed(s + 8000000) == 4000000, "two pauses");

        // 60 s: a source 40 ms late whose clock runs 0.05% fast, a pause at 20-25 s, a 1 s stall at 40 s.
        Timeline tl = new Timeline(); tl.start(0);
        AudioMixer.Source src = new AudioMixer.Source(1, 1f);
        AudioMixer mix = new AudioMixer(src);
        short[] out = new short[AudioMixer.CHUNK * 2];
        long sent = 0, chunks = 0, silent = 0; double worst = 0;
        for (long now = 0; now < 60000000; now += 8000) {
            if (now == 20000000) tl.pause(now);
            if (now == 25000000) tl.resume(now);
            if (now > 40000000 && now < 41000000) continue;
            long el = tl.elapsed(now);
            long have = Math.max(0, (long) ((now - 40000) * 1.0005 * 44100 / 1e6));
            while (sent < have) {
                int n = (int) Math.min(4000, have - sent);
                short[] in = new short[n];
                // each sample says when it was captured, in 10 ms steps
                for (int i = 0; i < n; i++) in[i] = (short) (1 + (sent + i) / 441);
                mix.add(src, in, n, el, tl.isPaused());
                sent += n;
            }
            while (mix.ready(el, false)) {
                double at = mix.writtenUs() / 1e6;
                mix.mix(out); chunks++;
                if (out[0] == 0) { silent++; continue; }
                double captured = (out[0] - 1) / 100.0, want = at < 20 ? at : at + 5;
                if (Math.abs(at - 20) > 0.3) worst = Math.max(worst, Math.abs(captured - want));
            }
        }
        double len = chunks * 1024 / 44100.0;
        System.out.printf("length %.2f s, worst sync error %.0f ms, silent chunks %d%n", len, worst * 1000, silent);
        check(Math.abs(len - 54.8) < 0.1, "length");
        check(worst < 0.13, "sync");
        check(silent < 8, "gaps");
        System.out.println("ok");
    }
}
