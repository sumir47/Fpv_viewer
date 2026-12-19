package com.fpvviewer.hackrf;

/**
 * Simple in-place radix-2 Cooley-Tukey FFT (used for fast AFC offset estimation).
 */
public final class Fft {
    private final int n;
    private final int[] bitRev;
    private final float[] cosTable;
    private final float[] sinTable;

    public Fft(int n) {
        if ((n & (n - 1)) != 0 || n < 2) {
            throw new IllegalArgumentException("FFT size must be a power of 2");
        }
        this.n = n;
        this.bitRev = new int[n];
        int bits = Integer.numberOfTrailingZeros(n);
        for (int i = 0; i < n; i++) {
            bitRev[i] = Integer.reverse(i) >>> (32 - bits);
        }
        this.cosTable = new float[n / 2];
        this.sinTable = new float[n / 2];
        for (int i = 0; i < n / 2; i++) {
            double ang = -2.0 * Math.PI * i / n;
            cosTable[i] = (float) Math.cos(ang);
            sinTable[i] = (float) Math.sin(ang);
        }
    }

    public int size() {
        return n;
    }

    public void forward(float[] re, float[] im) {
        for (int i = 0; i < n; i++) {
            int j = bitRev[i];
            if (j > i) {
                float tr = re[i]; re[i] = re[j]; re[j] = tr;
                float ti = im[i]; im[i] = im[j]; im[j] = ti;
            }
        }
        for (int size = 2; size <= n; size <<= 1) {
            int half = size >> 1;
            int step = n / size;
            for (int i = 0; i < n; i += size) {
                for (int j = 0; j < half; j++) {
                    int tw = j * step;
                    float wr = cosTable[tw];
                    float wi = sinTable[tw];
                    int a = i + j;
                    int b = a + half;
                    float tr = wr * re[b] - wi * im[b];
                    float ti = wr * im[b] + wi * re[b];
                    re[b] = re[a] - tr;
                    im[b] = im[a] - ti;
                    re[a] += tr;
                    im[a] += ti;
                }
            }
        }
    }
}
