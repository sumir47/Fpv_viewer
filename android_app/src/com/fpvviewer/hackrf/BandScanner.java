package com.fpvviewer.hackrf;

import android.graphics.Bitmap;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Multi-band RF spectrum scanner & analog FPV video verifier.
 * Steps HackRF in 16 MHz hops, computes 1024-pt FFT PSD bins, picks peaks
 * standing out of the noise floor, then decodes a 50 ms burst at each peak
 * to verify real analog PAL/NTSC sync & generate a thumbnail.
 */
public final class BandScanner {
    private static final int SWEEP_SR = 20_000_000;
    private static final int STEP_MHZ = 16; // keep middle 16 MHz of 20 MHz passband
    private static final int FFT_N = 1024;
    private static final double MIN_OVER_DB = 7.0;
    private static final double MIN_SPACING_MHZ = 8.0;
    private static final int MAX_PEAKS = 8;

    public static final class Hit {
        public final double freqMhz;
        public final double tuneMhz;
        public final String channelName;
        public final double overDb;
        public final double bwMhz;
        public final boolean analog;
        public final String standard;
        public final boolean colour;
        public final Bitmap thumbnail;

        Hit(double freqMhz, double tuneMhz, String channelName, double overDb, double bwMhz,
            boolean analog, String standard, boolean colour, Bitmap thumbnail) {
            this.freqMhz = freqMhz;
            this.tuneMhz = tuneMhz;
            this.channelName = channelName;
            this.overDb = overDb;
            this.bwMhz = bwMhz;
            this.analog = analog;
            this.standard = standard;
            this.colour = colour;
            this.thumbnail = thumbnail;
        }

        public String summary() {
            String ch = (channelName != null) ? (channelName + " ") : "";
            if (analog) {
                return String.format(Locale.US, "%s%.0f MHz  [ANALOG %s %s]  +%.1f dB",
                        ch, tuneMhz, standard, colour ? "COLOUR" : "GREY", overDb);
            }
            String rfClass = (bwMhz >= 8.0) ? "WIDEBAND DIGITAL/RF" : "RF SIGNAL";
            return String.format(Locale.US, "%s%.0f MHz  [%s ~%.0f MHz]  +%.1f dB",
                    ch, tuneMhz, rfClass, bwMhz, overDb);
        }
    }

    public interface Callback {
        void onProgress(String message, int step, int total);
        void onHit(Hit hit);
        void onComplete(List<Hit> hits);
        void onError(String error);
    }

    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    public void cancel() {
        cancelled.set(true);
    }

    public void run(HackRfUsb hackRf, Channels.ScanPreset preset, boolean simulate, Callback cb) {
        cancelled.set(false);
        try {
            List<Double> binFreqs = new ArrayList<>();
            List<Double> binDbs = new ArrayList<>();

            int start = preset.startMhz;
            int end = preset.endMhz;
            int nSteps = Math.max(1, (end - start + STEP_MHZ - 1) / STEP_MHZ);

            Fft fft = new Fft(FFT_N);
            float[] re = new float[FFT_N];
            float[] im = new float[FFT_N];
            float[] win = new float[FFT_N];
            for (int i = 0; i < FFT_N; i++) {
                win[i] = (float) (0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / (FFT_N - 1))));
            }
            byte[] sweepBuf = new byte[131072]; // 65536 samples (~3.3 ms) per hop

