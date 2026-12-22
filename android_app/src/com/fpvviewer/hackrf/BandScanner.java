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
 * Multi-band RF spectrum scanner & continuous Patrol Sweep engine (100 MHz - 6 GHz).
 * Emits live FFT spectrum frames for SpectrumView (spectrum + waterfall), classifies
 * Analog FPV vs Wideband Digital/OcuSync vs Control Links (433/868/915 MHz), and
 * verifies analog video locks with thumbnails.
 */
public final class BandScanner {
    private static final int SWEEP_SR = 20_000_000;
    private static final int STEP_MHZ = 16;
    private static final int FFT_N = 1024;
    private static final double MIN_OVER_DB = 7.5;
    private static final double MIN_SPACING_MHZ = 8.0;
    private static final int MAX_PEAKS = 10;

    public static final class Hit {
        public final double freqMhz;
        public final double tuneMhz;
        public final String channelName;
        public final double overDb;
        public final double bwMhz;
        public final boolean analog;
        public final String standard;
        public final boolean colour;
        public final String rfClass;
        public final Bitmap thumbnail;

        Hit(double freqMhz, double tuneMhz, String channelName, double overDb, double bwMhz,
            boolean analog, String standard, boolean colour, String rfClass, Bitmap thumbnail) {
            this.freqMhz = freqMhz;
            this.tuneMhz = tuneMhz;
            this.channelName = channelName;
            this.overDb = overDb;
            this.bwMhz = bwMhz;
            this.analog = analog;
            this.standard = standard;
            this.colour = colour;
            this.rfClass = rfClass;
            this.thumbnail = thumbnail;
        }

        public String summary() {
            String ch = (channelName != null) ? (channelName + " ") : "";
            if (analog) {
                return String.format(Locale.US, "%s%.0f MHz  [ANALOG %s %s]  +%.1f dB",
                        ch, tuneMhz, standard, colour ? "COLOUR" : "GREY", overDb);
            }
            return String.format(Locale.US, "%s%.0f MHz  [%s ~%.0f MHz]  +%.1f dB",
                    ch, tuneMhz, rfClass, bwMhz, overDb);
        }
    }

    public interface Callback {
        void onProgress(String message, int step, int total);
        void onSpectrum(String bandLabel, double startMhz, double endMhz, float[] dbs, float floorDb);
        void onHit(Hit hit);
        void onPassComplete(int passNum, List<Hit> hits);
        void onComplete(List<Hit> hits);
        void onError(String error);
    }

    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    public void cancel() {
        cancelled.set(true);
    }

    public static String classifyRf(double freqMhz, double bwMhz) {
        if (freqMhz >= 400 && freqMhz <= 470) return "433M CTRL LINK";
        if (freqMhz >= 850 && freqMhz <= 950) return "900M ELRS/CRSF";
        if (freqMhz >= 1380 && freqMhz <= 1500) return "1.4G TELEMETRY";
        if (bwMhz >= 8.0) {
            if ((freqMhz >= 2390 && freqMhz <= 2490) || (freqMhz >= 5140 && freqMhz <= 5950)) {
                return "DIGITAL FPV / OCUSYNC?";
            }
            return "WIDEBAND RF";
        }
        return "NARROWBAND RF";
    }

    public void run(HackRfUsb hackRf, Channels.ScanPreset preset, boolean simulate,
                    boolean continuousPatrol, Callback cb) {
        cancelled.set(false);
        try {
            Fft fft = new Fft(FFT_N);
            float[] re = new float[FFT_N];
            float[] im = new float[FFT_N];
            float[] win = new float[FFT_N];
            for (int i = 0; i < FFT_N; i++) {
                win[i] = (float) (0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / (FFT_N - 1))));
            }
            byte[] sweepBuf = new byte[131072];
            AnalogVideoDecoder dec = new AnalogVideoDecoder();
            int verifySamples = (int) (SWEEP_SR * 0.050);
            byte[] verifyBuf = new byte[verifySamples * 2];

            int totalStepsAll = 0;
            for (Channels.BandRange r : preset.ranges) {
                totalStepsAll += Math.max(1, (r.endMhz - r.startMhz + STEP_MHZ - 1) / STEP_MHZ);
            }

