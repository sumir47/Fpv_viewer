package com.fpvviewer.hackrf;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * ASTM F3411 / OpenDroneID packed message decoder + ANSI/CTA-2063-A manufacturer lookup.
 * Ported from OffGridPete/Fieldwatch (OpenDroneId.kt & Cta2063.kt, MIT License).
 * Supports BLE Service Data UUID 0xFFFA and Wi-Fi Beacon Vendor IE FA:0B:BC type 0x0D,
 * including ASTM 0xF message packs.
 */
public final class OpenDroneIdParser {
    public static final int BLE_UUID_16 = 0xFFFA;
    public static final String WIFI_OUI = "FA:0B:BC";
    public static final int WIFI_TYPE = 0x0D;
    public static final int STATUS_EMERGENCY = 3;
    public static final int SELF_EMERGENCY = 1;

    private static final int MSG_LEN = 25;
    private static final int ID_SERIAL = 1;

    // Longest prefix first (from Fieldwatch Cta2063.kt)
    private static final String[][] CTA_PREFIXES = {
            {"18179132", "Freefly Alta X Gen2"},
            {"1817913", "Freefly Astro"},
            {"181792", "Freefly Alta X"},
            {"181793", "Freefly Alta X Broadcast"},
            {"1817", "Freefly"},
            {"1914CL2D", "BRINC Lemur 2"},
            {"1914CR1D", "BRINC Responder"},
            {"1914", "BRINC"},
            {"1839FTD", "Teal 2"},
            {"1839", "Teal"},
            {"1748C", "Autel"},
            {"1668B", "Skydio"},
            {"1581F", "DJI"},
            {"1701A", "Percepto"},
            {"1587A", "AgEagle"},
            {"1596F", "Parrot"},
            {"1787F", "Holy Stone"}
    };

    public static final class Decoded {
        public String uasId;
        public String maker;
        public boolean hasBasicId;
        public Double lat;
        public Double lon;
        public Double altGeoM;
        public Double headingDeg;
        public Double speedMps;
        public Double vspeedMps;
        public int status = -1;
        public String selfId;
        public int selfKind = -1;
        public Double opLat;
        public Double opLon;
        public Double opAltM;
        public int opKind = -1;

        public boolean isEmpty() {
            return !hasBasicId && lat == null && opLat == null && selfId == null;
        }

        public boolean isEmergency() {
            return status == STATUS_EMERGENCY || selfKind == SELF_EMERGENCY;
        }

        public void mergeFrom(Decoded newer) {
            if (newer == null) return;
            if (newer.uasId != null && !newer.uasId.isEmpty()) this.uasId = newer.uasId;
            if (newer.maker != null && !newer.maker.isEmpty()) this.maker = newer.maker;
            if (newer.hasBasicId) this.hasBasicId = true;
            if (newer.lat != null && newer.lon != null && (newer.lat != 0.0 || newer.lon != 0.0)) {
                this.lat = newer.lat;
                this.lon = newer.lon;
            }
            if (newer.altGeoM != null) this.altGeoM = newer.altGeoM;
            if (newer.headingDeg != null) this.headingDeg = newer.headingDeg;
            if (newer.speedMps != null) this.speedMps = newer.speedMps;
            if (newer.vspeedMps != null) this.vspeedMps = newer.vspeedMps;
            if (newer.status >= 0) this.status = newer.status;
            if (newer.selfId != null && !newer.selfId.isEmpty()) this.selfId = newer.selfId;
            if (newer.selfKind >= 0) this.selfKind = newer.selfKind;
            if (newer.opLat != null && newer.opLon != null && (newer.opLat != 0.0 || newer.opLon != 0.0)) {
                this.opLat = newer.opLat;
                this.opLon = newer.opLon;
            }
            if (newer.opAltM != null) this.opAltM = newer.opAltM;
            if (newer.opKind >= 0) this.opKind = newer.opKind;
        }
    }

    private OpenDroneIdParser() {}

    public static String cta2063Maker(String serial) {
        if (serial == null) return "";
        String id = serial.trim().toUpperCase(Locale.US);
        if (id.isEmpty()) return "";
        for (String[] pair : CTA_PREFIXES) {
            if (id.startsWith(pair[0])) return pair[1];
        }
        return "";
    }

    /** Parse BLE 0xFFFA service data bytes. */
    public static Decoded parseBleServiceData(byte[] data) {
        if (data == null || data.length < MSG_LEN) return null;
        int start = (data.length >= 2 + MSG_LEN && (data[0] & 0xFF) == 0x0D) ? 2 : 0;
        return parseFramed(data, start);
    }

    /** Parse Wi-Fi Vendor IE payload bytes AFTER the 4-byte [OUI(3) + type(1)] header. */
    public static Decoded parseWifiVendorPayload(byte[] payload) {
        if (payload == null || payload.length < MSG_LEN) return null;
        int start = (payload.length >= 2 + MSG_LEN && (payload[0] & 0xFF) == 0x0D) ? 2 : 1;
        return parseFramed(payload, start);
    }