            for (int s = 0; s < nSteps; s++) {
                if (cancelled.get()) {
                    cb.onProgress("Scan cancelled.", s, nSteps);
                    cb.onComplete(Collections.emptyList());
                    return;
                }
                int centerMhz = start + s * STEP_MHZ + STEP_MHZ / 2;
                if (centerMhz > end) centerMhz = end;
                cb.onProgress("Sweeping " + centerMhz + " MHz (" + (s + 1) + "/" + nSteps + ")...",
                        s, nSteps);

                if (simulate) {
                    // Simulated band with a PAL signal at 5806 MHz (R5)
                    for (int m = -STEP_MHZ / 2; m < STEP_MHZ / 2; m++) {
                        int f = centerMhz + m;
                        double db = -65.0 + (Math.random() - 0.5) * 2.0;
                        if (Math.abs(f - 5806) <= 6) {
                            db += 22.0 * Math.exp(-0.5 * Math.pow((f - 5806) / 3.5, 2));
                        }
                        if (Math.abs(f - 5745) <= 4) {
                            db += 14.0 * Math.exp(-0.5 * Math.pow((f - 5745) / 2.5, 2));
                        }
                        binFreqs.add((double) f);
                        binDbs.add(db);
                    }
                    try { Thread.sleep(25); } catch (InterruptedException ignored) {}
                } else {
                    int got = hackRf.captureBurst(centerMhz * 1_000_000L, SWEEP_SR, 16, 20,
                            sweepBuf, sweepBuf.length / 2);
                    int nSamp = got / 2;
                    if (nSamp < FFT_N) continue;

                    // Average PSD across 16 segments
                    double[] psd = new double[FFT_N];
                    int segs = Math.min(16, nSamp / FFT_N);
                    for (int g = 0; g < segs; g++) {
                        int off = g * FFT_N;
                        double mr = 0, mi = 0;
                        for (int i = 0; i < FFT_N; i++) {
                            mr += sweepBuf[(off + i) * 2];
                            mi += sweepBuf[(off + i) * 2 + 1];
                        }
                        mr /= FFT_N;
                        mi /= FFT_N;
                        for (int i = 0; i < FFT_N; i++) {
                            re[i] = (float) (sweepBuf[(off + i) * 2] - mr) * win[i];
                            im[i] = (float) (sweepBuf[(off + i) * 2 + 1] - mi) * win[i];
                        }
                        fft.forward(re, im);
                        for (int i = 0; i < FFT_N; i++) {
                            psd[i] += re[i] * re[i] + im[i] * im[i];
                        }
                    }

                    // Aggregate into 1 MHz bins across [-8, +8) MHz
                    double[] mhzPow = new double[STEP_MHZ];
                    int[] mhzCnt = new int[STEP_MHZ];
                    for (int i = 0; i < FFT_N; i++) {
                        int signed = (i < FFT_N / 2) ? i : (i - FFT_N);
                        if (Math.abs(signed) <= 2) continue; // skip zero-IF DC bin
                        double dfMhz = signed * (SWEEP_SR / 1e6) / FFT_N;
                        int idx = (int) Math.floor(dfMhz + STEP_MHZ / 2.0);
                        if (idx >= 0 && idx < STEP_MHZ) {
                            mhzPow[idx] += psd[i] / Math.max(1, segs);
                            mhzCnt[idx]++;
                        }
                    }
                    for (int b = 0; b < STEP_MHZ; b++) {
                        if (mhzCnt[b] == 0) continue;
                        double p = mhzPow[b] / mhzCnt[b];
                        double db = 10.0 * Math.log10(Math.max(p, 1e-6));
                        binFreqs.add((double) (centerMhz - STEP_MHZ / 2 + b));
                        binDbs.add(db);
                    }
                }
            }

            // Find peaks above noise floor
            int nb = binDbs.size();
            if (nb < 5) {
                cb.onComplete(Collections.emptyList());
                return;
            }
            double[] sorted = new double[nb];
            for (int i = 0; i < nb; i++) sorted[i] = binDbs.get(i);
            Arrays.sort(sorted);
            double floor = sorted[nb / 2];

            List<Integer> cands = new ArrayList<>();
            for (int i = 1; i < nb - 1; i++) {
                double d = binDbs.get(i);
                if (d >= binDbs.get(i - 1) && d > binDbs.get(i + 1) && (d - floor) >= MIN_OVER_DB) {
                    cands.add(i);
                }
            }
            cands.sort((a, b) -> Double.compare(binDbs.get(b), binDbs.get(a)));

