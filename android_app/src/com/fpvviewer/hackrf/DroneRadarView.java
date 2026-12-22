package com.fpvviewer.hackrf;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.view.View;

import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * FlySpark-style Tactical Radar & Trajectory Plot:
 * - Zoomable range rings: 250 m / 1 km / 3 km (tap to cycle zoom)
 * - Plots UAV markers, live flight trajectory trails, AND Pilot/Operator markers linked by dashed line
 * - Color-coded by class: Emergency (red), Analog FPV (green), RID (amber), Friendly (cyan), RF/Sig (blue)
 */
public final class DroneRadarView extends View {
    private static final float[] ZOOM_RANGES_M = {250f, 1000f, 3000f};

    private List<DroneTracker.Contact> contacts = Collections.emptyList();
    private Double phoneLat = null;
    private Double phoneLon = null;
    private int zoomIndex = 1; // default 1 km
    private boolean active = false;
    private boolean nightMode = false;
    private float sweepDeg = 0f;

    private final Paint ringPaint = new Paint();
    private final Paint sweepPaint = new Paint();
    private final Paint trailPaint = new Paint();
    private final Paint linkPaint = new Paint();
    private final Paint dotPaint = new Paint();
    private final Paint textPaint = new Paint();
    private final Path trailPath = new Path();
    private final Path diamondPath = new Path();

