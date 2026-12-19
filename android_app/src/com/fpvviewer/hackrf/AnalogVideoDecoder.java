package com.fpvviewer.hackrf;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Pure-Java port of fpvv/video.py optimized for Android ART/JIT.
 * Decodes raw signed 8-bit interleaved I/Q bytes (from HackRF or SimSource)
 * into PAL or NTSC colour ARGB frames.
 */
public final class AnalogVideoDecoder {
    public static final double PAL_LINE_HZ = 15625.0;
    public static final double NTSC_LINE_HZ = 15734.264;
    public static final double PAL_FSC_HZ = 4433618.75;
    public static final double NTSC_FSC_HZ = 3579545.0;

    private static final double IF_CUTOFF_HZ = 8.0e6;
    private static final double VIDEO_CUTOFF_HZ = 2.4e6;
    private static final double SYNC_CUTOFF_HZ = 0.8e6;
    private static final double CHROMA_CUTOFF_HZ = 0.8e6;
    private static final double TARGET_BASE_RATE = 5.0e6;

    private static final double BURST_PEAK_WHITE = 0.3 / 0.7 / 2.0;
    private static final int BURST_AVG_LINES = 8;
    private static final double COLOUR_KILL_RATIO = 3.0;

    private static final double TIP_A = 0.02, TIP_B = 0.06;
    private static final double PORCH_A = 0.10, PORCH_B = 0.14;
    private static final double ACTIVE_A = 0.17, ACTIVE_B = 0.965;

    private static final int PAL_VBI_SKIP = 20, NTSC_VBI_SKIP = 16;
    private static final int PAL_FIELD_LINES = 288, NTSC_FIELD_LINES = 240;

    private static final double PLL_ALPHA = 0.30;
    private static final double PLL_BETA = 0.02;
    private static final double PLL_MAX_PERIOD_ERR = 0.01;
    private static final int FOLD_LINES = 120;
    private static final double BROAD_PULSE_COVERAGE = 0.35;
    private static final double MAX_SYNC_JITTER = 0.008;

    private static final int AFC_FFT_SIZE = 1024;
    private static final int AFC_SEGMENTS = 24;

    public static final class Result {
        public final int width;
        public final int height;
        public final int[] argb;
        public final String standard;
        public final boolean locked;
        public final boolean vsyncFound;
        public final boolean colourOk;
        public final double lineLockFraction;
        public final double syncJitter;
        public final double measuredLineHz;
        public final double offsetHz;
        public final double burstRatio;
        public final double rms;
        public final double clipFraction;
        public final double normLo;
        public final double normHi;
        public final int fieldsDecoded;
        public final int linesDecoded;
        public final long decodeMs;

        Result(int width, int height, int[] argb, String standard, boolean locked,
               boolean vsyncFound, boolean colourOk, double lineLockFraction, double syncJitter,
               double measuredLineHz, double offsetHz, double burstRatio, double rms,
               double clipFraction, double normLo, double normHi, int fieldsDecoded,
               int linesDecoded, long decodeMs) {
            this.width = width;
            this.height = height;
            this.argb = argb;
            this.standard = standard;
            this.locked = locked;
            this.vsyncFound = vsyncFound;
            this.colourOk = colourOk;
            this.lineLockFraction = lineLockFraction;
            this.syncJitter = syncJitter;
            this.measuredLineHz = measuredLineHz;
            this.offsetHz = offsetHz;
            this.burstRatio = burstRatio;
            this.rms = rms;
            this.clipFraction = clipFraction;
            this.normLo = normLo;
            this.normHi = normHi;
            this.fieldsDecoded = fieldsDecoded;
            this.linesDecoded = linesDecoded;
            this.decodeMs = decodeMs;
        }
    }

    // Reusable buffers to avoid GC pressure on Android
    private float[] iqRe = new float[0];
    private float[] iqIm = new float[0];
    private float[] ifRe = new float[0];
    private float[] ifIm = new float[0];
    private float[] demod = new float[0];
    private float[] vd = new float[0];
    private float[] vs = new float[0];
    private float[] cbRe = new float[0];
    private float[] cbIm = new float[0];
    private float[] oscRe = new float[0];
    private float[] oscIm = new float[0];
    private int cachedOscN = 0;
    private double cachedOscFs = 0;
    private double cachedOscFsc = 0;

    // Cached FIR kernels
    private double cachedFs = -1;
    private int cachedDec = 1;
    private float[] hIf = new float[0];
    private float[] hVideo = new float[0];
    private float[] hSync = new float[0];
    private float[] hChroma = new float[0];

    // AFC FFT buffers
    private final Fft fft = new Fft(AFC_FFT_SIZE);
    private final float[] fftRe = new float[AFC_FFT_SIZE];
    private final float[] fftIm = new float[AFC_FFT_SIZE];
    private final float[] fftWin = new float[AFC_FFT_SIZE];
    private final float[] psd = new float[AFC_FFT_SIZE];
    private final float[] psdSort = new float[AFC_FFT_SIZE];

