package com.fpvviewer.hackrf;

/**
 * Fast simulated FM-modulated PAL composite video transmitter (ported from fpvv/sim.py).
 * Uses precomputed trig LUTs + fast PRNG so Test Sim runs at full smooth speed on phones.
 */
public final class SimSource {
    private static final double PAL_LINE_HZ = 15625.0;
    private static final double FSC = 4433618.75;
    private static final int LINES_PER_FIELD = 312;
    private static final int FIRST_PICTURE_LINE = 23;
    private static final int PICTURE_LINES = 288;

    private static final int LUT_SIZE = 4096;
    private static final int LUT_MASK = LUT_SIZE - 1;
    private static final float[] SIN_LUT = new float[LUT_SIZE];
    private static final float[] COS_LUT = new float[LUT_SIZE];

    static {
        for (int i = 0; i < LUT_SIZE; i++) {
            double ang = 2.0 * Math.PI * i / LUT_SIZE;
            SIN_LUT[i] = (float) Math.sin(ang);
            COS_LUT[i] = (float) Math.cos(ang);
        }
    }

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
    private int rngState = 0x12345678;

    private long sampleIndex = 0;
    private double phaseLut = 0.0;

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

    /** Fast triangular-ish zero-mean noise (much faster than Random.nextGaussian). */
    private float fastNoise(float std) {
        int x = rngState;
        x ^= x << 13;
        x ^= x >>> 17;
        x ^= x << 5;
        rngState = x;
        int a = (x & 0xFFFF) - 32768;
        int b = ((x >>> 16) & 0xFFFF) - 32768;
        return (a + b) * (std / 26755.0f);
    }

    public void capture(byte[] outBytes, int numSamples, double noiseStd) {
        int W = samplesPerLine;
        double subStepLut = LUT_SIZE * FSC / fs;
        double subLut = (sampleIndex * subStepLut) % LUT_SIZE;
        float invSqrt2 = 0.70710678f;
        float fmScaleLut = (float) (LUT_SIZE * deviationHz / fs);
        float offStepLut = (float) (LUT_SIZE * carrierOffsetHz / fs);
        float amp = 55.0f;
        float nStd = (float) noiseStd;

        long idx = sampleIndex;
        long line = idx / W;
        int col = (int) (idx - line * W);
        int fl = (int) (line % LINES_PER_FIELD);
        int fno = (int) (line / LINES_PER_FIELD);
        float vSign = ((line & 1L) == 0L) ? 1.0f : -1.0f;
        boolean isVs = (fl < 3);
        int py = fl - FIRST_PICTURE_LINE;
        boolean inPic = (py >= 0 && py < PICTURE_LINES);
        float boxX = (float) ((fno * 0.04) % 0.85);
        float boxEnd = boxX + 0.14f;
        boolean boxY = (py >= 210 && py < 268);

        double phLut = this.phaseLut;
        for (int i = 0; i < numSamples; i++) {
            float comp;
            if (isVs) {
                comp = tVs[col];
            } else {
                comp = tNorm[col];
                if (isBurst[col]) {
                    int li = ((int) subLut) & LUT_MASK;
                    comp += 0.15f * (-SIN_LUT[li] + vSign * COS_LUT[li]) * invSqrt2;
                } else if (inPic && isActive[col]) {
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
                    if (boxY && xNorm[col] >= boxX && xNorm[col] < boxEnd) {
                        y = 0.92f;
                        u = -0.15f;
                        v = 0.35f;
                    }
                    if (u != 0f || v != 0f) {
                        int li = ((int) subLut) & LUT_MASK;
                        comp += y + u * SIN_LUT[li] + vSign * v * COS_LUT[li];
                    } else {
                        comp += y;
                    }
                }
            }

            phLut += offStepLut + fmScaleLut * (comp - 0.15f);
            int pIdx = ((int) phLut) & LUT_MASK;
            float si = amp * COS_LUT[pIdx];
            float sq = amp * SIN_LUT[pIdx];
            if (nStd > 0f) {
                si += fastNoise(nStd);
                sq += fastNoise(nStd);
            }
            int ii = (int) si;
            int iq = (int) sq;
            if (ii > 127) ii = 127; else if (ii < -127) ii = -127;
            if (iq > 127) iq = 127; else if (iq < -127) iq = -127;
            outBytes[i * 2] = (byte) ii;
            outBytes[i * 2 + 1] = (byte) iq;

            subLut += subStepLut;
            if (subLut >= LUT_SIZE) subLut -= LUT_SIZE;
            if (++col == W) {
                col = 0;
                line++;
                vSign = -vSign;
                if (++fl == LINES_PER_FIELD) {
                    fl = 0;
                    fno++;
                    boxX = (float) ((fno * 0.04) % 0.85);
                    boxEnd = boxX + 0.14f;
                }
                isVs = (fl < 3);
                py = fl - FIRST_PICTURE_LINE;
                inPic = (py >= 0 && py < PICTURE_LINES);
                boxY = (py >= 210 && py < 268);
            }
        }
        this.sampleIndex = idx + numSamples;
        this.phaseLut = phLut - Math.floor(phLut / LUT_SIZE) * LUT_SIZE;
    }
}
