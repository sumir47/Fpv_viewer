package com.fpvviewer.hackrf;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * Unified drone contact store & alert engine combining:
 * - BLE & Wi-Fi ASTM F3411 Remote ID (deduplicated by UAS ID)
 * - BLE & Wi-Fi non-RID drone OUI/SSID signatures
 * - HackRF RF analog FPV video locks & wideband digital drone RF humps
 *
 * Alert logic (proximity, emergency, swarm burst) modeled on OffGridPete/Fieldwatch (MIT License).
 */
public final class DroneTracker {
    public static final long STALE_TIMEOUT_MS = 60_000L;
    public static final double DEFAULT_NEAR_M = 500.0;
    public static final int SWARM_MIN_IDS = 3;
    public static final long SWARM_WINDOW_MS = 60_000L;

    public enum Source {
        RID_BLE, RID_WIFI, SIG_BLE, SIG_WIFI, HACKRF_ANALOG, HACKRF_RF
    }

    public static final class Contact {
        public final String key;
        public Source source;
        public boolean seenBle;
        public boolean seenWifi;
        public String uasId;
        public String maker;
        public String mac;
        public String name;
        public double freqMhz;
        public double bwMhz;
        public double overDb;
        public int rssiDbm;
        public String analogStd;
        public boolean analogColour;
        public final OpenDroneIdParser.Decoded rid = new OpenDroneIdParser.Decoded();
        public Double distanceM;
        public Double bearingDeg;
        public long firstSeenMs;
        public long lastSeenMs;

        Contact(String key, Source source, long now) {
            this.key = key;
            this.source = source;
            this.firstSeenMs = now;
            this.lastSeenMs = now;
        }

        public String tag() {
            switch (source) {
                case RID_BLE: return seenWifi ? "RID BLE+WiFi" : "RID BLE";
                case RID_WIFI: return seenBle ? "RID BLE+WiFi" : "RID WiFi";
                case SIG_BLE: return "SIG BLE";
                case SIG_WIFI: return "SIG WiFi";
                case HACKRF_ANALOG: return "ANALOG FPV";
                case HACKRF_RF: return "RF DRONE?";
                default: return "DRONE";
            }
        }

        public String displayTitle() {
            if (source == Source.HACKRF_ANALOG) {
                Channels.Channel ch = Channels.nearest(freqMhz, 3.0);
                String c = ch != null ? (ch.name + " ") : "";
                return String.format(Locale.US, "%s%.0f MHz (%s %s)",
                        c, freqMhz, analogStd != null ? analogStd : "FPV",
                        analogColour ? "COLOUR" : "GREY");
            }
            if (source == Source.HACKRF_RF) {
                return String.format(Locale.US, "%.0f MHz (~%.0f MHz wide, +%.0f dB)",
                        freqMhz, bwMhz, overDb);
            }
            String m = (maker != null && !maker.isEmpty()) ? maker : "Unknown UAS";
            if (uasId != null && !uasId.isEmpty()) return m + " [" + uasId + "]";
            if (name != null && !name.isEmpty()) return m + " (" + name + ")";
            return m + (mac != null && !mac.isEmpty() ? (" " + mac) : "");
        }

        public String detailLine() {
            StringBuilder sb = new StringBuilder();
            if (source == Source.HACKRF_ANALOG || source == Source.HACKRF_RF) {
                sb.append(String.format(Locale.US, "HackRF +%.1f dB", overDb));
                if (source == Source.HACKRF_ANALOG) sb.append("  |  Tap to watch live");
                return sb.toString();
            }
            sb.append(rssiDbm).append(" dBm");
            if (distanceM != null) {
                sb.append(String.format(Locale.US, " | %.0fm", distanceM));
                if (bearingDeg != null) sb.append(String.format(Locale.US, " @ %.0f deg", bearingDeg));
            }
            if (rid.altGeoM != null) {
                sb.append(String.format(Locale.US, " | Alt %.0fm", rid.altGeoM));
            }
            if (rid.speedMps != null) {
                sb.append(String.format(Locale.US, " | %.1fm/s", rid.speedMps));
            }
            if (rid.isEmergency()) {
                sb.append(" | EMERGENCY!");
            }
            return sb.toString();
        }
    }

    public static final class AlertEvent {
        public final String kind; // NEAR, EMERGENCY, SWARM, ANALOG
        public final String message;
        AlertEvent(String kind, String message) {
            this.kind = kind;
            this.message = message;
        }
    }

    private final Map<String, Contact> contacts = new LinkedHashMap<>();
    private final Set<String> nearLatched = new HashSet<>();
    private final Set<String> emergencyLatched = new HashSet<>();
    private final Map<String, Long> ridFirstSeen = new LinkedHashMap<>();
    private long lastSwarmAlertMs = 0;
    private File jsonlLogFile;
    private final SimpleDateFormat utcFmt;

