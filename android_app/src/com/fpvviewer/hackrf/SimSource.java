package com.fpvviewer.hackrf;

import java.util.Random;

/**
 * Simulated FM-modulated PAL composite video transmitter, ported from fpvv/sim.py.
 * Feeds realistic signed 8-bit I/Q bytes directly into AnalogVideoDecoder so the
 * APK can be tested end-to-end even before a HackRF is attached.
 */
public final class SimSource {
    private static final double PAL_LINE_HZ = 15625.0;
    private static final double FSC = 4433618.75;
    private static final int LINES_PER_FIELD = 312;
    private static final int FIRST_PICTURE_LINE = 23;
    private static final int PICTURE_LINES = 288;

    private static final float[][] BARS_RGB = {
            {0.75f, 0.75f, 0.75f}, {0.75f, 0.75f, 0.0f},
            {0.0f, 0.75f, 0.75f}, {0.0f, 0.75f, 0.0f},
            {0.75f, 0.0f, 0.75f}, {0.75f, 0.0f, 0.0f},
            {0.0f, 0.0f, 0.75f}, {0.0f, 0.0f, 0.0f}
    };

    private final double fs;
    private final double deviationHz;
    private final double carrierOffsetHz;
    private final int samplesPerLine;
    private final Random rng = new Random(1);

    private long sampleIndex = 0;
    private double phase = 0.0;

    // Precomputed line-level templates
    private final float[] tNorm;
    private final float[] tVs;
    private final boolean[] isBurst;
    private final boolean[] isActive;
    private final float[] barY, barU, barV;
    private final float[] rampY;
    private final float[] xNorm;

    public SimSource(double sampleRate) {
        this(sampleRate, 4.0e6, 0.0);
    }

    public SimSource(double sampleRate, double deviationHz, double carrierOffsetHz) {
        this.fs = sampleRate;
        this.deviationHz = deviationHz;
        this.carrierOffsetHz = carrierOffsetHz;
        this.samplesPerLine = (int) Math.round(sampleRate / PAL_LINE_HZ);
        int W = this.samplesPerLine;

        tNorm = new float[W];
        tVs = new float[W];
        isBurst = new boolean[W];
        isActive = new boolean[W];
        barY = new float[W];
        barU = new float[W];
        barV = new float[W];
        rampY = new float[W];
        xNorm = new float[W];

        for (int c = 0; c < W; c++) {
            double ph = (double) c / W;
            tNorm[c] = (ph < 0.075) ? -0.3f : 0.0f;
            boolean vsLow = (ph < 0.427) || (ph >= 0.5 && ph < 0.927);
            tVs[c] = vsLow ? -0.3f : 0.0f;
            isBurst[c] = (ph >= 0.0875 && ph < 0.1227);
            isActive[c] = (ph >= 0.17 && ph < 0.965);
            if (isActive[c]) {
                double x = Math.max(0.0, Math.min(1.0, (ph - 0.17) / 0.795));
                xNorm[c] = (float) x;
                int bIdx = Math.min(7, (int) (x * 8.0));
                float r = BARS_RGB[bIdx][0];
                float g = BARS_RGB[bIdx][1];
                float b = BARS_RGB[bIdx][2];
                float y = 0.299f * r + 0.587f * g + 0.114f * b;
                barY[c] = y;
                barU[c] = 0.492f * (b - y);
                barV[c] = 0.877f * (r - y);
                rampY[c] = (float) x;
            }
        }
    }

    /** Fill `outBytes` with `numSamples` interleaved int8 I/Q samples (length >= numSamples * 2). */
    public void capture(byte[] outBytes, int numSamples, double noiseStd) {
        int W = samplesPerLine;
        double wSub = 2.0 * Math.PI * FSC / fs;
        double invSqrt2 = 1.0 / Math.sqrt(2.0);
        double fmScale = 2.0 * Math.PI * deviationHz / fs;
        double offStep = 2.0 * Math.PI * carrierOffsetHz / fs;
        double twoPi = 2.0 * Math.PI;
        double amp = 55.0; // clean ~39 ADC counts RMS without clipping

        for (int i = 0; i < numSamples; i++) {
            long idx = sampleIndex++;
            long line = idx / W;
            int col = (int) (idx - line * W);
            int fl = (int) (line % LINES_PER_FIELD);
            int fno = (int) (line / LINES_PER_FIELD);
            float vSign = ((line & 1L) == 0L) ? 1.0f : -1.0f;

            boolean isVs = (fl < 3);
            float comp;
            if (isVs) {
                comp = tVs[col];
            } else {
                comp = tNorm[col];
                if (isBurst[col]) {
                    double ang = (wSub * idx) % twoPi;
                    double bs = Math.sin(ang);
                    double bc = Math.cos(ang);
                    comp += (float) (0.15 * (-bs + vSign * bc) * invSqrt2);
                } else if (isActive[col] && fl >= FIRST_PICTURE_LINE
                        && fl < FIRST_PICTURE_LINE + PICTURE_LINES) {
                    int py = fl - FIRST_PICTURE_LINE;
                    float y, u = 0f, v = 0f;
                    if (py < 180) {
                        y = barY[col];
                        u = barU[col];
                        v = barV[col];
                    } else if (py < 240) {
                        y = rampY[col];
                    } else {
                        y = 0.12f;
                    }
                    // Moving bright box near bottom so motion is clearly visible
                    float boxX = (float) ((fno * 0.04) % 0.85);
                    if (py >= 210 && py < 268 && xNorm[col] >= boxX && xNorm[col] < boxX + 0.14f) {
                        y = 0.92f;
                        u = -0.15f;
                        v = 0.35f;
                    }
                    if (u != 0f || v != 0f) {
                        double ang = (wSub * idx) % twoPi;
                        double bs = Math.sin(ang);
                        double bc = Math.cos(ang);
                        comp += y + (float) (u * bs + vSign * v * bc);
                    } else {
                        comp += y;
                    }
                }
            }

            phase += offStep + fmScale * (comp - 0.15);
            if (phase > Math.PI) phase -= twoPi;
            else if (phase < -Math.PI) phase += twoPi;

            double si = amp * Math.cos(phase);
            double sq = amp * Math.sin(phase);
            if (noiseStd > 0.0) {
                si += rng.nextGaussian() * noiseStd;
                sq += rng.nextGaussian() * noiseStd;
            }
            outBytes[i * 2] = (byte) Math.max(-127, Math.min(127, (int) Math.round(si)));
            outBytes[i * 2 + 1] = (byte) Math.max(-127, Math.min(127, (int) Math.round(sq)));
        }
    }
}
