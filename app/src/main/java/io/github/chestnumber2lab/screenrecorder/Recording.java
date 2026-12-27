package io.github.chestnumber2lab.screenrecorder;

import android.annotation.SuppressLint;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Surface;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;

/**
 * The recording engine: screen to H.264, microphone and/or phone sound to AAC, both into one MP4.
 * prepare(), pause(), unpause() and end() are called on the main thread; one worker thread does the rest.
 */
class Recording extends Thread {
    /** Called once, on the main thread, after the file is closed. */
    interface Listener { void onEnded(boolean playable, String message); }

    static final int NONE = 0, MIC = 1, PHONE = 2, BOTH = 3;
    private static final String TAG = "ScreenRecorder";

    private final Timeline time = new Timeline();
    private final long maxBytes;
    private final Listener listener;

    private MediaMuxer muxer;
    private boolean muxing, wroteVideo;
    private long bytes;
    private final ArrayList<Packet> waiting = new ArrayList<Packet>();

    private MediaCodec video, audio;
    private Surface surface;
    private VirtualDisplay display;
    private int videoTrack = -1, audioTrack = -1;
    private long startedAt, clockOffset, lastVideoPts = -1, lastAudioPts = -1, lastSyncAsk;
    private boolean sawFrame, needKeyFrame, videoDone, audioDone;

    private AudioRecord mic, phone;
    private AudioMixer mixer;
    private AudioMixer.Source micSource, phoneSource;
    private final short[] readBuf = new short[8192], mixBuf = new short[AudioMixer.CHUNK * 2];

    private volatile boolean ending;
    private volatile String endMessage;

    /** An encoded frame held until the muxer knows about every track. */
    private static class Packet { boolean isVideo; ByteBuffer data; MediaCodec.BufferInfo info; }

    Recording(long maxBytes, Listener listener) {
        super("recording");
        this.maxBytes = maxBytes;
        this.listener = listener;
    }

    static long nowUs() { return System.nanoTime() / 1000; }

    /** Sets everything up and starts. If it throws, nothing is left running. */
    void begin(MediaProjection projection, FileDescriptor file, DisplayMetrics screen, int sound)
            throws IOException {
        try {
            muxer = new MediaMuxer(file, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int[] size;
            try {
                size = openVideo(screen, 1080, 8000000);
            } catch (Exception e) {
                Log.w(TAG, "1080p refused, trying 720p", e);
                if (video != null) video.release();
                size = openVideo(screen, 720, 5000000);
            }
            if (sound != NONE) openAudio(projection, sound);
            video.start();
            if (audio != null) audio.start();
            if (mic != null) mic.startRecording();
            if (phone != null) phone.startRecording();
            if (mic != null && mic.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                throw new IOException("Microphone busy");
            startedAt = nowUs();
            time.start(startedAt);
            Log.i(TAG, "clock start"); // test/device.py checks video lengths against these lines
            display = projection.createVirtualDisplay(TAG, size[0], size[1], screen.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null);
        } catch (IOException e) {
            release();
            throw e;
        } catch (RuntimeException e) {
            release();
            throw e;
        }
        start();
    }

    private int[] openVideo(DisplayMetrics m, int maxShortSide, int bitRate) throws IOException {
        float scale = Math.min(1f, maxShortSide / (float) Math.min(m.widthPixels, m.heightPixels));
        int w = Math.round(m.widthPixels * scale) / 2 * 2, h = Math.round(m.heightPixels * scale) / 2 * 2;
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitRate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        // A still screen sends no new frames; repeat the last one so the video keeps moving.
        f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100000);
        video = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        video.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        surface = video.createInputSurface();
        return new int[] {w, h};
    }

    @SuppressLint("MissingPermission") // CaptureActivity asks before choosing a sound source
    private void openAudio(MediaProjection projection, int sound) throws IOException {
        int bufferBytes = AudioMixer.RATE * 4; // one second of stereo
        if (sound == PHONE || sound == BOTH) {
            phone = new AudioRecord.Builder()
                    .setAudioPlaybackCaptureConfig(new AudioPlaybackCaptureConfiguration.Builder(projection)
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME)
                            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build())
                    .setAudioFormat(format(AudioFormat.CHANNEL_IN_STEREO))
                    .setBufferSizeInBytes(bufferBytes).build();
            phoneSource = new AudioMixer.Source(2, 1f);
        }
        if (sound == MIC || sound == BOTH) {
            // VOICE_COMMUNICATION cancels the echo of the phone's own speaker.
            mic = new AudioRecord.Builder()
                    .setAudioSource(sound == BOTH ? MediaRecorder.AudioSource.VOICE_COMMUNICATION
                            : MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(format(AudioFormat.CHANNEL_IN_MONO))
                    .setBufferSizeInBytes(bufferBytes).build();
            micSource = new AudioMixer.Source(1, sound == BOTH ? 1.4f : 1f);
        }
        mixer = sound == BOTH ? new AudioMixer(phoneSource, micSource)
                : new AudioMixer(sound == MIC ? micSource : phoneSource);

        MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AudioMixer.RATE, 2);
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        f.setInteger(MediaFormat.KEY_BIT_RATE, 160000);
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
        audio = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        audio.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
    }

