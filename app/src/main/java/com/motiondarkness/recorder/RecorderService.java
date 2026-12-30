package com.motiondarkness.recorder;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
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
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.WindowManager;
import android.widget.TextView;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Foreground service perekam layar.
 *
 * Jalur video: MediaProjection -> VirtualDisplay -> permukaan encoder
 * H.264 hardware (tidak ada frame disalin di CPU).
 * Jalur audio: suara internal game (AudioPlaybackCapture) dan/atau mikrofon
 * -> encoder AAC -> MediaMuxer yang sama, jadi suara game masuk ke video.
 * Selama merekam ada ikon melayang (bisa digeser, ketuk untuk berhenti).
 */
public class RecorderService extends Service {
    public static final String ACTION_START = "com.motiondarkness.recorder.START";
    public static final String ACTION_STOP = "com.motiondarkness.recorder.STOP";
    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_DATA = "data";
    public static final String EXTRA_TARGET = "target";
    public static final String EXTRA_MIC = "mic";
    public static final String EXTRA_INTERNAL = "internal";
    public static final String EXTRA_FLOATING = "floating";
    public static final String EXTRA_LANDSCAPE = "landscape";

    private static final String CHANNEL_ID = "recording";
    private static final int NOTIF_ID = 1;
    private static final int SAMPLE_RATE = 48_000;

    public interface Listener {
        void onState(boolean recording, String message);
    }

    private static Listener listener;
    private static boolean recording;

    public static void setListener(Listener l) { listener = l; }
    public static boolean isRecording() { return recording; }

    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private MediaCodec videoEncoder;
    private Surface encoderSurface;
    private MediaMuxer muxer;
    private ParcelFileDescriptor fileDescriptor;
    private Uri outputUri;
    private String outputName;

    private AudioRecord internalRecord;
    private AudioRecord micRecord;
    private MediaCodec audioEncoder;
    private Thread videoThread;
    private Thread audioThread;
    private volatile boolean stopAudio;
    private volatile boolean stopping;

    // Keadaan muxer, dilindungi synchronized (muxerLock).
    private final Object muxerLock = new Object();
    private int videoTrack = -1;
    private int audioTrack = -1;
    private boolean audioEnabled;
    private boolean muxerStarted;
    private final List<Object[]> pendingSamples = new ArrayList<>();