    // Reusable image buffer
    private int[] argbBuf = new int[0];

    public AnalogVideoDecoder() {
        for (int i = 0; i < AFC_FFT_SIZE; i++) {
            fftWin[i] = (float) (0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / (AFC_FFT_SIZE - 1))));
        }
    }

    public static String standardFromLineRate(double lineHz) {
        return Math.abs(lineHz - NTSC_LINE_HZ) < Math.abs(lineHz - PAL_LINE_HZ) ? "NTSC" : "PAL";
    }

    /** Hamming-windowed sinc low-pass FIR, odd length, normalized to DC gain = 1. */
    private static float[] designLowpass(int taps, double fs, double cutoffHz) {
        if ((taps & 1) == 0) taps++;
        float[] h = new float[taps];
        int mid = taps / 2;
        double fc = Math.min(cutoffHz, 0.48 * fs) / fs;
        double sum = 0.0;
        for (int i = 0; i < taps; i++) {
            int n = i - mid;
            double sinc = (n == 0) ? (2.0 * fc) : (Math.sin(2.0 * Math.PI * fc * n) / (Math.PI * n));
            double win = 0.54 - 0.46 * Math.cos(2.0 * Math.PI * i / (taps - 1));
            double v = sinc * win;
            h[i] = (float) v;
            sum += v;
        }
        float inv = (float) (1.0 / sum);
        for (int i = 0; i < taps; i++) h[i] *= inv;
        return h;
    }

    private void ensureFilters(double fs) {
        if (Math.abs(fs - cachedFs) < 1.0) return;
        cachedFs = fs;
        cachedDec = Math.max(1, (int) Math.round(fs / TARGET_BASE_RATE));
        double fb = fs / cachedDec;
        // Balanced tap counts for fast real-time mobile CPU performance
        hIf = designLowpass(19, fs, Math.min(IF_CUTOFF_HZ, 0.42 * fs));
        hVideo = designLowpass(25, fs, Math.min(VIDEO_CUTOFF_HZ, 0.45 * fb));
        hSync = designLowpass(41, fs, SYNC_CUTOFF_HZ);
        hChroma = designLowpass(41, fs, CHROMA_CUTOFF_HZ);
    }

    private void ensureOsc(int n, double fs, double fsc) {
        if (cachedOscN == n && cachedOscFs == fs && cachedOscFsc == fsc) return;
        if (oscRe.length < n) {
            oscRe = new float[n];
            oscIm = new float[n];
        }
        double w = 2.0 * Math.PI * fsc / fs;
        double twoPi = 2.0 * Math.PI;
        for (int i = 0; i < n; i++) {
            double p = (w * i) % twoPi;
            oscRe[i] = (float) Math.cos(p);
            oscIm[i] = (float) -Math.sin(p);
        }
        cachedOscN = n;
        cachedOscFs = fs;
        cachedOscFsc = fsc;
    }

    /** Fast symmetric FIR low-pass on real signal (same length). */
    private static void filterSymmetric(float[] x, int n, float[] h, float[] out) {
        int half = h.length / 2;
        float hCenter = h[half];
        for (int i = 0; i < n; i++) {
            float acc = hCenter * x[i];
            if (i >= half && i + half < n) {
                for (int k = 1; k <= half; k++) {
                    acc += h[half - k] * (x[i - k] + x[i + k]);
                }
            } else {
                for (int k = 1; k <= half; k++) {
                    float a = (i - k >= 0) ? x[i - k] : 0f;
                    float b = (i + k < n) ? x[i + k] : 0f;
                    acc += h[half - k] * (a + b);
                }
            }
            out[i] = acc;
        }
    }

    /** Fast symmetric FIR low-pass + decimation by `dec` (evaluates only kept outputs!). */
    private static int filterSymmetricDecimate(float[] x, int n, float[] h, int dec, float[] out) {
        int half = h.length / 2;
        float hCenter = h[half];
        int outLen = (n + dec - 1) / dec;
        for (int o = 0; o < outLen; o++) {
            int i = o * dec;
            float acc = hCenter * x[i];
            if (i >= half && i + half < n) {
                for (int k = 1; k <= half; k++) {
                    acc += h[half - k] * (x[i - k] + x[i + k]);
                }
            } else {
                for (int k = 1; k <= half; k++) {
                    float a = (i - k >= 0) ? x[i - k] : 0f;
                    float b = (i + k < n) ? x[i + k] : 0f;
                    acc += h[half - k] * (a + b);
                }
            }
            out[o] = acc;
        }
        return outLen;
    }

    /** Fast symmetric FIR low-pass + decimation for complex chroma baseband mixing. */
    private static int filterChromaDecimate(float[] base, float[] refRe, float[] refIm,
                                            int n, float[] h, int dec,
                                            float[] outRe, float[] outIm) {
        int half = h.length / 2;
        float hCenter = h[half];
        int outLen = (n + dec - 1) / dec;
        for (int o = 0; o < outLen; o++) {
            int i = o * dec;
            float b0 = base[i];
            float accR = hCenter * b0 * refRe[i];
            float accI = hCenter * b0 * refIm[i];
            if (i >= half && i + half < n) {
                for (int k = 1; k <= half; k++) {
                    float hk = h[half - k];
                    int il = i - k;
                    int ir = i + k;
                    float bl = base[il];
                    float br = base[ir];
                    accR += hk * (bl * refRe[il] + br * refRe[ir]);
                    accI += hk * (bl * refIm[il] + br * refIm[ir]);
                }
            } else {
                for (int k = 1; k <= half; k++) {
                    float hk = h[half - k];
                    int il = i - k;
                    int ir = i + k;
                    if (il >= 0) {
                        float bl = base[il];
                        accR += hk * bl * refRe[il];
                        accI += hk * bl * refIm[il];
                    }
                    if (ir < n) {
                        float br = base[ir];
                        accR += hk * br * refRe[ir];
                        accI += hk * br * refIm[ir];
                    }
                }
            }
            outRe[o] = accR;
            outIm[o] = accI;
        }
        return outLen;
    }

    /** Accurate-enough fast atan2 (~0.005 rad max error, much faster than Math.atan2). */
    private static float fastAtan2(float y, float x) {
        float absY = Math.abs(y) + 1e-12f;
        float angle;
        if (x >= 0f) {
            float r = (x - absY) / (x + absY);
            angle = 0.78539816f - 0.78539816f * r;
        } else {
            float r = (x + absY) / (absY - x);
            angle = 2.35619449f - 0.78539816f * r;
        }
        return y < 0f ? -angle : angle;
    }

    /** Estimate carrier frequency offset (Hz) using averaged Welch PSD via 1024-pt FFT. */
    public double estimateOffsetHz(float[] re, float[] im, int n, double fs, double maxOffsetHz) {
        if (n < AFC_FFT_SIZE) return 0.0;
        Arrays.fill(psd, 0f);
        int segs = Math.min(AFC_SEGMENTS, n / AFC_FFT_SIZE);
        int stride = Math.max(AFC_FFT_SIZE, (n - AFC_FFT_SIZE) / Math.max(1, segs));
        for (int s = 0; s < segs; s++) {
            int off = s * stride;
            if (off + AFC_FFT_SIZE > n) break;
            for (int i = 0; i < AFC_FFT_SIZE; i++) {
                float w = fftWin[i];
                fftRe[i] = re[off + i] * w;
                fftIm[i] = im[off + i] * w;
            }
            fft.forward(fftRe, fftIm);
            for (int i = 0; i < AFC_FFT_SIZE; i++) {
                psd[i] += fftRe[i] * fftRe[i] + fftIm[i] * fftIm[i];
            }
        }
        System.arraycopy(psd, 0, psdSort, 0, AFC_FFT_SIZE);
        Arrays.sort(psdSort);
        double floor = psdSort[AFC_FFT_SIZE / 2];
        double thresh = 3.0 * floor;
        double num = 0.0, den = 0.0;
        for (int i = 0; i < AFC_FFT_SIZE; i++) {
            int signed = (i < AFC_FFT_SIZE / 2) ? i : (i - AFC_FFT_SIZE);
            double f = signed * fs / AFC_FFT_SIZE;
            if (Math.abs(f) > maxOffsetHz) continue;
            double excess = psd[i] - thresh;
            if (excess > 0.0) {
                num += f * excess;
                den += excess;
            }
        }
        return den > 0.0 ? num / den : 0.0;
    }

    /** Approximate median using partial copy + sort (or sampling for very large arrays). */
    private static float approxMedian(float[] x, int n) {
        if (n <= 0) return 0f;
        int step = Math.max(1, n / 4096);
        int m = (n + step - 1) / step;
        float[] tmp = new float[m];
        int k = 0;
        for (int i = 0; i < n && k < m; i += step) {
            tmp[k++] = x[i];
        }
        Arrays.sort(tmp, 0, k);
        return tmp[k / 2];
    }

    private static double percentile(float[] x, int n, double p) {
        if (n <= 0) return 0.0;
        int step = Math.max(1, n / 8192);
        int m = (n + step - 1) / step;
        float[] tmp = new float[m];
        int k = 0;
        for (int i = 0; i < n && k < m; i += step) {
            tmp[k++] = x[i];
        }
        Arrays.sort(tmp, 0, k);
        int idx = (int) Math.round((k - 1) * p / 100.0);
        idx = Math.max(0, Math.min(k - 1, idx));
        return tmp[idx];
    }

    /** Decode raw interleaved signed 8-bit I/Q bytes. */
    public Result decode(byte[] rawIq, int byteLen, double sampleRate, String standard,
                         boolean colour, Double forcedOffsetHz, Double smoothLo, Double smoothHi) {
        long t0 = System.nanoTime();
        int n = byteLen / 2;
        if (n < 1024) {
            return new Result(384, 288, new int[384 * 288], "PAL", false, false, false,
                    0, 1, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0);
        }
        ensureFilters(sampleRate);

        if (iqRe.length < n) {
            iqRe = new float[n];
            iqIm = new float[n];
            ifRe = new float[n];
            ifIm = new float[n];
            demod = new float[n];
        }

        // Convert int8 I/Q -> float32 + compute mean (DC spike), RMS, clip fraction
        double sumR = 0.0, sumI = 0.0;
        double sumPow = 0.0;
        int clips = 0;
        for (int i = 0; i < n; i++) {
            int bi = rawIq[i * 2];
            int bq = rawIq[i * 2 + 1];
            float r = bi;
            float im = bq;
            iqRe[i] = r;
            iqIm[i] = im;
            sumR += r;
            sumI += im;
            sumPow += r * r + im * im;
            if (bi >= 126 || bi <= -126 || bq >= 126 || bq <= -126) {
                clips++;
            }
        }
        float meanR = (float) (sumR / n);
        float meanI = (float) (sumI / n);
        for (int i = 0; i < n; i++) {
            iqRe[i] -= meanR;
            iqIm[i] -= meanI;
        }
        double rms = Math.sqrt(sumPow / (2.0 * n));
        double clipFrac = (double) clips / n;

        double offsetHz = (forcedOffsetHz != null)
                ? forcedOffsetHz
                : estimateOffsetHz(iqRe, iqIm, n, sampleRate, 5.0e6);

        // Apply AFC frequency shift if significant (> 50 kHz)
        if (Math.abs(offsetHz) > 50_000.0) {
            double w = -2.0 * Math.PI * offsetHz / sampleRate;
            float cStep = (float) Math.cos(w);
            float sStep = (float) Math.sin(w);
            float c = 1f, s = 0f;
            for (int i = 0; i < n; i++) {
                float r = iqRe[i];
                float im = iqIm[i];
                iqRe[i] = r * c - im * s;
                iqIm[i] = r * s + im * c;
                float nc = c * cStep - s * sStep;
                float ns = c * sStep + s * cStep;
                c = nc;
                s = ns;
                if ((i & 1023) == 1023) {
                    float inv = (float) (1.0 / Math.sqrt(c * c + s * s));
                    c *= inv;
                    s *= inv;
                }
            }
        }

        // IF low-pass before FM discriminator
        filterSymmetric(iqRe, n, hIf, ifRe);
        filterSymmetric(iqIm, n, hIf, ifIm);

        // FM discriminator: angle(x[n] * conj(x[n-1])) * fs / (2*pi)
        int dmLen = n - 1;
        float scaleHz = (float) (sampleRate / (2.0 * Math.PI));
        for (int i = 0; i < dmLen; i++) {
            float r0 = ifRe[i], i0 = ifIm[i];
            float r1 = ifRe[i + 1], i1 = ifIm[i + 1];
            float pr = r1 * r0 + i1 * i0;
            float pi = i1 * r0 - r1 * i0;
            demod[i] = fastAtan2(pi, pr) * scaleHz;
        }
        float dMed = approxMedian(demod, dmLen);
        for (int i = 0; i < dmLen; i++) {
            demod[i] -= dMed;
        }

        int dec = cachedDec;
        double fb = sampleRate / dec;
        int bLenMax = (dmLen + dec - 1) / dec;
        if (vd.length < bLenMax) {
            vd = new float[bLenMax];
            vs = new float[bLenMax];
            cbRe = new float[bLenMax];
            cbIm = new float[bLenMax];
        }

        int bLen = filterSymmetricDecimate(demod, dmLen, hVideo, dec, vd);
        filterSymmetricDecimate(demod, dmLen, hSync, dec, vs);

        String std = "NTSC".equalsIgnoreCase(standard) ? "NTSC" : "PAL";
        boolean hasChroma = false;
        if (colour) {
            double fsc = "PAL".equals(std) ? PAL_FSC_HZ : NTSC_FSC_HZ;
            if (fsc < 0.48 * sampleRate) {
                ensureOsc(dmLen, sampleRate, fsc);
                filterChromaDecimate(demod, oscRe, oscIm, dmLen, hChroma, dec, cbRe, cbIm);
                hasChroma = true;
            }
        }

        double lineHz = "PAL".equals(std) ? PAL_LINE_HZ : NTSC_LINE_HZ;
        int frameH = "PAL".equals(std) ? PAL_FIELD_LINES : NTSC_FIELD_LINES;
        int frameW = (int) Math.round(frameH * 4.0 / 3.0);
        int vbiSkip = "PAL".equals(std) ? PAL_VBI_SKIP : NTSC_VBI_SKIP;
        double period = fb / lineHz;

        int pixels = frameW * frameH;
        if (argbBuf.length != pixels) {
            argbBuf = new int[pixels];
        }

        // Folded line profile & sync finder
        float[] profile = foldProfile(vs, bLen, period, FOLD_LINES);
        SyncInfo sync = findSync(profile);
        if (sync == null) {
            fallbackFrame(vd, bLen, period, frameW, frameH, argbBuf);
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            return new Result(frameW, frameH, argbBuf, std, false, false, false,
                    0, 1, 0, offsetHz, 0, rms, clipFrac, 0, 1, 0, (int) (bLen / period), ms);
        }

        float sign = sync.sign;
        if (sign < 0f) {
            for (int i = 0; i < bLen; i++) {
                vs[i] = -vs[i];
                vd[i] = -vd[i];
            }
            if (hasChroma) {
                for (int i = 0; i < bLen; i++) {
                    cbRe[i] = -cbRe[i];
                    cbIm[i] = -cbIm[i];
                }
            }
        }
        float mid = 0.5f * (sync.tip + sync.blank);

        // Flywheel line PLL
        TrackInfo tr = trackLines(vs, bLen, period, sync.edge, mid);
        int nLines = tr.edges.length;
        if (nLines < 8) {
            fallbackFrame(vd, bLen, period, frameW, frameH, argbBuf);
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            return new Result(frameW, frameH, argbBuf, std, false, false, false,
                    0, 1, 0, offsetHz, 0, rms, clipFrac, 0, 1, 0, nLines, ms);
        }
        boolean locked = tr.lockFraction > 0.6 && tr.jitter < MAX_SYNC_JITTER;
        double measuredLineHz = fb / tr.pEst;

        // Per-line sync tip, back porch, and active luma
        float[] tipLevels = new float[nLines];
        float[] porchLevels = new float[nLines];
        float[] ampArr = new float[nLines];
        for (int l = 0; l < nLines; l++) {
            double e = tr.edges[l];
            float tAvg = sampleMean(vd, bLen, e, TIP_A, TIP_B, 6, period);
            float pAvg = sampleMean(vd, bLen, e, PORCH_A, PORCH_B, 8, period);
            tipLevels[l] = tAvg;
            porchLevels[l] = pAvg;
            ampArr[l] = pAvg - tAvg;
        }
        float syncAmp = approxMedian(ampArr, nLines);
        if (syncAmp <= 0f) {
            fallbackFrame(vd, bLen, period, frameW, frameH, argbBuf);
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            return new Result(frameW, frameH, argbBuf, std, false, false, false,
                    tr.lockFraction, tr.jitter, measuredLineHz, offsetHz, 0, rms, clipFrac,
                    0, 1, 0, nLines, ms);
        }

        float[] luma = new float[nLines * frameW];
        double activeStep = (ACTIVE_B - ACTIVE_A) / Math.max(1, frameW - 1);
        float invAmp = 1.0f / syncAmp;
        for (int l = 0; l < nLines; l++) {
            double e = tr.edges[l];
            float porch = porchLevels[l];
            int rowOff = l * frameW;
            for (int x = 0; x < frameW; x++) {
                double pos = e + (ACTIVE_A + x * activeStep) * period;
                luma[rowOff + x] = (interp(vd, bLen, pos) - porch) * invAmp;
            }
        }

        // Burst-locked chroma decode
        boolean colourOk = false;
        double burstRatio = 0.0;
        float[] uLines = null;
        float[] vLines = null;
        if (hasChroma) {
            double ba = "PAL".equals(std) ? 0.095 : 0.090;
            double bb = 0.118;
            float[] burstR = new float[nLines];
            float[] burstI = new float[nLines];
            float[] bMagArr = new float[nLines];
            float[] nMagArr = new float[nLines];
            for (int l = 0; l < nLines; l++) {
                double e = tr.edges[l];
                float br = sampleMean(cbRe, bLen, e, ba, bb, 8, period);
                float bi = sampleMean(cbIm, bLen, e, ba, bb, 8, period);
                float nr = sampleMean(cbRe, bLen, e, TIP_A, TIP_B, 8, period);
                float ni = sampleMean(cbIm, bLen, e, TIP_A, TIP_B, 8, period);
                burstR[l] = br;
                burstI[l] = bi;
                bMagArr[l] = (float) Math.hypot(br, bi);
                nMagArr[l] = (float) Math.hypot(nr, ni);
            }
            float bMag = approxMedian(bMagArr, nLines);
            float nMag = approxMedian(nMagArr, nLines) + 1e-9f;
            burstRatio = bMag / nMag;
            colourOk = burstRatio >= COLOUR_KILL_RATIO;
            if (colourOk) {
                uLines = new float[nLines * frameW];
                vLines = new float[nLines * frameW];
                boolean isPal = "PAL".equals(std);
                float kSat = (float) (BURST_PEAK_WHITE * 2.5 / bMag);
                int halfW = BURST_AVG_LINES / 2;
                for (int l = 0; l < nLines; l++) {
                    float sr = 0f, si = 0f;
                    int loL = Math.max(0, l - halfW);
                    int hiL = Math.min(nLines - 1, l + halfW - 1);
                    for (int j = loL; j <= hiL; j++) {
                        sr += burstR[j];
                        si += burstI[j];
                    }
                    double refAng = Math.atan2(si, sr);
                    float rotR = (float) Math.cos(-refAng);
                    float rotI = (float) Math.sin(-refAng);
                    float sgn;
                    if (isPal) {
                        float bRotIm = burstR[l] * rotI + burstI[l] * rotR;
                        sgn = bRotIm >= 0f ? 1.0f : -1.0f;
                    } else {
                        sgn = -1.0f;
                    }
                    double e = tr.edges[l];
                    int rowOff = l * frameW;
                    for (int x = 0; x < frameW; x++) {
                        double pos = e + (ACTIVE_A + x * activeStep) * period;
                        float cr = interp(cbRe, bLen, pos);
                        float ci = interp(cbIm, bLen, pos);
                        float zR = cr * rotR - ci * rotI;
                        float zI = cr * rotI + ci * rotR;
                        uLines[rowOff + x] = -zR * kSat;
                        vLines[rowOff + x] = sgn * zI * kSat;
                    }
                }
            }
        }

        // Vertical sync: broad pulse groups
        int[] cs = new int[bLen + 1];
        for (int i = 0; i < bLen; i++) {
            cs[i + 1] = cs[i] + (vs[i] < mid ? 1 : 0);
        }
        List<Integer> broad = new ArrayList<>();
        for (int l = 0; l < nLines; l++) {
            int a = Math.max(0, Math.min(bLen - 1, (int) tr.edges[l]));
            int b = Math.max(0, Math.min(bLen, (int) (tr.edges[l] + period)));
            double cov = (double) (cs[b] - cs[a]) / Math.max(1, b - a);
            if (cov > BROAD_PULSE_COVERAGE) {
                broad.add(l);
            }
        }
        List<Integer> groupEnds = new ArrayList<>();
        if (!broad.isEmpty()) {
            int s = 0;
            for (int i = 1; i <= broad.size(); i++) {
                if (i == broad.size() || broad.get(i) - broad.get(i - 1) > 1) {
                    int firstL = broad.get(s);
                    int lastL = broad.get(i - 1);
                    if (lastL - firstL >= 1) {
                        groupEnds.add(lastL);
                    }
                    s = i;
                }
            }
        }

        List<Integer> fieldStarts = new ArrayList<>();
        if (locked) {
            for (int i = 0; i < groupEnds.size(); i++) {
                int g = groupEnds.get(i);
                int first = g + 1 + vbiSkip;
                if (first + frameH <= nLines) {
                    if (i + 1 < groupEnds.size()) {
                        int gNext = groupEnds.get(i + 1);
                        if (gNext - first >= frameH * 0.9 || gNext - g > frameH) {
                            fieldStarts.add(first);
                        }
                    } else {
                        fieldStarts.add(first);
                    }
                }
            }
        }

        boolean vsyncFound = !fieldStarts.isEmpty();
        float[] frameY = new float[pixels];
        float[] frameU = colourOk ? new float[pixels] : null;
        float[] frameV = colourOk ? new float[pixels] : null;

        if (vsyncFound) {
            // Take the latest aligned field (or average last 2 if available)
            int count = Math.min(2, fieldStarts.size());
            float invC = 1.0f / count;
            for (int k = fieldStarts.size() - count; k < fieldStarts.size(); k++) {
                int startLine = fieldStarts.get(k);
                int srcOff = startLine * frameW;
                for (int i = 0; i < pixels; i++) {
                    frameY[i] += luma[srcOff + i] * invC;
                }
                if (colourOk) {
                    for (int i = 0; i < pixels; i++) {
                        frameU[i] += uLines[srcOff + i] * invC;
                        frameV[i] += vLines[srcOff + i] * invC;
                    }
                }
            }
            // Vertical chroma delay-line smoothing [0.25, 0.5, 0.25]
            if (colourOk) {
                float[] smU = new float[pixels];
                float[] smV = new float[pixels];
                for (int y = 0; y < frameH; y++) {
                    int ym = Math.max(0, y - 1) * frameW;
                    int y0 = y * frameW;
                    int yp = Math.min(frameH - 1, y + 1) * frameW;
                    for (int x = 0; x < frameW; x++) {
                        smU[y0 + x] = 0.25f * frameU[ym + x] + 0.5f * frameU[y0 + x] + 0.25f * frameU[yp + x];
                        smV[y0 + x] = 0.25f * frameV[ym + x] + 0.5f * frameV[y0 + x] + 0.25f * frameV[yp + x];
                    }
                }
                frameU = smU;
                frameV = smV;
            }
        } else {
            // Rolling buffer fallback when vsync isn't found
            int start = Math.max(0, nLines - frameH);
            for (int l = start; l < nLines; l++) {
                int dstRow = (l % frameH) * frameW;
                int srcRow = l * frameW;
                System.arraycopy(luma, srcRow, frameY, dstRow, frameW);
                if (colourOk) {
                    System.arraycopy(uLines, srcRow, frameU, dstRow, frameW);
                    System.arraycopy(vLines, srcRow, frameV, dstRow, frameW);
                }
            }
        }

        double ownLo = percentile(frameY, pixels, 1.0);
        double ownHi = percentile(frameY, pixels, 99.0);
        double lo = (smoothLo != null && vsyncFound) ? smoothLo : ownLo;
        double hi = (smoothHi != null && vsyncFound) ? smoothHi : ownHi;
        double span = (hi > lo) ? (hi - lo) : 1.0;
        float invSpan = (float) (1.0 / span);
        float fLo = (float) lo;

        for (int i = 0; i < pixels; i++) {
            float yy = (frameY[i] - fLo) * invSpan;
            float r, g, b;
            if (colourOk) {
                float u = frameU[i] * invSpan;
                float v = frameV[i] * invSpan;
                r = yy + 1.140f * v;
                g = yy - 0.395f * u - 0.581f * v;
                b = yy + 2.032f * u;
            } else {
                r = yy;
                g = yy;
                b = yy;
            }
            int ri = clamp255(r);
            int gi = clamp255(g);
            int bi = clamp255(b);
            argbBuf[i] = 0xFF000000 | (ri << 16) | (gi << 8) | bi;
        }

        long ms = (System.nanoTime() - t0) / 1_000_000L;
        return new Result(frameW, frameH, argbBuf, std, locked, vsyncFound, colourOk,
                tr.lockFraction, tr.jitter, measuredLineHz, offsetHz, burstRatio, rms,
                clipFrac, ownLo, ownHi, fieldStarts.size(), nLines, ms);
    }

    private static int clamp255(float v) {
        if (v <= 0f) return 0;
        if (v >= 1f) return 255;
        return (int) (v * 255f);
    }

    private static float interp(float[] x, int n, double pos) {
        if (pos <= 0.0) return x[0];
        if (pos >= n - 1) return x[n - 1];
        int i = (int) pos;
        float frac = (float) (pos - i);
        return x[i] + (x[i + 1] - x[i]) * frac;
    }

    private static float sampleMean(float[] x, int n, double edge, double a, double b,
                                    int count, double period) {
        double sum = 0.0;
        double step = (b - a) / Math.max(1, count - 1);
        for (int i = 0; i < count; i++) {
            sum += interp(x, n, edge + (a + i * step) * period);
        }
        return (float) (sum / count);
    }

    private static float[] foldProfile(float[] vs, int n, double period, int maxLines) {
        int nLines = (int) Math.min(maxLines, Math.max(1, (n - 2 * period) / period));
        int pn = (int) Math.round(period);
        float[] prof = new float[pn];
        double dx = period / pn;
        for (int l = 0; l < nLines; l++) {
            double base = l * period;
            for (int i = 0; i < pn; i++) {
                prof[i] += interp(vs, n, base + i * dx);
            }
        }
        float inv = 1.0f / nLines;
        for (int i = 0; i < pn; i++) prof[i] *= inv;
        return prof;
    }

    private static final class SyncInfo {
        final float sign;
        final double edge;
        final float tip;
        final float blank;
        SyncInfo(float sign, double edge, float tip, float blank) {
            this.sign = sign;
            this.edge = edge;
            this.tip = tip;
            this.blank = blank;
        }
    }

    private static SyncInfo findSync(float[] profile) {
        int pn = profile.length;
        float[] sorted = new float[pn];
        double bestScore = -1.0;
        float bestSign = 1f;
        float[] bestP = null;
        int bestTipIdx = 0;

        for (int sIdx = 0; sIdx < 2; sIdx++) {
            float sign = (sIdx == 0) ? 1f : -1f;
            float[] p = new float[pn];
            int tipIdx = 0;
            float tipVal = Float.MAX_VALUE;
            for (int i = 0; i < pn; i++) {
                float v = profile[i] * sign;
                p[i] = v;
                sorted[i] = v;
                if (v < tipVal) {
                    tipVal = v;
                    tipIdx = i;
                }
            }
            Arrays.sort(sorted);
            float med = sorted[pn / 2];
            float amp = med - tipVal;
            float half = med - 0.5f * amp;
            int width = 0;
            for (int i = 0; i < pn; i++) {
                if (p[i] < half) width++;
            }
            if (width < 0.02 * pn || width > 0.16 * pn) {
                continue;
            }
            if (amp > bestScore) {
                bestScore = amp;
                bestSign = sign;
                bestP = p;
                bestTipIdx = tipIdx;
            }
        }
        if (bestP == null) return null;

        double blankSum = 0.0;
        for (int k = 0; k < 9; k++) {
            double f = 0.06 + k * (0.04 / 8.0);
            int idx = (bestTipIdx + (int) Math.round(f * pn)) % pn;
            blankSum += bestP[idx];
        }
        float blank = (float) (blankSum / 9.0);
        float tipSum = 0f;
        for (int k = -2; k <= 2; k++) {
            int idx = (bestTipIdx + k + pn) % pn;
            tipSum += bestP[idx];
        }
        float tip = tipSum / 5.0f;
        float mid = 0.5f * (blank + tip);

        int i = bestTipIdx;
        for (int step = 0; step < pn; step++) {
            int prev = (i - 1 + pn) % pn;
            if (bestP[prev] > mid) break;
            i = prev;
        }
        int prev = (i - 1 + pn) % pn;
        float a = bestP[prev], b = bestP[i];
        double frac = (a != b) ? (a - mid) / (a - b) : 0.0;
        double edge = (prev + frac) % pn;
        return new SyncInfo(bestSign, edge, tip, blank);
    }

    private static final class TrackInfo {
        final double[] edges;
        final double lockFraction;
        final double pEst;
        final double jitter;
        TrackInfo(double[] edges, double lockFraction, double pEst, double jitter) {
            this.edges = edges;
            this.lockFraction = lockFraction;
            this.pEst = pEst;
            this.jitter = jitter;
        }
    }

    private static TrackInfo trackLines(float[] vs, int n, double period, double edge0, float mid) {
        // Collect falling edge indices
        int[] falling = new int[Math.max(64, n / 32)];
        int fCount = 0;
        boolean prevBelow = vs[0] < mid;
        for (int i = 1; i < n; i++) {
            boolean curBelow = vs[i] < mid;
            if (curBelow && !prevBelow) {
                if (fCount == falling.length) {
                    falling = Arrays.copyOf(falling, falling.length * 2);
                }
                falling[fCount++] = i;
            }
            prevBelow = curBelow;
        }

        int estLines = (int) (n / period) + 16;
        double[] edges = new double[estLines];
        double[] errs = new double[estLines];
        int nEdges = 0, nFound = 0, nErrs = 0;
        double e = edge0;
        double pEst = period;
        double pMin = period * (1.0 - PLL_MAX_PERIOD_ERR);
        double pMax = period * (1.0 + PLL_MAX_PERIOD_ERR);
        double win = Math.max(3.0, 0.07 * period);

        while (e + 1.1 * period < n - 2 && nEdges < estLines) {
            int lo = lowerBound(falling, fCount, e - win);
            int hi = lowerBound(falling, fCount, e + win);
            boolean hasPos = false;
            double pos = 0.0;
            if (hi > lo) {
                int bestJ = falling[lo];
                double bestD = Math.abs(bestJ - e);
                for (int k = lo + 1; k < hi; k++) {
                    int cand = falling[k];
                    double d = Math.abs(cand - e);
                    if (d < bestD) {
                        bestD = d;
                        bestJ = cand;
                    }
                }
                float a = vs[bestJ - 1], b = vs[bestJ];
                double frac = (a != b) ? (a - mid) / (a - b) : 0.0;
                pos = (bestJ - 1) + frac;
                hasPos = true;
            }
            if (hasPos) {
                double err = pos - e;
                errs[nErrs++] = err;
                e = e + PLL_ALPHA * err;
                pEst = Math.max(pMin, Math.min(pMax, pEst + PLL_BETA * err));
                edges[nEdges++] = e;
                nFound++;
            } else {
                edges[nEdges++] = e;
            }
            e += pEst;
        }

        double jitter = 1.0;
        if (nErrs >= 8) {
            int start = nErrs / 4;
            int cnt = nErrs - start;
            double sum = 0.0;
            for (int i = start; i < nErrs; i++) sum += errs[i];
            double mean = sum / cnt;
            double var = 0.0;
            for (int i = start; i < nErrs; i++) {
                double d = errs[i] - mean;
                var += d * d;
            }
            jitter = Math.sqrt(var / cnt) / period;
        }
        double lockFrac = nEdges > 0 ? (double) nFound / nEdges : 0.0;
        return new TrackInfo(Arrays.copyOf(edges, nEdges), lockFrac, pEst, jitter);
    }

    private static int lowerBound(int[] arr, int len, double target) {
        int lo = 0, hi = len;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (arr[mid] < target) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    private static void fallbackFrame(float[] vd, int bLen, double period,
                                      int frameW, int frameH, int[] argbOut) {
        int nLines = (int) (bLen / period) - 1;
        Arrays.fill(argbOut, 0xFF000000);
        if (nLines < 4) return;
        double step = (ACTIVE_B - ACTIVE_A) / Math.max(1, frameW - 1);
        double lo = percentile(vd, bLen, 1.0);
        double hi = percentile(vd, bLen, 99.0);
        double inv = (hi > lo) ? 1.0 / (hi - lo) : 1.0;
        int start = Math.max(0, nLines - frameH);
        for (int l = start; l < nLines; l++) {
            int row = (l % frameH) * frameW;
            double base = l * period;
            for (int x = 0; x < frameW; x++) {
                float v = (float) ((interp(vd, bLen, base + (ACTIVE_A + x * step) * period) - lo) * inv);
                int g = clamp255(v);
                argbOut[row + x] = 0xFF000000 | (g << 16) | (g << 8) | g;
            }
        }
    }
}