    private static AudioFormat format(int channels) {
        return new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(AudioMixer.RATE).setChannelMask(channels).build();
    }

    long elapsedMs() { return time.elapsed(nowUs()) / 1000; }

    synchronized void pause() {
        if (ending) return;
        time.pause(nowUs());
        Log.i(TAG, "clock hold");
        display.setSurface(null);
    }

    synchronized void unpause() {
        if (ending) return;
        time.resume(nowUs());
        Log.i(TAG, "clock go");
        askForKeyFrame(); // so the picture restarts at once
        // Reattaching makes Android redraw the screen, so there is a frame even if nothing moves.
        display.setSurface(surface);
    }

    /**
     * Android 13 and 14 sometimes don't start mirroring the screen until some window changes.
     * If no picture has come, detach and reattach the surface, which makes them start.
     */
    private synchronized void nudge() {
        if (ending || time.isPaused()) return;
        Log.w(TAG, "no picture yet, restarting the display");
        display.setSurface(null);
        display.setSurface(surface);
    }

    void end(String message) {
        if (ending) return;
        endMessage = message;
        time.pause(nowUs());
        Log.i(TAG, "clock end");
        ending = true;
    }

    @Override public void run() {
        boolean failed = false;
        try {
            int n = 0;
            long nudgeAt = startedAt + 500000;
            while (!ending) {
                pump(false);
                if (!sawFrame && nowUs() > nudgeAt) {
                    nudge();
                    nudgeAt = nowUs() + 700000;
                }
                if (bytes > maxBytes || (++n % 200 == 0 && RecorderService.freeSpace() < RecorderService.KEEP_FREE / 2))
                    end("Size or storage limit reached. Recording saved.");
                sleep(8);
            }
            finishStreams();
        } catch (Exception e) {
            Log.e(TAG, "recording", e);
            failed = true;
        }
        boolean playable = false;
        if (muxing) {
            try {
                muxer.stop(); // also rescues what was recorded before an error
                playable = wroteVideo;
            } catch (RuntimeException e) {
                Log.e(TAG, "closing file", e);
            }
        }
        release();
        final boolean ok = playable;
        final String message = failed ? (ok ? "Stopped by an error. Saved up to that point." : "Recording failed")
                : endMessage;
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() { listener.onEnded(ok, message); }
        });
    }

    /** One round of work: collect sound, encode it, write out whatever the encoders have finished. */
    private void pump(boolean flushAudio) {
        if (audio != null) {
            long elapsed = time.elapsed(nowUs());
            read(phone, phoneSource, elapsed);
            read(mic, micSource, elapsed);
            while (mixer.ready(elapsed, flushAudio)) {
                int i = audio.dequeueInputBuffer(0);
                if (i < 0) break;
                long pts = mixer.writtenUs();
                mixer.mix(mixBuf);
                ByteBuffer b = audio.getInputBuffer(i);
                b.clear();
                b.order(ByteOrder.nativeOrder()).asShortBuffer().put(mixBuf);
                audio.queueInputBuffer(i, 0, mixBuf.length * 2, pts, 0);
            }
            drain(audio, false);
        }
        drain(video, true);
    }

    private void read(AudioRecord from, AudioMixer.Source to, long elapsed) {
        if (from == null) return;
        int n;
        // An error (n < 0) means the source went away; the mixer fills in silence.
        while ((n = from.read(readBuf, 0, readBuf.length, AudioRecord.READ_NON_BLOCKING)) > 0)
            mixer.add(to, readBuf, n, elapsed, time.isPaused());
    }

    private void finishStreams() throws InterruptedException {
        // Let sound that is still on its way arrive.
        long until = nowUs() + (audio == null ? 0 : 150000);
        while (nowUs() < until) { pump(false); sleep(8); }

        long end = time.elapsed(nowUs());
        video.signalEndOfInputStream();
        boolean audioEosSent = audio == null;
        until = nowUs() + 3000000;
        while (nowUs() < until && !(videoDone && (audio == null || audioDone))) {
            pump(true);
            if (!audioEosSent && !mixer.ready(end, true)) {
                int i = audio.dequeueInputBuffer(0);
                if (i >= 0) {
                    audio.queueInputBuffer(i, 0, 0, mixer.writtenUs(), MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    audioEosSent = true;
                }
            }
            sleep(4);
        }
        if (!muxing && videoTrack >= 0) startMuxer(); // sound never produced anything: keep the picture
        if (wroteVideo && end > lastVideoPts) {
            // An empty last sample tells players how long to hold the final frame.
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            info.set(0, 0, end, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            try {
                muxer.writeSampleData(videoTrack, ByteBuffer.allocateDirect(1), info);
            } catch (RuntimeException e) { Log.w(TAG, "end mark", e); }
        }
    }

    private void drain(MediaCodec codec, boolean isVideo) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (!(isVideo ? videoDone : audioDone)) {
            int i = codec.dequeueOutputBuffer(info, 0);
            if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return;
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (muxing) continue;
                int track = muxer.addTrack(codec.getOutputFormat());
                if (isVideo) videoTrack = track; else audioTrack = track;
                if (videoTrack >= 0 && (audio == null || audioTrack >= 0)) startMuxer();
                continue;
            }
            if (i < 0) continue;
            boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
            boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            if (!config && info.size > 0 && place(info, isVideo)) {
                info.flags &= ~MediaCodec.BUFFER_FLAG_END_OF_STREAM;
                ByteBuffer data = codec.getOutputBuffer(i);
                data.position(info.offset).limit(info.offset + info.size);
                write(isVideo, data, info);
            }
            codec.releaseOutputBuffer(i, false);
            if (eos) { if (isVideo) videoDone = true; else audioDone = true; }
        }
    }

    /** Gives a frame its time in the finished video. False means leave it out. */
    private boolean place(MediaCodec.BufferInfo info, boolean isVideo) {
        if (!isVideo) {
            info.presentationTimeUs = lastAudioPts = Math.max(info.presentationTimeUs, lastAudioPts + 1);
            return true;
        }
        if (!sawFrame) {
            sawFrame = true;
            // Frames should carry this clock's time; correct for phones that use another one.
            // A right time lies between the start and now, however slowly the encoder got going.
            long now = nowUs(), stamp = info.presentationTimeUs;
            Log.i(TAG, "first frame drawn at " + (stamp - startedAt) / 1000 + " ms, encoded at "
                    + (now - startedAt) / 1000 + " ms");
            if (stamp < startedAt - 1000000 || stamp > now + 1000000) {
                clockOffset = now - stamp;
                Log.w(TAG, "frame clock differs by " + clockOffset);
            }
        }
        long t = time.map(info.presentationTimeUs + clockOffset);
        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        if (t < 0) {
            needKeyFrame = true; // later frames may build on this missing one
            return false;
        }
        if (needKeyFrame && !key) {
            if (nowUs() - lastSyncAsk > 200000) {
                lastSyncAsk = nowUs();
                askForKeyFrame();
            }
            return false;
        }
        needKeyFrame = false;
        if (lastVideoPts < 0) t = 0; // the encoder's first frame can come late: show it from the start
        info.presentationTimeUs = lastVideoPts = Math.max(t, lastVideoPts + 1);
        return true;
    }

    private void askForKeyFrame() {
        Bundle b = new Bundle();
        b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
        try {
            video.setParameters(b);
        } catch (IllegalStateException e) { Log.w(TAG, "encoder already closed", e); }
    }

    private void startMuxer() {
        muxer.start();
        muxing = true;
        for (Packet p : waiting) write(p.isVideo, p.data, p.info);
        waiting.clear();
    }

    private void write(boolean isVideo, ByteBuffer data, MediaCodec.BufferInfo info) {
        if (!muxing) {
            Packet p = new Packet();
            p.isVideo = isVideo;
            p.data = ByteBuffer.allocateDirect(info.size);
            p.data.put(data).flip();
            p.info = new MediaCodec.BufferInfo();
            p.info.set(0, info.size, info.presentationTimeUs, info.flags);
            waiting.add(p);
            return;
        }
        int track = isVideo ? videoTrack : audioTrack;
        if (track < 0) return;
        muxer.writeSampleData(track, data, info);
        bytes += info.size;
        if (isVideo) wroteVideo = true;
    }

    private void release() {
        if (display != null) display.release();
        close(mic);
        close(phone);
        if (video != null) video.release();
        if (audio != null) audio.release();
        if (surface != null) surface.release();
        if (muxer != null) {
            try { muxer.release(); } catch (RuntimeException e) { Log.w(TAG, "muxer", e); }
        }
    }

    private static void close(AudioRecord r) {
        if (r == null) return;
        try { r.stop(); } catch (RuntimeException e) { Log.w(TAG, "audio stop", e); }
        r.release();
    }
}
