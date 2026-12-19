package com.fpvviewer.hackrf;

import java.nio.ByteBuffer;

/**
 * JNI wrapper around the native C++20 kepyur decoder (from gilankpam/kepyur,
 * same DSP engine used by abdukir/mi9-wifi-fpv).
 *
 * If libkepyur_fpv.so is not present in the APK (e.g. a pure-Java test build
 * without Android NDK), AVAILABLE is false and MainActivity falls back to the
 * Java AnalogVideoDecoder automatically.
 */
public final class KepyurNative {
    public static final boolean AVAILABLE;
    public static final String LOAD_ERROR;

    static {
        boolean ok = false;
        String err = null;
        try {
            System.loadLibrary("kepyur_fpv");
            ok = true;
        } catch (UnsatisfiedLinkError e) {
            err = e.getMessage();
        }
        AVAILABLE = ok;
        LOAD_ERROR = err;
    }

    private long handle;
    private long lastStripSeq = 0;

    public KepyurNative(double sampleRateHz, int stdForce, boolean colour,
                        boolean comb, boolean smoothLines, boolean strips) {
        if (!AVAILABLE) {
            throw new IllegalStateException("Native kepyur library not loaded: " + LOAD_ERROR);
        }
        this.handle = nativeCreate(sampleRateHz, stdForce, colour, comb, smoothLines, strips);
    }

    public boolean isOpen() {
        return handle != 0;
    }

    public void feedIq(byte[] iqBytes, int byteLen) {
        if (handle != 0) {
            nativeFeedIq(handle, iqBytes, byteLen);
        }
    }

    public void setShift(double shiftHz, boolean autoMode) {
        if (handle != 0) {
            nativeSetShift(handle, shiftHz, autoMode);
        }
    }

    public void setPictureOpts(boolean comb, boolean smoothLines, boolean strips) {
        if (handle != 0) {
            nativeSetPictureOpts(handle, comb, smoothLines, strips);
        }
    }

    public int pollFrame(ByteBuffer outRgba, int[] metaOut) {
        if (handle == 0) return 0;
        long[] seqOut = new long[1];
        int ret = nativePollFrame(handle, lastStripSeq, outRgba, metaOut, seqOut);
        if (ret == 1) {
            lastStripSeq = seqOut[0];
        }
        return ret;
    }

    public long getDroppedSamples() {
        return handle != 0 ? nativeGetDropped(handle) : 0;
    }

    public synchronized void close() {
        if (handle != 0) {
            nativeDestroy(handle);
            handle = 0;
        }
    }

    private static native long nativeCreate(
            double sampleRateHz, int stdForce, boolean colour,
            boolean comb, boolean smoothLines, boolean strips);

    private static native void nativeDestroy(long handle);

    private static native void nativeFeedIq(long handle, byte[] iqBytes, int byteLen);

    private static native void nativeSetShift(long handle, double shiftHz, boolean autoMode);

    private static native void nativeSetPictureOpts(
            long handle, boolean comb, boolean smoothLines, boolean strips);

    private static native int nativePollFrame(
            long handle, long lastStripSeq, ByteBuffer outRgba, int[] metaOut, long[] seqOut);

    private static native long nativeGetDropped(long handle);
}