    private WindowManager windowManager;
    private TextView overlayView;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private long startElapsed;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        if (ACTION_STOP.equals(intent.getAction())) {
            stopRecording();
            return START_NOT_STICKY;
        }
        if (recording) return START_NOT_STICKY;
        try {
            startRecording(intent);
        } catch (Exception e) {
            cleanup(true);
            notifyState(false, "Gagal mulai rekam: " + e.getMessage());
            stopForeground(true);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void startRecording(Intent intent) throws Exception {
        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent data = intent.getParcelableExtra(EXTRA_DATA);
        int target = intent.getIntExtra(EXTRA_TARGET, 720);
        boolean mic = intent.getBooleanExtra(EXTRA_MIC, false);
        boolean internal = intent.getBooleanExtra(EXTRA_INTERNAL, true);
        boolean floating = intent.getBooleanExtra(EXTRA_FLOATING, true);
        boolean landscape = intent.getBooleanExtra(EXTRA_LANDSCAPE, true);
        if (data == null) throw new IllegalStateException("izin layar kosong");

        // Wajib sebelum createVirtualDisplay di Android 14+.
        startForeground(NOTIF_ID, buildNotification());

        MediaProjectionManager mpm =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        projection = mpm.getMediaProjection(resultCode, data);
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                if (recording) stopRecording();
            }
        }, null);

        DisplayMetrics metrics = new DisplayMetrics();
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        wm.getDefaultDisplay().getRealMetrics(metrics);
        int screenW = landscape
                ? Math.max(metrics.widthPixels, metrics.heightPixels)
                : Math.min(metrics.widthPixels, metrics.heightPixels);
        int screenH = landscape
                ? Math.min(metrics.widthPixels, metrics.heightPixels)
                : Math.max(metrics.widthPixels, metrics.heightPixels);

        // Ukuran + bitrate dihitung inti Rust.
        int[] cfg = RustCore.config(screenW, screenH, target);
        int width = cfg[0], height = cfg[1], bitrate = cfg[2];

        outputName = "REC_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date()) + "_" + Math.min(width, height) + "p.mp4";
        ContentValues values = new ContentValues();
        values.put(MediaStore.Video.Media.DISPLAY_NAME, outputName);
        values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        values.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/DarknessRecorder");
        values.put(MediaStore.Video.Media.IS_PENDING, 1);
        outputUri = getContentResolver().insert(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
        if (outputUri == null) throw new IllegalStateException("tidak bisa membuat file");
        fileDescriptor = getContentResolver().openFileDescriptor(outputUri, "w");
        if (fileDescriptor == null) throw new IllegalStateException("file tidak bisa dibuka");
        muxer = new MediaMuxer(fileDescriptor.getFileDescriptor(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);

        // --- Audio: suara internal game dan/atau mikrofon ---
        String audioNote = "";
        if (internal) {
            try {
                internalRecord = createInternalRecord();
            } catch (Exception e) {
                audioNote = " Suara game tidak tersedia di perangkat ini.";
            }
        }
        if (mic) {
            try {
                micRecord = createMicRecord();
            } catch (Exception e) {
                audioNote += " Mikrofon tidak tersedia.";
            }
        }
        audioEnabled = internalRecord != null || micRecord != null;
        if (audioEnabled) {
            MediaFormat audioFormat = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 2);
            audioFormat.setInteger(MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            audioFormat.setInteger(MediaFormat.KEY_BIT_RATE, 160_000);
            audioFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384);
            audioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            audioEncoder.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            audioEncoder.start();
        }

        // --- Video: encoder H.264 hardware ---
        MediaFormat videoFormat = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        videoFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        videoFormat.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        videoFormat.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        videoFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        videoFormat.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000);
        videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        videoEncoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        encoderSurface = videoEncoder.createInputSurface();
        videoEncoder.start();

        virtualDisplay = projection.createVirtualDisplay(
                "DarknessRecorder", width, height, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                encoderSurface, null, null);

        recording = true;
        stopping = false;
        stopAudio = false;
        startElapsed = SystemClock.elapsedRealtime();

        videoThread = new Thread(this::drainVideo, "rec-video");
        videoThread.start();
        if (audioEnabled) {
            audioThread = new Thread(this::captureAudio, "rec-audio");
            audioThread.start();
        }
        if (floating) showOverlay();

        String audioDesc = internalRecord != null && micRecord != null
                ? "suara game + mic"
                : internalRecord != null ? "suara game"
                : micRecord != null ? "suara mic" : "tanpa suara";
        notifyState(true, "Merekam " + width + "x" + height + " @30fps, "
                + audioDesc + "." + audioNote);
    }

    // ---------- Audio ----------

    private AudioFormat pcmFormat() {
        return new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
    }

    private int minBuffer() {
        return AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT) * 2;
    }

    private AudioRecord createInternalRecord() {
        AudioPlaybackCaptureConfiguration config =
                new AudioPlaybackCaptureConfiguration.Builder(projection)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build();
        AudioRecord record = new AudioRecord.Builder()
                .setAudioFormat(pcmFormat())
                .setAudioPlaybackCaptureConfig(config)
                .setBufferSizeInBytes(minBuffer())
                .build();
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            record.release();
            throw new IllegalStateException("playback capture ditolak");
        }
        return record;
    }

    private AudioRecord createMicRecord() {
        AudioRecord record = new AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(pcmFormat())
                .setBufferSizeInBytes(minBuffer())
                .build();
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            record.release();
            throw new IllegalStateException("mikrofon ditolak");
        }
        return record;
    }

    /** Baca PCM (campur internal+mic bila dua-duanya), encode AAC, tulis ke muxer. */
    private void captureAudio() {
        final int chunkBytes = 4096 * 2 * 2; // 4096 frame stereo 16-bit
        byte[] internalBuf = new byte[chunkBytes];
        byte[] micBuf = new byte[chunkBytes];
        long totalFrames = 0;
        if (internalRecord != null) internalRecord.startRecording();
        if (micRecord != null) micRecord.startRecording();
        try {
            while (!stopAudio) {
                int inIndex = audioEncoder.dequeueInputBuffer(10_000);
                if (inIndex >= 0) {
                    int read = readPcm(internalBuf, micBuf, chunkBytes);
                    if (read > 0) {
                        ByteBuffer input = audioEncoder.getInputBuffer(inIndex);
                        input.clear();
                        input.put(internalBuf, 0, read);
                        long ptsUs = totalFrames * 1_000_000L / SAMPLE_RATE;
                        totalFrames += read / 4;
                        audioEncoder.queueInputBuffer(inIndex, 0, read, ptsUs, 0);
                    } else {
                        // Tidak ada sampel: kembalikan buffer kosong tanpa
                        // mengantrekannya, tunggu sebentar lalu coba lagi.
                        audioEncoder.queueInputBuffer(inIndex, 0, 0,
                                totalFrames * 1_000_000L / SAMPLE_RATE, 0);
                        Thread.sleep(10);
                    }
                }
                drainAudioOutput(false);
            }
            // EOS
            int inIndex = audioEncoder.dequeueInputBuffer(100_000);
            if (inIndex >= 0) {
                audioEncoder.queueInputBuffer(inIndex, 0, 0,
                        totalFrames * 1_000_000L / SAMPLE_RATE,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            }
            drainAudioOutput(true);
        } catch (Exception ignored) {
            // berhenti lewat stopRecording; hasil parsial tetap dimux bila bisa
        } finally {
            if (internalRecord != null) { internalRecord.stop(); internalRecord.release(); internalRecord = null; }
            if (micRecord != null) { micRecord.stop(); micRecord.release(); micRecord = null; }
            if (audioEncoder != null) { audioEncoder.stop(); audioEncoder.release(); audioEncoder = null; }
        }
    }

    /** @return byte PCM stereo siap encode di internalBuf. */
    private int readPcm(byte[] internalBuf, byte[] micBuf, int chunkBytes) {
        int internalRead = internalRecord != null
                ? internalRecord.read(internalBuf, 0, chunkBytes, AudioRecord.READ_NON_BLOCKING)
                : 0;
        int micRead = micRecord != null
                ? micRecord.read(micBuf, 0, chunkBytes, AudioRecord.READ_NON_BLOCKING)
                : 0;
        if (internalRead < 0) internalRead = 0;
        if (micRead < 0) micRead = 0;
        if (internalRecord != null && micRecord != null) {
            int n = Math.max(internalRead, micRead);
            for (int i = 0; i + 1 < n; i += 2) {
                int a = i < internalRead ? sampleAt(internalBuf, i) : 0;
                int b = i < micRead ? sampleAt(micBuf, i) : 0;
                int mixed = Math.max(-32768, Math.min(32767, (a + b) * 7 / 10));
                internalBuf[i] = (byte) (mixed & 0xFF);
                internalBuf[i + 1] = (byte) ((mixed >> 8) & 0xFF);
            }
            return n / 4 * 4;
        }
        if (micRecord != null) {
            System.arraycopy(micBuf, 0, internalBuf, 0, micRead);
            return micRead / 4 * 4;
        }
        return internalRead / 4 * 4;
    }

    private int sampleAt(byte[] buf, int i) {
        return (short) ((buf[i] & 0xFF) | (buf[i + 1] << 8));
    }

    private void drainAudioOutput(boolean untilEos) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int outIndex = audioEncoder.dequeueOutputBuffer(info, untilEos ? 100_000 : 0);
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                onTrackFormat(false, audioEncoder.getOutputFormat());
            } else if (outIndex >= 0) {
                ByteBuffer out = audioEncoder.getOutputBuffer(outIndex);
                if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    writeSample(false, out, info);
                }
                boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                audioEncoder.releaseOutputBuffer(outIndex, false);
                if (eos) return;
            } else {
                if (!untilEos) return;
                if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) return;
            }
        }
    }

    // ---------- Video ----------

    private void drainVideo() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long firstPtsUs = -1;
        try {
            while (true) {
                int outIndex = videoEncoder.dequeueOutputBuffer(info, 10_000);
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    onTrackFormat(true, videoEncoder.getOutputFormat());
                } else if (outIndex >= 0) {
                    ByteBuffer out = videoEncoder.getOutputBuffer(outIndex);
                    if (info.size > 0
                            && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        // PTS permukaan encoder berbasis uptime HP (bisa berjam-jam).
                        // Normalisasi mulai dari 0, kalau tidak durasi video
                        // terbaca berjam-jam dan pemutar menampilkan freeze.
                        if (firstPtsUs < 0) firstPtsUs = info.presentationTimeUs;
                        info.presentationTimeUs =
                                Math.max(0, info.presentationTimeUs - firstPtsUs);
                        writeSample(true, out, info);
                    }
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    videoEncoder.releaseOutputBuffer(outIndex, false);
                    if (eos) break;
                }
            }
        } catch (Exception ignored) {
        }
    }

    // ---------- Muxer ----------

    private void onTrackFormat(boolean isVideo, MediaFormat format) {
        synchronized (muxerLock) {
            if (isVideo) videoTrack = muxer.addTrack(format);
            else audioTrack = muxer.addTrack(format);
            if (!muxerStarted && videoTrack >= 0 && (!audioEnabled || audioTrack >= 0)) {
                muxer.start();
                muxerStarted = true;
                for (Object[] pending : pendingSamples) {
                    muxer.writeSampleData((Integer) pending[0],
                            (ByteBuffer) pending[1], (MediaCodec.BufferInfo) pending[2]);
                }
                pendingSamples.clear();
            }
        }
    }

    private void writeSample(boolean isVideo, ByteBuffer buffer, MediaCodec.BufferInfo info) {
        synchronized (muxerLock) {
            int track = isVideo ? videoTrack : audioTrack;
            if (track < 0) return;
            buffer.position(info.offset);
            buffer.limit(info.offset + info.size);
            if (muxerStarted) {
                muxer.writeSampleData(track, buffer, info);
            } else {
                ByteBuffer copy = ByteBuffer.allocate(info.size);
                copy.put(buffer);
                copy.flip();
                MediaCodec.BufferInfo copyInfo = new MediaCodec.BufferInfo();
                copyInfo.set(0, info.size, info.presentationTimeUs, info.flags);
                pendingSamples.add(new Object[]{track, copy, copyInfo});
            }
        }
    }

    // ---------- Ikon melayang ----------

    private void showOverlay() {
        try {
            windowManager = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            overlayView = new TextView(this);
            overlayView.setText("● 00:00");
            overlayView.setTextColor(Color.WHITE);
            overlayView.setTextSize(13);
            overlayView.setTypeface(Typeface.DEFAULT_BOLD);
            overlayView.setGravity(Gravity.CENTER);
            int padH = dp(14), padV = dp(9);
            overlayView.setPadding(padH, padV, padH, padV);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.argb(215, 20, 22, 26));
            bg.setCornerRadius(dp(999));
            bg.setStroke(dp(1), Color.parseColor("#E5484D"));
            overlayView.setBackground(bg);

            WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.TOP | Gravity.START;
            params.x = dp(16);
            params.y = dp(120);

            overlayView.setOnTouchListener(new android.view.View.OnTouchListener() {
                private float downX, downY;
                private int startX, startY;
                private boolean dragged;

                @Override
                public boolean onTouch(android.view.View v, MotionEvent event) {
                    switch (event.getAction()) {
                        case MotionEvent.ACTION_DOWN:
                            downX = event.getRawX();
                            downY = event.getRawY();
                            startX = params.x;
                            startY = params.y;
                            dragged = false;
                            return true;
                        case MotionEvent.ACTION_MOVE:
                            int dx = (int) (event.getRawX() - downX);
                            int dy = (int) (event.getRawY() - downY);
                            if (Math.abs(dx) > dp(8) || Math.abs(dy) > dp(8)) dragged = true;
                            if (dragged) {
                                params.x = startX + dx;
                                params.y = startY + dy;
                                windowManager.updateViewLayout(overlayView, params);
                            }
                            return true;
                        case MotionEvent.ACTION_UP:
                            if (!dragged) stopRecording(); // ketuk = berhenti
                            return true;
                        default:
                            return false;
                    }
                }
            });

            windowManager.addView(overlayView, params);
            tickOverlay();
        } catch (Exception ignored) {
            overlayView = null; // tanpa izin overlay, rekaman tetap jalan
        }
    }

    private void tickOverlay() {
        if (overlayView == null || !recording) return;
        long seconds = (SystemClock.elapsedRealtime() - startElapsed) / 1000;
        overlayView.setText(String.format(Locale.US, "● %02d:%02d",
                seconds / 60, seconds % 60));
        mainHandler.postDelayed(this::tickOverlay, 1000);
    }

    private void hideOverlay() {
        mainHandler.removeCallbacksAndMessages(null);
        if (overlayView != null && windowManager != null) {
            try { windowManager.removeView(overlayView); } catch (Exception ignored) {}
        }
        overlayView = null;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    // ---------- Berhenti & bersih-bersih ----------

    private void stopRecording() {
        if (!recording || stopping) return;
        stopping = true;
        recording = false;
        hideOverlay();
        new Thread(() -> {
            boolean ok = true;
            try {
                if (virtualDisplay != null) { virtualDisplay.release(); virtualDisplay = null; }
                if (videoEncoder != null) videoEncoder.signalEndOfInputStream();
                if (videoThread != null) videoThread.join(3000);
                stopAudio = true;
                if (audioThread != null) audioThread.join(3000);
                synchronized (muxerLock) {
                    if (muxer != null && muxerStarted) muxer.stop();
                    else ok = false;
                }
            } catch (Exception e) {
                ok = false;
            }
            cleanup(!ok);
            notifyState(false, ok
                    ? "Rekaman disimpan: Movies/DarknessRecorder/" + outputName
                    : "Rekaman terlalu pendek, dibuang.");
            stopForeground(true);
            stopSelf();
        }, "rec-stop").start();
    }

    private void cleanup(boolean deleteOutput) {
        hideOverlay();
        if (virtualDisplay != null) { virtualDisplay.release(); virtualDisplay = null; }
        stopAudio = true;
        if (videoEncoder != null) {
            try { videoEncoder.stop(); } catch (Exception ignored) {}
            videoEncoder.release();
            videoEncoder = null;
        }
        if (encoderSurface != null) { encoderSurface.release(); encoderSurface = null; }
        synchronized (muxerLock) {
            if (muxer != null) {
                try { muxer.release(); } catch (Exception ignored) {}
                muxer = null;
            }
            muxerStarted = false;
            videoTrack = -1;
            audioTrack = -1;
            pendingSamples.clear();
        }
        if (projection != null) { projection.stop(); projection = null; }
        if (fileDescriptor != null) {
            try { fileDescriptor.close(); } catch (IOException ignored) {}
            fileDescriptor = null;
        }
        if (outputUri != null) {
            if (deleteOutput) {
                getContentResolver().delete(outputUri, null, null);
            } else {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Video.Media.IS_PENDING, 0);
                getContentResolver().update(outputUri, values, null, null);
            }
            outputUri = null;
        }
    }

    private Notification buildNotification() {
        NotificationManager nm =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL_ID, "Perekaman layar", NotificationManager.IMPORTANCE_LOW));

        Intent stopIntent = new Intent(this, RecorderService.class).setAction(ACTION_STOP);
        PendingIntent stopPending = PendingIntent.getService(
                this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE);

        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Darkness Recorder")
                .setContentText("Sedang merekam layar — ketuk ikon melayang untuk berhenti")
                .setSmallIcon(android.R.drawable.presence_video_online)
                .addAction(new Notification.Action.Builder(
                        null, "Berhenti", stopPending).build())
                .setOngoing(true)
                .build();
    }

    private void notifyState(boolean isRecording, String message) {
        Listener l = listener;
        if (l != null) l.onState(isRecording, message);
    }

    @Override
    public void onDestroy() {
        if (recording) {
            recording = false;
            cleanup(false);
        }
        super.onDestroy();
    }
}
