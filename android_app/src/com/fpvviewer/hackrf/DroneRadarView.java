package com.fpvviewer.hackrf;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.View;

import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Tactical Fieldwatch-style Radar Compass Plot:
 * - Concentric range rings (250m / 500m / 1000m) + N/E/S/W compass labels
 * - Animated sweep beam while Fieldwatch Radar is active
 * - Plots Remote ID drones at true bearing/distance (or RSSI ring when no GPS),
 *   Pilot/Operator positions, and HackRF Analog/RF contacts
 */
public final class DroneRadarView extends View {
    private static final float MAX_RANGE_M = 1000f;

    private List<DroneTracker.Contact> contacts = Collections.emptyList();
    private boolean active = false;
    private boolean nightMode = false;
    private float sweepDeg = 0f;

    private final Paint bgPaint = new Paint();
    private final Paint ringPaint = new Paint();
    private final Paint sweepPaint = new Paint();
    private final Paint dotPaint = new Paint();
    private final Paint textPaint = new Paint();

    public DroneRadarView(Context context) {
        super(context);
        bgPaint.setColor(Color.parseColor("#070B10"));
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(2f);
        ringPaint.setAntiAlias(true);

        sweepPaint.setStyle(Paint.Style.STROKE);
        sweepPaint.setStrokeWidth(4f);
        sweepPaint.setAntiAlias(true);

        dotPaint.setStyle(Paint.Style.FILL);
        dotPaint.setAntiAlias(true);

        textPaint.setTypeface(Typeface.MONOSPACE);
        textPaint.setTextSize(26f);
        textPaint.setAntiAlias(true);
    }

    public void setActive(boolean active) {
        this.active = active;
        invalidate();
    }

    public void setNightMode(boolean night) {
        this.nightMode = night;
        invalidate();
    }

    public void setContacts(List<DroneTracker.Contact> list) {
        this.contacts = (list != null) ? list : Collections.emptyList();
        invalidate();
    }

    public void tickSweep() {
        if (!active) return;
        sweepDeg = (sweepDeg + 6f) % 360f;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        canvas.drawColor(nightMode ? Color.parseColor("#080202") : Color.parseColor("#070B10"));

        float cx = w * 0.5f;
        float cy = h * 0.5f;
        float radius = Math.min(w, h) * 0.43f;

        int gridColor = nightMode ? Color.parseColor("#450A0A") : Color.parseColor("#1E3A2F");
        int accentColor = nightMode ? Color.parseColor("#EF4444") : Color.parseColor("#34D399");
        ringPaint.setColor(gridColor);

        // 3 concentric rings: 333m, 666m, 1000m
        canvas.drawCircle(cx, cy, radius * 0.33f, ringPaint);
        canvas.drawCircle(cx, cy, radius * 0.66f, ringPaint);
        canvas.drawCircle(cx, cy, radius, ringPaint);
        // Crosshairs
        canvas.drawLine(cx - radius, cy, cx + radius, cy, ringPaint);
        canvas.drawLine(cx, cy - radius, cx, cy + radius, ringPaint);

        // Compass labels & range text
        textPaint.setColor(nightMode ? Color.parseColor("#FCA5A5") : Color.parseColor("#6EE7B7"));
        textPaint.setTextAlign(Paint.Align.CENTER);
        canvas.drawText("N", cx, cy - radius - 8, textPaint);
        canvas.drawText("S", cx, cy + radius + 26, textPaint);
        canvas.drawText("W", cx - radius - 18, cy + 8, textPaint);
        canvas.drawText("E", cx + radius + 18, cy + 8, textPaint);

        textPaint.setTextAlign(Paint.Align.LEFT);
        textPaint.setTextSize(22f);
        canvas.drawText("1km", cx + radius * 0.72f, cy - radius * 0.72f, textPaint);
        textPaint.setTextSize(26f);

        // Animated sweep line while active
        if (active) {
            sweepPaint.setColor((accentColor & 0x00FFFFFF) | 0xAA000000);
            double rad = Math.toRadians(sweepDeg - 90.0);
            float sx = cx + (float) (Math.cos(rad) * radius);
            float sy = cy + (float) (Math.sin(rad) * radius);
            canvas.drawLine(cx, cy, sx, sy, sweepPaint);
        }

        // Center self marker
        dotPaint.setColor(accentColor);
        canvas.drawCircle(cx, cy, 6f, dotPaint);

        // Plot contacts
        int idx = 0;
        for (DroneTracker.Contact c : contacts) {
            float frac;
            double angleDeg;
            if (c.distanceM != null && c.bearingDeg != null) {
                frac = Math.min(0.95f, Math.max(0.12f, (float) (c.distanceM / MAX_RANGE_M)));
                angleDeg = c.bearingDeg;
            } else {
                // No GPS coords: estimate ring from RSSI (-40 dBm close -> -95 dBm far)
                float rssi = (c.rssiDbm != 0) ? c.rssiDbm : -70f;
                frac = Math.min(0.92f, Math.max(0.18f, (-rssi - 35f) / 65f));
                angleDeg = (idx * 67 + 30) % 360;
            }
            double rad = Math.toRadians(angleDeg - 90.0);
            float px = cx + (float) (Math.cos(rad) * radius * frac);
            float py = cy + (float) (Math.sin(rad) * radius * frac);

            int col;
            if (c.rid.isEmergency()) {
                col = Color.parseColor("#EF4444");
            } else if (c.source == DroneTracker.Source.HACKRF_ANALOG) {
                col = Color.parseColor("#34D399");
            } else if (c.source == DroneTracker.Source.RID_BLE || c.source == DroneTracker.Source.RID_WIFI) {
                col = Color.parseColor("#FBBF24");
            } else {
                col = Color.parseColor("#60A5FA");
            }
            dotPaint.setColor(col);
            canvas.drawCircle(px, py, 10f, dotPaint);

            textPaint.setColor(col);
            textPaint.setTextSize(21f);
            String lbl = (c.source == DroneTracker.Source.HACKRF_ANALOG)
                    ? String.format(Locale.US, "FPV %.0f", c.freqMhz)
                    : (c.maker != null && !c.maker.isEmpty() ? c.maker : c.tag());
            canvas.drawText(lbl, px + 14, py + 6, textPaint);
            idx++;
        }

        // Status corner label
        textPaint.setTextSize(22f);
        textPaint.setColor(active ? accentColor : Color.parseColor("#64748B"));
        canvas.drawText(active ? "FIELDWATCH: LIVE" : "FIELDWATCH: STANDBY", 14, 30, textPaint);
    }
}