            int passNum = 0;
            List<Hit> lastHits = Collections.emptyList();
            do {
                passNum++;
                int stepGlobal = 0;
                List<Hit> passHits = new ArrayList<>();

                for (Channels.BandRange range : preset.ranges) {
                    if (cancelled.get()) break;
                    List<Double> binFreqs = new ArrayList<>();
                    List<Double> binDbs = new ArrayList<>();

                    int start = range.startMhz;
                    int end = range.endMhz;
                    int nSteps = Math.max(1, (end - start + STEP_MHZ - 1) / STEP_MHZ);

                    for (int s = 0; s < nSteps; s++) {
                        if (cancelled.get()) break;
                        stepGlobal++;
                        int centerMhz = start + s * STEP_MHZ + STEP_MHZ / 2;
                        if (centerMhz > end) centerMhz = end;
                        String prefix = continuousPatrol ? ("Patrol #" + passNum + " | ") : "";
                        cb.onProgress(prefix + range.label + " " + centerMhz + " MHz ("
                                + stepGlobal + "/" + totalStepsAll + ")", stepGlobal, totalStepsAll);

                        if (simulate) {
                            for (int m = -STEP_MHZ / 2; m < STEP_MHZ / 2; m++) {
                                int f = centerMhz + m;
                                double db = -68.0 + (Math.random() - 0.5) * 2.5;
                                // Simulated 5.8G Analog FPV on R5 (5806 MHz)
                                if (Math.abs(f - 5806) <= 7) {
                                    db += 23.0 * Math.exp(-0.5 * Math.pow((f - 5806) / 3.8, 2));
                                }
                                // Simulated 2.4G OcuSync wideband hump at 2437 MHz (14 MHz wide)
                                if (Math.abs(f - 2437) <= 9) {
                                    db += 19.0 * Math.exp(-0.5 * Math.pow((f - 2437) / 5.5, 2));
                                }
                                // Simulated 915 MHz ELRS/Crossfire control link
                                if (Math.abs(f - 915) <= 2) {
                                    db += 18.0 * Math.exp(-0.5 * Math.pow((f - 915) / 1.0, 2));
                                }
                                binFreqs.add((double) f);
                                binDbs.add(db);
                            }
                            try { Thread.sleep(15); } catch (InterruptedException ignored) {}
                        } else {
                            int got = hackRf.captureBurst(centerMhz * 1_000_000L, SWEEP_SR, 16, 20,
                                    sweepBuf, sweepBuf.length / 2);
                            int nSamp = got / 2;
                            if (nSamp < FFT_N) continue;

                            double[] psd = new double[FFT_N];
                            int segs = Math.min(12, nSamp / FFT_N);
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

                            double[] mhzPow = new double[STEP_MHZ];
                            int[] mhzCnt = new int[STEP_MHZ];
                            for (int i = 0; i < FFT_N; i++) {
                                int signed = (i < FFT_N / 2) ? i : (i - FFT_N);
                                if (Math.abs(signed) <= 2) continue;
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

                    int nb = binDbs.size();
                    if (nb < 5 || cancelled.get()) continue;

                    double[] sorted = new double[nb];
                    float[] specOut = new float[nb];
                    for (int i = 0; i < nb; i++) {
                        double d = binDbs.get(i);
                        sorted[i] = d;
                        specOut[i] = (float) d;
                    }
                    Arrays.sort(sorted);
                    double floor = sorted[nb / 2];

                    cb.onSpectrum(range.label, binFreqs.get(0), binFreqs.get(nb - 1), specOut, (float) floor);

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

                    for (int i = 0; i < chosen.size() && !cancelled.get(); i++) {
                        int bIdx = chosen.get(i);
                        double fMhz = binFreqs.get(bIdx);
                        double peakDb = binDbs.get(bIdx);
                        double overDb = peakDb - floor;
                        int loB = bIdx, hiB = bIdx;
                        while (loB > 0 && binDbs.get(loB - 1) >= peakDb - 6.0) loB--;
                        while (hiB + 1 < nb && binDbs.get(hiB + 1) >= peakDb - 6.0) hiB++;
                        double bwMhz = Math.max(1.0, binFreqs.get(hiB) - binFreqs.get(loB) + 1.0);

                        Channels.Channel ch = Channels.nearest(fMhz, 4.0);
                        double tuneMhz = (ch != null) ? ch.mhz : fMhz;
                        String chName = (ch != null) ? ch.name : null;

                        boolean analog = false;
                        String std = null;
                        boolean colour = false;
                        Bitmap thumb = null;

                        if (range.verifyAnalogVideo) {
                            cb.onProgress(String.format(Locale.US, "Checking %.0f MHz (%s)...",
                                    tuneMhz, range.label), stepGlobal, totalStepsAll);
                            int got;
                            if (simulate) {
                                if (Math.abs(tuneMhz - 5806) <= 4) {
                                    new SimSource(SWEEP_SR, 4.0e6, 0.0).capture(verifyBuf, verifySamples, 3.0);
                                } else {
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
                        }

                        String rfClass = analog ? ("ANALOG " + std) : classifyRf(tuneMhz, bwMhz);
                        Hit hit = new Hit(fMhz, tuneMhz, chName, overDb, bwMhz, analog, std, colour, rfClass, thumb);
                        passHits.add(hit);
                        cb.onHit(hit);
                    }
                }

                passHits.sort(Comparator.comparing((Hit h) -> !h.analog)
                        .thenComparing((a, b) -> Double.compare(b.overDb, a.overDb)));
                lastHits = passHits;
                cb.onPassComplete(passNum, passHits);
            } while (continuousPatrol && !cancelled.get());

            cb.onComplete(lastHits);
        } catch (Exception e) {
            cb.onError(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }
}
