package com.fpvviewer.hackrf;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.view.View;

import java.util.Locale;

/**
 * Live RSSI bar + 30-second scrolling signal-strength graph for antenna pointing
 * and direction finding. Supports standard tactical green/amber/red and NVG red-light palettes.
 */
public final class RssiGraphView extends View {
    private static final int HISTORY_LEN = 120; // ~30s at 4 Hz
    private final float[] history = new float[HISTORY_LEN];
    private int head = 0;
    private int count = 0;
    private float currentRms = 0f;
    private float peakRms = 0f;
    private boolean nightMode = false;

    private final Paint bgPaint = new Paint();
    private final Paint gridPaint = new Paint();
    private final Paint linePaint = new Paint();
    private final Paint fillPaint = new Paint();
    private final Paint textPaint = new Paint();
    private final Path path = new Path();
    private final Path fillPath = new Path();

    public RssiGraphView(Context context) {
        super(context);
        bgPaint.setColor(Color.parseColor("#0B0E14"));
        gridPaint.setColor(Color.parseColor("#1E293B"));
        gridPaint.setStrokeWidth(1f);

        linePaint.setStyle(Paint.Style.STROKE);
        linePaint.setStrokeWidth(3f);
        linePaint.setAntiAlias(true);

        fillPaint.setStyle(Paint.Style.FILL);

        textPaint.setTypeface(Typeface.MONOSPACE);
        textPaint.setTextSize(26f);
        textPaint.setAntiAlias(true);
    }

    public void setNightMode(boolean night) {
        this.nightMode = night;
        invalidate();
    }

    public void reset() {
        head = 0;
        count = 0;
        currentRms = 0f;
        peakRms = 0f;
        invalidate();
    }

    public void pushSample(float rmsCounts) {
        currentRms = rmsCounts;
        if (rmsCounts > peakRms) peakRms = rmsCounts;
        history[head] = rmsCounts;
        head = (head + 1) % HISTORY_LEN;
        if (count < HISTORY_LEN) count++;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        canvas.drawRect(0, 0, w, h, bgPaint);

        // Ideal ADC RMS window band (12..60 counts)
        float maxScale = 90f;
        float yGoodTop = h * (1f - 60f / maxScale);
        float yGoodBot = h * (1f - 12f / maxScale);
        gridPaint.setColor(nightMode ? Color.parseColor("#2A0808") : Color.parseColor("#14261E"));
        canvas.drawRect(0, yGoodTop, w, yGoodBot, gridPaint);

        gridPaint.setColor(nightMode ? Color.parseColor("#3B0A0A") : Color.parseColor("#1E293B"));
        canvas.drawLine(0, h * 0.5f, w, h * 0.5f, gridPaint);

        int accent;
        if (nightMode) {
            accent = Color.parseColor("#EF4444");
        } else if (currentRms >= 65f) {
            accent = Color.parseColor("#EF4444"); // clipping
        } else if (currentRms >= 12f) {
            accent = Color.parseColor("#34D399"); // good
        } else {
            accent = Color.parseColor("#FBBF24"); // weak
        }
        linePaint.setColor(accent);
        fillPaint.setColor((accent & 0x00FFFFFF) | 0x30000000);

        if (count >= 2) {
            path.reset();
            fillPath.reset();
            int start = (head - count + HISTORY_LEN) % HISTORY_LEN;
            float dx = (float) w / (HISTORY_LEN - 1);
            float x0 = w - (count - 1) * dx;
            for (int i = 0; i < count; i++) {
                float val = Math.min(maxScale, Math.max(0f, history[(start + i) % HISTORY_LEN]));
                float x = x0 + i * dx;
                float y = h - (val / maxScale) * (h - 6) - 3;
                if (i == 0) {
                    path.moveTo(x, y);
                    fillPath.moveTo(x, h);
                    fillPath.lineTo(x, y);
                } else {
                    path.lineTo(x, y);
                    fillPath.lineTo(x, y);
                }
            }
            fillPath.lineTo(w, h);
            fillPath.close();
            canvas.drawPath(fillPath, fillPaint);
            canvas.drawPath(path, linePaint);
        }

        textPaint.setColor(nightMode ? Color.parseColor("#FCA5A5") : Color.parseColor("#CBD5E1"));
        String label = String.format(Locale.US, "RSSI %.1f  PK %.1f", currentRms, peakRms);
        canvas.drawText(label, 10, 28, textPaint);
    }
}
