package io.github.chestnumber2lab.screenrecorder;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.hardware.display.DisplayManager;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.service.quicksettings.TileService;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.widget.Toast;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Owns one recording from countdown to saved file. Runs on the main thread. */
public class RecorderService extends Service {
    static final String START = "start", STOP = "stop", PAUSE = "pause";
    static final int IDLE = 0, COUNTDOWN = 1, RECORDING = 2, PAUSED = 3, SAVING = 4;
    static final long KEEP_FREE = 200L * 1024 * 1024;
    /** Older players and Android's MP4 writer have trouble past 4 GB. */
    private static final long MAX_BYTES = 3900L * 1024 * 1024;
    private static final int COUNT_FROM = 3;
    private static final String TAG = "ScreenRecorder", CHANNEL = "rec", FOLDER = "Screen Recorder";
    private static final int ID_REC = 1, ID_SAVED = 2;

    static volatile int state = IDLE;
    private static volatile Recording recording;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private MediaProjection projection;
    private ParcelFileDescriptor file;
    private Uri uri;
    private int sound, count;
    private Toast countToast;

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("app", MODE_PRIVATE); }

    /** The chosen sound source. Version 1.0 stored only a microphone switch. */
    static int sound(Context c) {
        SharedPreferences p = prefs(c);
        return p.getInt("sound", p.getBoolean("mic", true) ? Recording.MIC : Recording.NONE);
    }

    static long elapsedMs() {
        Recording r = recording;
        return r == null ? 0 : r.elapsedMs();
    }

    static long freeSpace() { return Environment.getExternalStorageDirectory().getUsableSpace(); }

    static void send(Context c, String action) {
        c.startService(new Intent(c, RecorderService.class).setAction(action));
    }

    static Intent viewIntent(Uri u) {
        return new Intent(Intent.ACTION_VIEW).setDataAndType(u, "video/mp4")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    private final MediaProjection.Callback onProjectionEnd = new MediaProjection.Callback() {
        // The system ended it: status bar chip, screen lock, or another app started casting.
        @Override public void onStop() { stop(null); }
    };

    private final Runnable countdown = new Runnable() {
        @Override public void run() {
            if (countToast != null) countToast.cancel();
            if (count == 0) {
                countToast = null;
                handler.postDelayed(begin, 500); // let the last number fade so it isn't in the video
                return;
            }
            countToast = Toast.makeText(RecorderService.this, "Recording in " + count, Toast.LENGTH_SHORT);
            countToast.show();
            count--;
            handler.postDelayed(this, 900);
        }
    };

    private final Runnable begin = new Runnable() {
        @Override public void run() { beginRecording(); }
    };

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        String action = intent == null ? null : intent.getAction();
        if (START.equals(action) && state == IDLE) start(intent);
        else if (STOP.equals(action)) stop(null);
        else if (PAUSE.equals(action)) togglePause();
        if (state == IDLE) stopSelf();
        return START_NOT_STICKY;
    }

    private void start(Intent intent) {
        setState(COUNTDOWN);
        sound = intent.getIntExtra("sound", Recording.NONE);
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            nm.createNotificationChannel(
                    new NotificationChannel(CHANNEL, "Recording", NotificationManager.IMPORTANCE_LOW));
            nm.cancel(ID_SAVED);
            int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            if (sound != Recording.NONE && Build.VERSION.SDK_INT >= 30)
                type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            startForeground(ID_REC, recordingNotification(), type);

            Intent data = intent.getParcelableExtra("data");
            projection = getSystemService(MediaProjectionManager.class)
                    .getMediaProjection(Activity.RESULT_OK, data);
            projection.registerCallback(onProjectionEnd, handler);
        } catch (Exception e) {
            Log.e(TAG, "start", e);
            complete(false, "Could not start recording");
            return;
        }
        count = COUNT_FROM;
        handler.postDelayed(countdown, 400); // after the permission dialog has slid away
    }

    private void beginRecording() {
        long free = freeSpace();
        if (free < KEEP_FREE + 50L * 1024 * 1024) {
            complete(false, "Not enough free storage to record");
            return;
        }
        try {
            createFile();
            DisplayMetrics m = new DisplayMetrics();
            getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m);
            Recording r = new Recording(Math.min(MAX_BYTES, free - KEEP_FREE), new Recording.Listener() {
                @Override public void onEnded(boolean playable, String message) { complete(playable, message); }
            });
            r.begin(projection, file.getFileDescriptor(), m, sound);
            recording = r;
            setState(RECORDING);
            notifyRecording();
        } catch (Exception e) {
            Log.e(TAG, "beginRecording", e);
            complete(false, sound == Recording.MIC || sound == Recording.BOTH
                    ? "Could not record. Is another app using the microphone?" : "Could not start recording");
        }
    }

    private void togglePause() {
        if (state == RECORDING) {
            recording.pause();
            setState(PAUSED);
        } else if (state == PAUSED) {
            recording.unpause();
            setState(RECORDING);
        } else return;
        notifyRecording();
    }

    private void stop(String message) {
        if (state == COUNTDOWN) complete(false, "Recording cancelled");
        else if (state == RECORDING || state == PAUSED) {
            setState(SAVING);
            recording.end(message); // calls complete() when the file is closed
        }
    }

    /** Last step in every case: publishes or removes the file and ends the service. */
    private void complete(boolean playable, String message) {
        if (state == IDLE) return;
        handler.removeCallbacksAndMessages(null);
        if (countToast != null) { countToast.cancel(); countToast = null; }
        recording = null;
        if (projection != null) {
            projection.unregisterCallback(onProjectionEnd);
            projection.stop();
            projection = null;
        }
        if (file != null) {
            try { file.close(); } catch (IOException e) { Log.w(TAG, "close", e); }
            file = null;
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        if (uri != null) {
            if (playable) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Video.Media.IS_PENDING, 0);
                getContentResolver().update(uri, v, null, null);
                prefs(this).edit().putString("last", uri.toString()).apply();
                savedNotification();
                if (message == null) message = "Saved to Movies/" + FOLDER;
            } else {
                getContentResolver().delete(uri, null, null);
                if (message == null) message = "Too short, nothing saved";
            }
            uri = null;
        }
        setState(IDLE);
        if (message != null) Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        stopSelf();
    }

    private void setState(int s) {
        state = s;
        Log.i(TAG, "state " + s); // test/device.py reads these to check video lengths
        try {
            TileService.requestListeningState(this, new ComponentName(this, RecorderTile.class));
        } catch (RuntimeException e) { Log.w(TAG, "tile", e); }
    }

    private void createFile() throws IOException {
        String name = "Screen_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4";
        ContentValues v = new ContentValues();
        v.put(MediaStore.Video.Media.DISPLAY_NAME, name);
        v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        v.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/" + FOLDER);
        v.put(MediaStore.Video.Media.IS_PENDING, 1);
        uri = getContentResolver().insert(
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
        if (uri == null) throw new IOException("MediaStore insert failed");
        file = getContentResolver().openFileDescriptor(uri, "rw");
    }

    private void notifyRecording() {
        getSystemService(NotificationManager.class).notify(ID_REC, recordingNotification());
    }

    private Notification.Action button(int code, String label, String action) {
        PendingIntent p = PendingIntent.getService(this, code,
                new Intent(this, RecorderService.class).setAction(action), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stat), label, p).build();
    }

    private Notification recordingNotification() {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(state == PAUSED ? "Recording paused"
                        : state == COUNTDOWN ? "Starting recording" : "Recording screen")
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setColor(0xFFE5484D);
        if (state != COUNTDOWN) b.addAction(button(4, state == PAUSED ? "Resume" : "Pause", PAUSE));
        b.addAction(button(1, state == COUNTDOWN ? "Cancel" : "Stop", STOP));
        if (state == RECORDING)
            b.setUsesChronometer(true).setShowWhen(true).setWhen(System.currentTimeMillis() - elapsedMs());
        if (Build.VERSION.SDK_INT >= 31)
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return b.build();
    }

    private void savedNotification() {
        PendingIntent view = PendingIntent.getActivity(this, 2, viewIntent(uri),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        getSystemService(NotificationManager.class).notify(ID_SAVED, new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Recording saved")
                .setContentText("Tap to play")
                .setContentIntent(view)
                .setAutoCancel(true)
                .build());
    }
}
