package io.github.chestnumber2lab.screenrecorder;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import java.util.ArrayList;

/** Invisible step shared by the app and the Quick Settings tile: permissions, screen access, start. */
public class CaptureActivity extends Activity {
    private static final int REQ_PERMISSIONS = 1, REQ_CAPTURE = 2;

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
        // Give the service a moment to enter the foreground before leaving;
        // Android only allows background microphone use if it started from a visible app.
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                moveTaskToBack(true);
                finish();
            }
        }, 300);
    }

    private boolean granted(String p) { return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }
}
