package io.github.chestnumber2lab.screenrecorder;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;

/** Shared by the app and the Quick Settings tile: permissions, screen access, then the 3-2-1. */
public class CaptureActivity extends Activity {
    private static final int REQ_PERMISSIONS = 1, REQ_CAPTURE = 2;

    private boolean started;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) return; // a dialog is already open
        if (RecorderService.state != RecorderService.IDLE) { finish(); return; }
        ArrayList<String> ask = new ArrayList<String>();
        // Android asks for the microphone permission even to record the phone's own sound.
        if (RecorderService.sound(this) != Recording.NONE && !granted(Manifest.permission.RECORD_AUDIO))
            ask.add(Manifest.permission.RECORD_AUDIO);
        // Asked once only: recording works without it, but the notification buttons need it.
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)
                && !RecorderService.prefs(this).getBoolean("askedNotif", false)) {
            ask.add(Manifest.permission.POST_NOTIFICATIONS);
            RecorderService.prefs(this).edit().putBoolean("askedNotif", true).apply();
        }
        if (ask.isEmpty()) askCapture();
        else requestPermissions(ask.toArray(new String[0]), REQ_PERMISSIONS);
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        if (names.length == 0) { finish(); return; }
        askCapture();
    }

    private void askCapture() {
        MediaProjectionManager m = getSystemService(MediaProjectionManager.class);
        // On Android 14+, ask for the whole screen rather than a single app.
        startActivityForResult(Build.VERSION.SDK_INT >= 34
                ? m.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                : m.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        if (result != RESULT_OK || data == null) { finish(); return; }
        int sound = RecorderService.sound(this);
        if (sound != Recording.NONE && !granted(Manifest.permission.RECORD_AUDIO)) {
            sound = Recording.NONE;
            Toast.makeText(this, "No microphone permission, so this video has no sound", Toast.LENGTH_LONG).show();
        }
        startForegroundService(new Intent(this, RecorderService.class)
                .setAction(RecorderService.START).putExtra("data", data).putExtra("sound", sound));
        MainActivity.stepAside();
        showCountdown();
    }

    /**
     * A small window with the number, over whatever app is behind. Touches outside it go to that app.
     * Staying visible here also lets the service start the microphone, which Android requires.
     */
    private void showCountdown() {
        final float dp = getResources().getDisplayMetrics().density;
        final TextView number = new TextView(this);
        number.setTextSize(64);
        number.setTextColor(0xFFF2F3F5);
        number.setGravity(Gravity.CENTER);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(0xE615181C);
        number.setBackground(circle);
        number.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { RecorderService.send(CaptureActivity.this, RecorderService.STOP); }
        });
        setContentView(number);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        getWindow().setGravity(Gravity.CENTER);
        getWindow().setLayout((int) (132 * dp), (int) (132 * dp));

        final Handler h = new Handler(Looper.getMainLooper());
        final long giveUp = SystemClock.elapsedRealtime() + 2000;
        h.post(new Runnable() {
            @Override public void run() {
                boolean waiting = RecorderService.state == RecorderService.IDLE
                        && !started && SystemClock.elapsedRealtime() < giveUp;
                boolean counting = RecorderService.state == RecorderService.COUNTDOWN && RecorderService.count > 0;
                started |= counting;
                if (!waiting && !counting) { finish(); return; }
                String s = counting ? String.valueOf(RecorderService.count) : "";
                if (!s.contentEquals(number.getText())) number.setText(s);
                h.postDelayed(this, 50);
            }
        });
    }

    private boolean granted(String p) { return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }
}