    private Double phoneLat = null;
    private Double phoneLon = null;
    private double nearRadiusM = DEFAULT_NEAR_M;

    public DroneTracker(File jsonlLogFile) {
        this.jsonlLogFile = jsonlLogFile;
        this.utcFmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        this.utcFmt.setTimeZone(TimeZone.getTimeZone("UTC"));
    }

    public synchronized void setPhoneLocation(double lat, double lon) {
        this.phoneLat = lat;
        this.phoneLon = lon;
        for (Contact c : contacts.values()) {
            updateDistance(c);
        }
    }

    public synchronized void setNearRadiusM(double meters) {
        this.nearRadiusM = meters;
    }

    public synchronized List<AlertEvent> onRemoteId(boolean isBle, String mac, String name,
                                                  double freqMhz, int rssi,
                                                  OpenDroneIdParser.Decoded dec, long now) {
        List<AlertEvent> alerts = new ArrayList<>();
        if (dec == null) return alerts;
        String key = (dec.uasId != null && !dec.uasId.isEmpty())
                ? ("RID:" + dec.uasId)
                : ("MAC:" + (mac != null ? mac : "unknown"));
        Contact c = contacts.get(key);
        boolean isNew = (c == null);
        if (c == null) {
            c = new Contact(key, isBle ? Source.RID_BLE : Source.RID_WIFI, now);
            contacts.put(key, c);
        }
        c.lastSeenMs = now;
        if (isBle) c.seenBle = true; else c.seenWifi = true;
        c.mac = mac;
        if (name != null && !name.isEmpty()) c.name = name;
        if (freqMhz > 0) c.freqMhz = freqMhz;
        c.rssiDbm = rssi;
        c.rid.mergeFrom(dec);
        if (c.rid.uasId != null && !c.rid.uasId.isEmpty()) c.uasId = c.rid.uasId;
        if (c.rid.maker != null && !c.rid.maker.isEmpty()) c.maker = c.rid.maker;
        if (c.maker == null || c.maker.isEmpty()) {
            String m = DroneSignatureMatcher.match(mac, name);
            if (m != null) c.maker = m;
        }
        updateDistance(c);

        // Emergency alert
        if (c.rid.isEmergency() && emergencyLatched.add(key)) {
            alerts.add(new AlertEvent("EMERGENCY", "DRONE EMERGENCY: " + c.displayTitle()));
        } else if (!c.rid.isEmergency()) {
            emergencyLatched.remove(key);
        }

        // Proximity alert
        if (c.distanceM != null && c.distanceM <= nearRadiusM && nearLatched.add(key)) {
            alerts.add(new AlertEvent("NEAR", String.format(Locale.US,
                    "DRONE NEAR (%.0fm): %s", c.distanceM, c.displayTitle())));
        } else if (c.distanceM != null && c.distanceM > nearRadiusM * 1.2) {
            nearLatched.remove(key);
        }

        // Swarm / burst alert (distinct new Remote IDs within SWARM_WINDOW_MS)
        if (c.uasId != null && !c.uasId.isEmpty() && !ridFirstSeen.containsKey(c.uasId)) {
            ridFirstSeen.put(c.uasId, now);
            int recentNew = 0;
            for (Long t : ridFirstSeen.values()) {
                if (now - t <= SWARM_WINDOW_MS) recentNew++;
            }
            if (recentNew >= SWARM_MIN_IDS && (now - lastSwarmAlertMs) > SWARM_WINDOW_MS) {
                lastSwarmAlertMs = now;
                alerts.add(new AlertEvent("SWARM", "DRONE SWARM/BURST: " + recentNew
                        + " new Remote IDs in " + (SWARM_WINDOW_MS / 1000) + "s"));
            }
        }

        if (isNew || !alerts.isEmpty()) appendJsonl(c);
        prune(now);
        return alerts;
    }

    public synchronized List<AlertEvent> onSignature(boolean isBle, String mac, String name,
                                                   String maker, double freqMhz, int rssi, long now) {
        List<AlertEvent> alerts = new ArrayList<>();
        String key = "SIG:" + (mac != null && !mac.isEmpty() ? mac : (name != null ? name : maker));
        Contact c = contacts.get(key);
        boolean isNew = (c == null);
        if (c == null) {
            c = new Contact(key, isBle ? Source.SIG_BLE : Source.SIG_WIFI, now);
            contacts.put(key, c);
        }
        c.lastSeenMs = now;
        if (isBle) c.seenBle = true; else c.seenWifi = true;
        c.mac = mac;
        c.name = name;
        c.maker = maker;
        if (freqMhz > 0) c.freqMhz = freqMhz;
        c.rssiDbm = rssi;
        if (isNew) appendJsonl(c);
        prune(now);
        return alerts;
    }