    public DroneRadarView(Context context) {
        super(context);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(2f);
        ringPaint.setAntiAlias(true);

        sweepPaint.setStyle(Paint.Style.STROKE);
        sweepPaint.setStrokeWidth(4f);
        sweepPaint.setAntiAlias(true);

        trailPaint.setStyle(Paint.Style.STROKE);
        trailPaint.setStrokeWidth(3f);
        trailPaint.setAntiAlias(true);

        linkPaint.setStyle(Paint.Style.STROKE);
        linkPaint.setStrokeWidth(2f);
        linkPaint.setPathEffect(new DashPathEffect(new float[]{10f, 8f}, 0f));
        linkPaint.setAntiAlias(true);

        dotPaint.setStyle(Paint.Style.FILL);
        dotPaint.setAntiAlias(true);

        textPaint.setTypeface(Typeface.MONOSPACE);
        textPaint.setTextSize(24f);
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

    public void cycleZoom() {
        zoomIndex = (zoomIndex + 1) % ZOOM_RANGES_M.length;
        invalidate();
    }

    public String getZoomLabel() {
        float m = ZOOM_RANGES_M[zoomIndex];
        return m >= 1000f ? String.format(Locale.US, "%.0fkm", m / 1000f)
                : String.format(Locale.US, "%.0fm", m);
    }

    public void setContacts(List<DroneTracker.Contact> list, Double pLat, Double pLon) {
        this.contacts = (list != null) ? list : Collections.emptyList();
        this.phoneLat = pLat;
        this.phoneLon = pLon;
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
        float radius = Math.min(w, h) * 0.42f;
        float maxRangeM = ZOOM_RANGES_M[zoomIndex];

        int gridColor = nightMode ? Color.parseColor("#450A0A") : Color.parseColor("#1E3A2F");
        int accentColor = nightMode ? Color.parseColor("#EF4444") : Color.parseColor("#34D399");
        ringPaint.setColor(gridColor);

        canvas.drawCircle(cx, cy, radius * 0.33f, ringPaint);
        canvas.drawCircle(cx, cy, radius * 0.66f, ringPaint);
        canvas.drawCircle(cx, cy, radius, ringPaint);
        canvas.drawLine(cx - radius, cy, cx + radius, cy, ringPaint);
        canvas.drawLine(cx, cy - radius, cx, cy + radius, ringPaint);

        textPaint.setColor(nightMode ? Color.parseColor("#FCA5A5") : Color.parseColor("#6EE7B7"));
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTextSize(24f);
        canvas.drawText("N", cx, cy - radius - 8, textPaint);
        canvas.drawText("S", cx, cy + radius + 24, textPaint);
        canvas.drawText("W", cx - radius - 16, cy + 8, textPaint);
        canvas.drawText("E", cx + radius + 16, cy + 8, textPaint);

        textPaint.setTextAlign(Paint.Align.LEFT);
        textPaint.setTextSize(20f);
        canvas.drawText(getZoomLabel(), cx + radius * 0.68f, cy - radius * 0.72f, textPaint);

        if (active) {
            sweepPaint.setColor((accentColor & 0x00FFFFFF) | 0xAA000000);
            double rad = Math.toRadians(sweepDeg - 90.0);
            canvas.drawLine(cx, cy, cx + (float) (Math.cos(rad) * radius),
                    cy + (float) (Math.sin(rad) * radius), sweepPaint);
        }

        // Self center dot
        dotPaint.setColor(accentColor);
        canvas.drawCircle(cx, cy, 6f, dotPaint);

        int idx = 0;
        for (DroneTracker.Contact c : contacts) {
            int col;
            if (c.friendly) {
                col = Color.parseColor("#22D3EE"); // Friendly cyan
            } else if (c.rid.isEmergency()) {
                col = Color.parseColor("#EF4444"); // Emergency red
            } else if (c.source == DroneTracker.Source.HACKRF_ANALOG) {
                col = Color.parseColor("#34D399"); // Analog FPV green
            } else if (c.source == DroneTracker.Source.RID_BLE || c.source == DroneTracker.Source.RID_WIFI) {
                col = Color.parseColor("#FBBF24"); // RID amber
            } else {
                col = Color.parseColor("#60A5FA"); // RF / Sig blue
            }

            // 1. Flight trajectory trail (if GPS points available)
            if (phoneLat != null && phoneLon != null && c.trail.size() >= 2) {
                trailPath.reset();
                for (int t = 0; t < c.trail.size(); t++) {
                    DroneTracker.TrailPoint pt = c.trail.get(t);
                    double d = DroneTracker.haversineM(phoneLat, phoneLon, pt.lat, pt.lon);
                    double b = DroneTracker.bearingDeg(phoneLat, phoneLon, pt.lat, pt.lon);
                    float f = Math.min(0.96f, (float) (d / maxRangeM));
                    double rad = Math.toRadians(b - 90.0);
                    float tx = cx + (float) (Math.cos(rad) * radius * f);
                    float ty = cy + (float) (Math.sin(rad) * radius * f);
                    if (t == 0) trailPath.moveTo(tx, ty);
                    else trailPath.lineTo(tx, ty);
                }
                trailPaint.setColor((col & 0x00FFFFFF) | 0x99000000);
                canvas.drawPath(trailPath, trailPaint);
            }

            // 2. Drone position
            float frac;
            double angleDeg;
            if (c.distanceM != null && c.bearingDeg != null) {
                frac = Math.min(0.95f, Math.max(0.08f, (float) (c.distanceM / maxRangeM)));
                angleDeg = c.bearingDeg;
            } else {
                float rssi = (c.rssiDbm != 0) ? c.rssiDbm : -70f;
                frac = Math.min(0.92f, Math.max(0.18f, (-rssi - 35f) / 65f));
                angleDeg = (idx * 67 + 30) % 360;
            }
            double rad = Math.toRadians(angleDeg - 90.0);
            float px = cx + (float) (Math.cos(rad) * radius * frac);
            float py = cy + (float) (Math.sin(rad) * radius * frac);

            // 3. Pilot/Operator diamond marker + dashed link line to drone
            if (c.opDistanceM != null && c.opBearingDeg != null) {
                float opFrac = Math.min(0.95f, Math.max(0.08f, (float) (c.opDistanceM / maxRangeM)));
                double opRad = Math.toRadians(c.opBearingDeg - 90.0);
                float ox = cx + (float) (Math.cos(opRad) * radius * opFrac);
                float oy = cy + (float) (Math.sin(opRad) * radius * opFrac);

                linkPaint.setColor(Color.parseColor("#A78BFA"));
                canvas.drawLine(ox, oy, px, py, linkPaint);

                diamondPath.reset();
                diamondPath.moveTo(ox, oy - 9f);
                diamondPath.lineTo(ox + 9f, oy);
                diamondPath.lineTo(ox, oy + 9f);
                diamondPath.lineTo(ox - 9f, oy);
                diamondPath.close();
                dotPaint.setColor(Color.parseColor("#C084FC"));
                canvas.drawPath(diamondPath, dotPaint);

                textPaint.setColor(Color.parseColor("#DDD6FE"));
                textPaint.setTextSize(19f);
                canvas.drawText("PILOT", ox + 12, oy + 5, textPaint);
            }

            // Draw drone dot + label
            dotPaint.setColor(col);
            canvas.drawCircle(px, py, 10f, dotPaint);

            textPaint.setColor(col);
            textPaint.setTextSize(20f);
            String lbl = (c.source == DroneTracker.Source.HACKRF_ANALOG)
                    ? String.format(Locale.US, "FPV %.0f", c.freqMhz)
                    : (c.source == DroneTracker.Source.HACKRF_RF
                            ? String.format(Locale.US, "%.0fM", c.freqMhz)
                            : (c.maker != null && !c.maker.isEmpty() ? c.maker : c.tag()));
            canvas.drawText(lbl, px + 13, py + 6, textPaint);
            idx++;
        }

        textPaint.setTextSize(20f);
        textPaint.setColor(active ? accentColor : Color.parseColor("#64748B"));
        canvas.drawText((active ? "RADAR LIVE" : "RADAR STANDBY") + " | TGT: " + contacts.size(), 12, 26, textPaint);
        textPaint.setTextAlign(Paint.Align.RIGHT);
        textPaint.setColor(Color.parseColor("#94A3B8"));
        canvas.drawText("Tap zoom: " + getZoomLabel(), w - 12, 26, textPaint);
        textPaint.setTextAlign(Paint.Align.LEFT);
    }
}