    private static Decoded parseFramed(byte[] b, int start) {
        if (start >= b.length) return null;
        List<byte[]> msgs = new ArrayList<>();
        int head = b[start] & 0xFF;
        if ((head >>> 4) == 0xF && start + 3 <= b.length) {
            int size = Math.max(MSG_LEN, b[start + 1] & 0xFF);
            int count = b[start + 2] & 0xFF;
            int idx = start + 3;
            for (int c = 0; c < count && idx + MSG_LEN <= b.length; c++) {
                msgs.add(Arrays.copyOfRange(b, idx, idx + MSG_LEN));
                idx += size;
            }
        } else {
            int idx = start;
            while (idx + MSG_LEN <= b.length) {
                msgs.add(Arrays.copyOfRange(b, idx, idx + MSG_LEN));
                idx += MSG_LEN;
            }
        }
        if (msgs.isEmpty()) return null;
        Decoded acc = new Decoded();
        for (byte[] m : msgs) {
            parseOne(m, acc);
        }
        return acc.isEmpty() ? null : acc;
    }

    private static void parseOne(byte[] m, Decoded out) {
        int type = (m[0] & 0xFF) >>> 4;
        switch (type) {
            case 0: parseBasicId(m, out); break;
            case 1: parseLocation(m, out); break;
            case 3: parseSelfId(m, out); break;
            case 4: parseSystem(m, out); break;
            default: break;
        }
    }

    private static void parseBasicId(byte[] m, Decoded out) {
        int idType = (m[1] & 0xFF) >>> 4;
        String id = asciiTrim(m, 2, 22);
        out.hasBasicId = true;
        if (!id.isEmpty()) {
            out.uasId = id;
            if (idType == ID_SERIAL) {
                String maker = cta2063Maker(id);
                if (!maker.isEmpty()) out.maker = maker;
            }
        }
    }

    private static void parseLocation(byte[] m, Decoded out) {
        int flags = m[1] & 0xFF;
        int ew = (flags >>> 1) & 1;
        int speedMult = flags & 1;
        int dirRaw = m[2] & 0xFF;
        if (dirRaw != 255) {
            int deg = dirRaw + (ew == 1 ? 180 : 0);
            out.headingDeg = (double) (deg % 360);
        }
        int sh = m[3] & 0xFF;
        if (sh != 255) {
            out.speedMps = (speedMult == 0) ? (sh * 0.25) : (sh * 0.75 + 255 * 0.25);
        }
        int vRaw = m[4]; // signed int8
        if (vRaw != 63) {
            out.vspeedMps = vRaw * 0.5;
        }
        double lat = i32le(m, 5) * 1e-7;
        double lon = i32le(m, 9) * 1e-7;
        if (lat != 0.0 || lon != 0.0) {
            out.lat = lat;
            out.lon = lon;
        }
        int altRaw = u16le(m, 15);
        if (altRaw != 0) {
            out.altGeoM = (altRaw * 0.5) - 1000.0;
        }
        out.status = flags >>> 4;
    }

    private static void parseSelfId(byte[] m, Decoded out) {
        out.selfKind = m[1] & 0xFF;
        String text = asciiTrim(m, 2, 25);
        if (!text.isEmpty()) out.selfId = text;
    }

    private static void parseSystem(byte[] m, Decoded out) {
        out.opKind = (m[1] & 0xFF) & 0x03;
        double lat = i32le(m, 2) * 1e-7;
        double lon = i32le(m, 6) * 1e-7;
        if (lat != 0.0 || lon != 0.0) {
            out.opLat = lat;
            out.opLon = lon;
        }
        int altRaw = u16le(m, 18);
        if (altRaw != 0) {
            out.opAltM = (altRaw * 0.5) - 1000.0;
        }
    }

    private static String asciiTrim(byte[] m, int from, int to) {
        int end = to;
        while (end > from && (m[end - 1] == 0 || m[end - 1] == ' ')) end--;
        int start = from;
        while (start < end && (m[start] == 0 || m[start] == ' ')) start++;
        if (start >= end) return "";
        StringBuilder sb = new StringBuilder(end - start);
        for (int i = start; i < end; i++) {
            int c = m[i] & 0xFF;
            if (c >= 32 && c <= 126) sb.append((char) c);
        }
        return sb.toString().trim();
    }

    private static int i32le(byte[] m, int at) {
        return (m[at] & 0xFF)
                | ((m[at + 1] & 0xFF) << 8)
                | ((m[at + 2] & 0xFF) << 16)
                | ((m[at + 3] & 0xFF) << 24);
    }

    private static int u16le(byte[] m, int at) {
        return (m[at] & 0xFF) | ((m[at + 1] & 0xFF) << 8);
    }
}
