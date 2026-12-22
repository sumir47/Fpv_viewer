package com.fpvviewer.hackrf;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.view.View;

import java.util.Locale;

/**
 * Live RF Spectrum Trace + Scrolling Color Waterfall display for Band Scan / Patrol Sweep.
 */
public final class SpectrumView extends View {
    private static final int WF_W = 240;
    private static final int WF_H = 64;

    private String bandLabel = "RF Spectrum (100 MHz - 6 GHz)";
    private double startMhz = 5645;
    private double endMhz = 5945;
    private float[] latestDbs = null;
    private float floorDb = -65f;
    private boolean nightMode = false;

    private final Bitmap waterfallBmp;
    private final int[] wfPixels = new int[WF_W * WF_H];

    private final Paint bgPaint = new Paint();
    private final Paint gridPaint = new Paint();
    private final Paint tracePaint = new Paint();
    private final Paint threshPaint = new Paint();
    private final Paint textPaint = new Paint();
    private final Path tracePath = new Path();

    public SpectrumView(Context context) {
        super(context);
        waterfallBmp = Bitmap.createBitmap(WF_W, WF_H, Bitmap.Config.ARGB_8888);
        bgPaint.setColor(Color.parseColor("#070B10"));
        gridPaint.setColor(Color.parseColor("#1E293B"));
        gridPaint.setStrokeWidth(1f);

        tracePaint.setStyle(Paint.Style.STROKE);
        tracePaint.setStrokeWidth(2.5f);
        tracePaint.setAntiAlias(true);

        threshPaint.setStyle(Paint.Style.STROKE);
        threshPaint.setStrokeWidth(1.5f);

        textPaint.setTypeface(Typeface.MONOSPACE);
        textPaint.setTextSize(22f);
        textPaint.setAntiAlias(true);
    }

    public void setNightMode(boolean night) {
        this.nightMode = night;
        invalidate();
    }

    public void pushSpectrum(String label, double startMhz, double endMhz, float[] dbs, float floorDb) {
        this.bandLabel = label;
        this.startMhz = startMhz;
        this.endMhz = endMhz;
        this.latestDbs = dbs;
        this.floorDb = floorDb;

        // Scroll waterfall down 1 row
        System.arraycopy(wfPixels, 0, wfPixels, WF_W, WF_W * (WF_H - 1));
        if (dbs != null && dbs.length > 0) {
            for (int x = 0; x < WF_W; x++) {
                int idx = Math.min(dbs.length - 1, (x * dbs.length) / WF_W);
                float over = dbs[idx] - floorDb;
                wfPixels[x] = heatColor(over, nightMode);
            }
            waterfallBmp.setPixels(wfPixels, 0, WF_W, 0, 0, WF_W, WF_H);
        }
        invalidate();
    }

    private static int heatColor(float overDb, boolean night) {
        float t = Math.max(0f, Math.min(1f, (overDb + 2f) / 26f));
        if (night) {
            int r = (int) (20 + 235 * t);
            return 0xFF000000 | (r << 16);
        }
        int r, g, b;
        if (t < 0.35f) {
            float u = t / 0.35f;
            r = 5; g = (int) (20 + 90 * u); b = (int) (40 + 170 * u);
        } else if (t < 0.7f) {
            float u = (t - 0.35f) / 0.35f;
            r = (int) (240 * u); g = (int) (110 + 130 * u); b = (int) (210 * (1f - u));
        } else {
            float u = (t - 0.7f) / 0.3f;
            r = 255; g = (int) (240 * (1f - u)); b = (int) (40 * u);
        }
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        canvas.drawColor(nightMode ? Color.parseColor("#080202") : Color.parseColor("#070B10"));

        int specH = (int) (h * 0.54f);
        int wfTop = specH + 4;

        // Grid
        gridPaint.setColor(nightMode ? Color.parseColor("#3B0A0A") : Color.parseColor("#1E293B"));
        canvas.drawLine(0, specH, w, specH, gridPaint);
        canvas.drawLine(w * 0.25f, 0, w * 0.25f, specH, gridPaint);
        canvas.drawLine(w * 0.5f, 0, w * 0.5f, specH, gridPaint);
        canvas.drawLine(w * 0.75f, 0, w * 0.75f, specH, gridPaint);

        // Detection threshold line (+7.5 dB over floor)
        float minDb = floorDb - 6f;
        float maxDb = floorDb + 28f;
        float threshY = specH - ((floorDb + 7.5f - minDb) / (maxDb - minDb)) * (specH - 28) - 4;
        threshPaint.setColor(nightMode ? Color.parseColor("#991B1B") : Color.parseColor("#F59E0B"));
        canvas.drawLine(0, threshY, w, threshY, threshPaint);

        // Spectrum trace
        if (latestDbs != null && latestDbs.length >= 2) {
            tracePath.reset();
            int n = latestDbs.length;
            for (int i = 0; i < n; i++) {
                float x = (float) i / (n - 1) * w;
                float norm = Math.max(0f, Math.min(1f, (latestDbs[i] - minDb) / (maxDb - minDb)));
                float y = specH - norm * (specH - 28) - 4;
                if (i == 0) tracePath.moveTo(x, y);
                else tracePath.lineTo(x, y);
            }
            tracePaint.setColor(nightMode ? Color.parseColor("#EF4444") : Color.parseColor("#38BDF8"));
            canvas.drawPath(tracePath, tracePaint);
        }

        // Waterfall
        canvas.drawBitmap(waterfallBmp, null, new Rect(0, wfTop, w, h), null);

        // Labels
        textPaint.setColor(nightMode ? Color.parseColor("#FCA5A5") : Color.parseColor("#E2E8F0"));
        canvas.drawText(String.format(Locale.US, "%s  [%.0f - %.0f MHz]", bandLabel, startMhz, endMhz),
                10, 24, textPaint);
    }
}