            List<Integer> chosen = new ArrayList<>();
            for (int idx : cands) {
                double f = binFreqs.get(idx);
                boolean far = true;
                for (int prev : chosen) {
                    if (Math.abs(f - binFreqs.get(prev)) < MIN_SPACING_MHZ) {
                        far = false;
                        break;
                    }
                }
                if (far) {
                    chosen.add(idx);
                    if (chosen.size() >= MAX_PEAKS) break;
                }
            }

            if (chosen.isEmpty()) {
                cb.onProgress("No signals above noise floor.", nSteps, nSteps);
                cb.onComplete(Collections.emptyList());
                return;
            }

            // Verify each peak with AnalogVideoDecoder
            AnalogVideoDecoder dec = new AnalogVideoDecoder();
            int verifySamples = (int) (SWEEP_SR * 0.050); // 50 ms (~2.5 fields)
            byte[] verifyBuf = new byte[verifySamples * 2];
            List<Hit> hits = new ArrayList<>();

            for (int i = 0; i < chosen.size(); i++) {
                if (cancelled.get()) break;
                int bIdx = chosen.get(i);
                double fMhz = binFreqs.get(bIdx);
                double peakDb = binDbs.get(bIdx);
                double overDb = peakDb - floor;
                // Estimate -6 dB bandwidth around peak for wideband digital FPV / OcuSync classification
                int loB = bIdx, hiB = bIdx;
                while (loB > 0 && binDbs.get(loB - 1) >= peakDb - 6.0) loB--;
                while (hiB + 1 < nb && binDbs.get(hiB + 1) >= peakDb - 6.0) hiB++;
                double bwMhz = Math.max(1.0, binFreqs.get(hiB) - binFreqs.get(loB) + 1.0);
                Channels.Channel ch = Channels.nearest(fMhz, 4.0);
                double tuneMhz = (ch != null) ? ch.mhz : fMhz;
                String chName = (ch != null) ? ch.name : null;

                cb.onProgress(String.format(Locale.US, "Verifying %.0f MHz (%d/%d)...",
                        tuneMhz, i + 1, chosen.size()), i, chosen.size());

                int got;
                if (simulate) {
                    if (Math.abs(tuneMhz - 5806) <= 4) {
                        new SimSource(SWEEP_SR, 4.0e6, 0.0).capture(verifyBuf, verifySamples, 3.0);
                    } else {
                        // Non-analog noise
                        for (int k = 0; k < verifyBuf.length; k++) {
                            verifyBuf[k] = (byte) ((Math.random() - 0.5) * 80);
                        }
                    }
                    got = verifyBuf.length;
                } else {
                    got = hackRf.captureBurst(Math.round(tuneMhz * 1_000_000.0), SWEEP_SR, 24, 24,
                            verifyBuf, verifySamples);
                }

                AnalogVideoDecoder.Result r = dec.decode(verifyBuf, got, SWEEP_SR, "PAL", false, null, null, null);
                boolean analog = false;
                String std = null;
                boolean colour = false;
                Bitmap thumb = null;
                if (r.locked) {
                    std = AnalogVideoDecoder.standardFromLineRate(r.measuredLineHz);
                    AnalogVideoDecoder.Result r2 = dec.decode(verifyBuf, got, SWEEP_SR, std, true, r.offsetHz, null, null);
                    if (r2.locked && r2.vsyncFound) {
                        analog = true;
                        colour = r2.colourOk;
                        Bitmap full = Bitmap.createBitmap(r2.width, r2.height, Bitmap.Config.ARGB_8888);
                        full.setPixels(r2.argb, 0, r2.width, 0, 0, r2.width, r2.height);
                        thumb = Bitmap.createScaledBitmap(full, r2.width / 3, r2.height / 3, true);
                        full.recycle();
                    }
                }
                Hit hit = new Hit(fMhz, tuneMhz, chName, overDb, bwMhz, analog, std, colour, thumb);
                hits.add(hit);
                cb.onHit(hit);
            }

            hits.sort(Comparator.comparing((Hit h) -> !h.analog)
                    .thenComparing((a, b) -> Double.compare(b.overDb, a.overDb)));
            cb.onComplete(hits);
        } catch (Exception e) {
            cb.onError(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }
}
