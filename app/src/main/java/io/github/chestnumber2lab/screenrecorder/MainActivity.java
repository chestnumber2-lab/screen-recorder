package io.github.chestnumber2lab.screenrecorder;

import android.app.Activity;
import android.app.StatusBarManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.Locale;
import java.util.function.Consumer;

/** One screen: timer, record/stop button, sound choice, and pause or "play last" underneath. */
public class MainActivity extends Activity {
    private static final String[] SOUNDS = {"None", "Mic", "Phone", "Both"};
    private static final int WHITE = 0xFFF2F3F5, GREY = 0xFFB4BAC2;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final TextView[] soundButtons = new TextView[SOUNDS.length];
    private RecordButton button;
    private TextView timer, action, addTile;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            refresh();
            handler.postDelayed(this, 250);
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);

        timer = text(40, WHITE);
        root.addView(timer);

        button = new RecordButton(this);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(dp(132), dp(132));
        bp.setMargins(0, dp(32), 0, dp(32));
        root.addView(button, bp);
        button.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (RecorderService.state == RecorderService.IDLE)
                    startActivity(new Intent(MainActivity.this, CaptureActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
                else RecorderService.send(MainActivity.this, RecorderService.STOP);
            }
        });

        TextView label = text(14, GREY);
        label.setText("Sound");
        root.addView(label);
        LinearLayout row = new LinearLayout(this);
        for (int i = 0; i < SOUNDS.length; i++) {
            final int choice = i;
            TextView b = text(16, WHITE);
            b.setText(SOUNDS[i]);
            b.setMinHeight(dp(48));
            b.setMinWidth(dp(72));
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    RecorderService.prefs(MainActivity.this).edit().putInt("sound", choice).apply();
                    refresh();
                }
            });
            soundButtons[i] = b;
            row.addView(b);
        }
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-2, -2);
        rp.setMargins(0, dp(4), 0, dp(24));
        root.addView(row, rp);

        action = text(16, WHITE);
        action.setMinHeight(dp(48));
        action.setPadding(dp(24), 0, dp(24), 0);
        action.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (RecorderService.state == RecorderService.IDLE) playLast();
                else RecorderService.send(MainActivity.this, RecorderService.PAUSE);
            }
        });
        root.addView(action, new LinearLayout.LayoutParams(-2, -2));

        addTile = text(14, GREY);
        addTile.setText("Add Quick Settings button");
        addTile.setMinHeight(dp(48));
        addTile.setPadding(dp(24), 0, dp(24), 0);
        addTile.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { askForTile(); }
        });
        root.addView(addTile, new LinearLayout.LayoutParams(-2, -2));
        setContentView(root);
    }

    private static MainActivity visible;
    @Override protected void onStart() { super.onStart(); visible = this; }
    @Override protected void onStop() { if (visible == this) visible = null; super.onStop(); }

    /** Leaves the screen to whatever was open before, so the video doesn't start with this app. */
    static void stepAside() { if (visible != null) visible.moveTaskToBack(true); }

    @Override protected void onResume() { super.onResume(); handler.post(tick); }
    @Override protected void onPause() { handler.removeCallbacks(tick); super.onPause(); }

    private void refresh() {
        int state = RecorderService.state;
        boolean idle = state == RecorderService.IDLE;
        long s = RecorderService.elapsedMs() / 1000;
        if (state == RecorderService.COUNTDOWN) show(timer, "Starting");
        else show(timer, s >= 3600
                ? String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                : String.format(Locale.US, "%02d:%02d", s / 60, s % 60));
        button.setRecording(!idle);

        int chosen = RecorderService.sound(this);
        for (int i = 0; i < soundButtons.length; i++) {
            boolean on = i == chosen;
            if (soundButtons[i].isSelected() != on || soundButtons[i].getBackground() == null) {
                GradientDrawable g = new GradientDrawable();
                g.setCornerRadius(dp(24));
                g.setColor(on ? 0xFF343A42 : 0);
                soundButtons[i].setBackground(g);
                soundButtons[i].setSelected(on);
            }
            soundButtons[i].setEnabled(idle);
            soundButtons[i].setAlpha(idle || on ? 1f : 0.4f);
        }

        boolean canPause = state == RecorderService.RECORDING || state == RecorderService.PAUSED;
        boolean canPlay = idle && RecorderService.prefs(this).contains("last");
        show(action, state == RecorderService.PAUSED ? "Resume" : canPause ? "Pause" : "Play last recording");
        action.setVisibility(canPause || canPlay ? View.VISIBLE : View.INVISIBLE);
        addTile.setVisibility(Build.VERSION.SDK_INT >= 33 && idle
                && !RecorderService.prefs(this).contains("tile") ? View.VISIBLE : View.INVISIBLE);
    }

    /** Setting unchanged text would still redraw and disturb screen readers. */
    private static void show(TextView t, String s) { if (!s.contentEquals(t.getText())) t.setText(s); }

    private void askForTile() {
        if (Build.VERSION.SDK_INT < 33) return;
        getSystemService(StatusBarManager.class).requestAddTileService(
                new ComponentName(this, RecorderTile.class), getString(R.string.tile_label),
                Icon.createWithResource(this, R.drawable.ic_stat), getMainExecutor(), new Consumer<Integer>() {
                    @Override public void accept(Integer result) {
                        if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED
                                || result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED)
                            RecorderService.prefs(MainActivity.this).edit().putBoolean("tile", true).apply();
                    }
                });
    }

    private void playLast() {
        String uri = RecorderService.prefs(this).getString("last", null);
        if (uri == null) return;
        try {
            getContentResolver().openFileDescriptor(Uri.parse(uri), "r").close();
        } catch (Exception e) {
            RecorderService.prefs(this).edit().remove("last").apply();
            toast("That recording was deleted");
            return;
        }
        try {
            startActivity(RecorderService.viewIntent(Uri.parse(uri)));
        } catch (Exception e) {
            toast("No video player found");
        }
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
    private TextView text(int sp, int color) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    /** White ring with a red dot that becomes a square while recording. */
    static class RecordButton extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean recording;

        RecordButton(Context c) {
            super(c);
            setClickable(true);
            setFocusable(true);
            setContentDescription("Start recording");
        }

        void setRecording(boolean r) {
            if (r == recording) return;
            recording = r;
            setContentDescription(r ? "Stop recording" : "Start recording");
            invalidate();
        }

        @Override protected void drawableStateChanged() { super.drawableStateChanged(); invalidate(); }

        @Override protected void onDraw(Canvas c) {
            float mid = getWidth() / 2f, ring = getWidth() * 0.04f;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(ring);
            paint.setColor(WHITE);
            c.drawCircle(mid, mid, mid - ring, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(isPressed() ? 0xFFB93A3E : 0xFFE5484D);
            if (recording) {
                float h = mid * 0.42f;
                c.drawRoundRect(mid - h, mid - h, mid + h, mid + h, h / 4, h / 4, paint);
            } else {
                c.drawCircle(mid, mid, mid * 0.78f, paint);
            }
        }
    }
}