    public synchronized List<AlertEvent> onHackRfHit(double freqMhz, double bwMhz, double overDb,
                                                   boolean analog, String std, boolean colour, long now) {
        List<AlertEvent> alerts = new ArrayList<>();
        String key = (analog ? "ANALOG:" : "RF:") + Math.round(freqMhz);
        Contact c = contacts.get(key);
        boolean isNew = (c == null);
        if (c == null) {
            c = new Contact(key, analog ? Source.HACKRF_ANALOG : Source.HACKRF_RF, now);
            contacts.put(key, c);
        }
        c.lastSeenMs = now;
        c.freqMhz = freqMhz;
        c.bwMhz = bwMhz;
        c.overDb = overDb;
        c.analogStd = std;
        c.analogColour = colour;
        if (analog && isNew) {
            alerts.add(new AlertEvent("ANALOG", "ANALOG FPV DETECTED: " + c.displayTitle()));
        }
        if (isNew) appendJsonl(c);
        return alerts;
    }

    public synchronized List<Contact> snapshot(long now) {
        prune(now);
        List<Contact> list = new ArrayList<>(contacts.values());
        list.sort(Comparator.comparingInt((Contact c) -> priority(c.source))
                .thenComparing((a, b) -> Long.compare(b.lastSeenMs, a.lastSeenMs)));
        return list;
    }

    public synchronized void clear() {
        contacts.clear();
        nearLatched.clear();
        emergencyLatched.clear();
        ridFirstSeen.clear();
    }

    private static int priority(Source s) {
        switch (s) {
            case HACKRF_ANALOG: return 0;
            case RID_BLE:
            case RID_WIFI: return 1;
            case HACKRF_RF: return 2;
            default: return 3;
        }
    }

    private void prune(long now) {
        Iterator<Map.Entry<String, Contact>> it = contacts.entrySet().iterator();
        while (it.hasNext()) {
            Contact c = it.next().getValue();
            long maxAge = (c.source == Source.HACKRF_ANALOG || c.source == Source.HACKRF_RF)
                    ? 5 * 60_000L : STALE_TIMEOUT_MS;
            if (now - c.lastSeenMs > maxAge) {
                it.remove();
            }
        }
    }

    private void updateDistance(Contact c) {
        if (phoneLat == null || phoneLon == null || c.rid.lat == null || c.rid.lon == null) return;
        c.distanceM = haversineM(phoneLat, phoneLon, c.rid.lat, c.rid.lon);
        c.bearingDeg = bearingDeg(phoneLat, phoneLon, c.rid.lat, c.rid.lon);
    }

    public static double haversineM(double lat1, double lon1, double lat2, double lon2) {
        double R = 6371000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2.0 * R * Math.atan2(Math.sqrt(a), Math.sqrt(1.0 - a));
    }

    public static double bearingDeg(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1);
        double p2 = Math.toRadians(lat2);
        double dl = Math.toRadians(lon2 - lon1);
        double y = Math.sin(dl) * Math.cos(p2);
        double x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
        return (Math.toDegrees(Math.atan2(y, x)) + 360.0) % 360.0;
    }

    private void appendJsonl(Contact c) {
        if (jsonlLogFile == null) return;
        try {
            File parent = jsonlLogFile.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            String ts;
            synchronized (utcFmt) { ts = utcFmt.format(new Date(c.lastSeenMs)); }
            try (FileWriter fw = new FileWriter(jsonlLogFile, true)) {
                fw.write(String.format(Locale.US,
                        "{\"utc\":\"%s\",\"src\":\"%s\",\"title\":\"%s\",\"freq_mhz\":%.1f,\"rssi\":%d,\"lat\":%s,\"lon\":%s,\"op_lat\":%s,\"op_lon\":%s}\n",
                        ts, c.tag(), c.displayTitle().replace("\"", "'"), c.freqMhz, c.rssiDbm,
                        c.rid.lat != null ? String.format(Locale.US, "%.6f", c.rid.lat) : "null",
                        c.rid.lon != null ? String.format(Locale.US, "%.6f", c.rid.lon) : "null",
                        c.rid.opLat != null ? String.format(Locale.US, "%.6f", c.rid.opLat) : "null",
                        c.rid.opLon != null ? String.format(Locale.US, "%.6f", c.rid.opLon) : "null"));
            }
        } catch (Exception ignored) {}
    }
}
