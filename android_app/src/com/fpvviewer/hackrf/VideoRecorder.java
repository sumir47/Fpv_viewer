package com.fpvviewer.hackrf;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Environment;
import android.view.Surface;

import java.io.File;
import java.io.FileWriter;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Hardware-accelerated H.264 MP4 DVR using MediaCodec (Surface input) + MediaMuxer.
 * Automatically segments recordings every 5 minutes so power loss loses at most one
 * segment, burns a tactical UTC + frequency OSD strip into the video, and writes a
 * matching JSON metadata sidecar.
 */
public final class VideoRecorder {
    private static final int OUT_W = 720;
    private static final int OUT_H = 576;
    private static final int BITRATE = 4_000_000;
    private static final int FPS = 25;
    private static final long SEGMENT_MS = 5 * 60 * 1000L; // 5-minute crash-safe segments

    private final File outDir;
    private MediaCodec codec;
    private Surface inputSurface;
    private MediaMuxer muxer;
    private int videoTrack = -1;
    private boolean muxerStarted = false;
    private boolean active = false;
    private long startMs = 0;
    private long segStartMs = 0;
    private int segmentIndex = 0;
    private long framesWritten = 0;
    private File currentFile;
    private double startFreqMhz;
    private String startChannel;

    private final Paint osdBgPaint = new Paint();
    private final Paint osdTextPaint = new Paint();
    private final SimpleDateFormat utcFmt;
    private final SimpleDateFormat fileFmt;
    private final MediaCodec.BufferInfo bufInfo = new MediaCodec.BufferInfo();

    public VideoRecorder(Context context, boolean privateStore) {
        File dir;
        if (privateStore) {
            dir = new File(context.getFilesDir(), "captures");
        } else {
            File ext = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES);
            dir = new File(ext != null ? ext : context.getFilesDir(), "FPVViewer");
        }
        dir.mkdirs();
        this.outDir = dir;

        osdBgPaint.setColor(0xAA000000);
        osdTextPaint.setColor(Color.WHITE);
        osdTextPaint.setTypeface(Typeface.MONOSPACE);
        osdTextPaint.setTextSize(18f);
        osdTextPaint.setAntiAlias(true);

        utcFmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss'Z'", Locale.US);
        utcFmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        fileFmt = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US);
        fileFmt.setTimeZone(TimeZone.getTimeZone("UTC"));
    }

    public File getOutputDir() {
        return outDir;
    }

    public synchronized boolean isActive() {
        return active;
    }

    public synchronized long getFramesWritten() {
        return framesWritten;
    }

    public synchronized long getElapsedSec() {
        return active ? (System.currentTimeMillis() - startMs) / 1000L : 0;
    }

    public synchronized String getCurrentFileName() {
        return currentFile != null ? currentFile.getName() : "";
    }

    public synchronized void start(double freqMhz, String channel) throws Exception {
        stop();
        this.startFreqMhz = freqMhz;
        this.startChannel = channel;
        this.segmentIndex = 1;
        this.framesWritten = 0;
        this.startMs = System.currentTimeMillis();
        openSegment();
        this.active = true;
    }

    private void openSegment() throws Exception {
        String stamp = fileFmt.format(new Date());
        String chTag = (startChannel != null && !startChannel.isEmpty()) ? ("_" + startChannel) : "";
        String name = String.format(Locale.US, "fpv_%s%s_%.0fMHz_seg%02d.mp4",
                stamp, chTag, startFreqMhz, segmentIndex);
        currentFile = new File(outDir, name);

        MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, OUT_W, OUT_H);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);

        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        inputSurface = codec.createInputSurface();
        codec.start();

        muxer = new MediaMuxer(currentFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        videoTrack = -1;
        muxerStarted = false;
        segStartMs = System.currentTimeMillis();

        writeSidecarJson(currentFile, startFreqMhz, startChannel, segmentIndex);
    }

    public synchronized void pushFrame(Bitmap frame, String osdLine) {
        if (!active || inputSurface == null || codec == null || frame == null) return;
        try {
            long now = System.currentTimeMillis();
            if (now - segStartMs >= SEGMENT_MS) {
                closeSegment();
                segmentIndex++;
                openSegment();
            }

            Canvas canvas = inputSurface.lockCanvas(null);
            try {
                canvas.drawColor(Color.BLACK);
                canvas.drawBitmap(frame, null, new Rect(0, 0, OUT_W, OUT_H), null);
                // Burn tactical UTC + RF OSD strip at bottom
                String utc = utcFmt.format(new Date(now));
                String text = utc + "  " + osdLine;
                canvas.drawRect(0, OUT_H - 28, OUT_W, OUT_H, osdBgPaint);
                canvas.drawText(text, 8, OUT_H - 8, osdTextPaint);
            } finally {
                inputSurface.unlockCanvasAndPost(canvas);
            }
            framesWritten++;
            drainEncoder(false);
        } catch (Exception ignored) {}
    }

    public synchronized void stop() {
        if (!active && codec == null && muxer == null) return;
        active = false;
        closeSegment();
    }

    private void closeSegment() {
        if (codec != null) {
            try {
                codec.signalEndOfInputStream();
                drainEncoder(true);
            } catch (Exception ignored) {}
            try { codec.stop(); } catch (Exception ignored) {}
            try { codec.release(); } catch (Exception ignored) {}
            codec = null;
        }
        if (inputSurface != null) {
            try { inputSurface.release(); } catch (Exception ignored) {}
            inputSurface = null;
        }
        if (muxer != null) {
            try {
                if (muxerStarted) muxer.stop();
            } catch (Exception ignored) {}
            try { muxer.release(); } catch (Exception ignored) {}
            muxer = null;
        }
        videoTrack = -1;
        muxerStarted = false;
    }

    private void drainEncoder(boolean endOfStream) {
        if (codec == null) return;
        final int timeoutUs = endOfStream ? 10000 : 0;
        for (int tries = 0; tries < 64; tries++) {
            int idx = codec.dequeueOutputBuffer(bufInfo, timeoutUs);
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) break;
            } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!muxerStarted && muxer != null) {
                    videoTrack = muxer.addTrack(codec.getOutputFormat());
                    muxer.start();
                    muxerStarted = true;
                }
            } else if (idx >= 0) {
                ByteBuffer encoded = codec.getOutputBuffer(idx);
                if (encoded != null && bufInfo.size > 0 && muxerStarted
                        && (bufInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    encoded.position(bufInfo.offset);
                    encoded.limit(bufInfo.offset + bufInfo.size);
                    muxer.writeSampleData(videoTrack, encoded, bufInfo);
                }
                codec.releaseOutputBuffer(idx, false);
                if ((bufInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break;
                }
            }
        }
    }

    private void writeSidecarJson(File mp4File, double freqMhz, String ch, int seg) {
        File meta = new File(mp4File.getAbsolutePath() + ".json");
        try (FileWriter fw = new FileWriter(meta)) {
            fw.write(String.format(Locale.US,
                    "{\n  \"file\": \"%s\",\n  \"utc_start\": \"%s\",\n  \"freq_mhz\": %.2f,\n  \"channel\": \"%s\",\n  \"segment\": %d,\n  \"resolution\": \"%dx%d\"\n}\n",
                    mp4File.getName(), utcFmt.format(new Date()), freqMhz,
                    ch != null ? ch : "", seg, OUT_W, OUT_H));
        } catch (Exception ignored) {}
    }
}
