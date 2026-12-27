package test.tone;

import android.app.Activity;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Bundle;
import android.widget.TextView;

/** Test helper: plays a steady 1 kHz tone and shows a running counter. */
public class ToneActivity extends Activity {
    private volatile boolean on = true;
    private int n;
    private long last;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        final TextView t = new TextView(this);
        t.setTextSize(90);
        setContentView(t);
        t.post(new Runnable() {
            @Override public void run() {
                if (!on) return;
                long now = android.os.SystemClock.uptimeMillis();
                // Lets the test tell a stalled emulator from a stalled recorder.
                if (last > 0 && now - last > 700) android.util.Log.i("Tone", "stall " + (now - last));
                last = now;
                t.setText(String.valueOf(n++));
                t.setBackgroundColor(Color.HSVToColor(new float[] {n * 7 % 360, 0.6f, 0.8f}));
                t.postDelayed(this, 50);
            }
        });
        new Thread() {
            @Override public void run() {
                AudioTrack a = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA).build())
                        .setAudioFormat(new AudioFormat.Builder().setSampleRate(44100)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()).build();
                a.play();
                short[] s = new short[4410]; // 100 ms = 100 whole cycles
                for (int i = 0; i < s.length; i++) s[i] = (short) (12000 * Math.sin(2 * Math.PI * 1000 * i / 44100));
                while (on) a.write(s, 0, s.length);
                a.release();
            }
        }.start();
    }

    @Override protected void onDestroy() { on = false; super.onDestroy(); }
}
