package com.fpvviewer.hackrf;

import java.util.Locale;

/**
 * Offline OUI + SSID/BLE name signature matcher for non-Remote-ID commercial drones.
 */
public final class DroneSignatureMatcher {
    private static final String[][] OUI_MAKERS = {
            // DJI
            {"34:D2:62", "DJI"}, {"48:1C:B9", "DJI"}, {"60:60:1F", "DJI"},
            {"04:A8:5A", "DJI"}, {"E4:7A:2C", "DJI"}, {"4C:43:F6", "DJI"},
            // Parrot
            {"90:03:B7", "Parrot"}, {"A0:14:3D", "Parrot"}, {"00:12:1C", "Parrot"},
            {"00:26:7E", "Parrot"},
            // Autel
            {"EC:5B:CD", "Autel"}, {"70:88:6B", "Autel"},
            // Skydio
            {"38:1D:14", "Skydio"},
            // Yuneec
            {"E0:B6:F5", "Yuneec"},
            // Hubsan / Ryze / Holy Stone / FIMI
            {"98:AA:FC", "Hubsan"}, {"60:D7:E3", "FIMI"}
    };

    private static final String[][] NAME_PREFIXES = {
            {"DJI-", "DJI"}, {"MAVIC", "DJI Mavic"}, {"SPARK-", "DJI Spark"},
            {"PHANTOM", "DJI Phantom"}, {"INSPIRE", "DJI Inspire"}, {"MATRICE", "DJI Matrice"},
            {"TELLO-", "DJI/Ryze Tello"}, {"ANAFI", "Parrot Anafi"}, {"BEBOP", "Parrot Bebop"},
            {"ARDONE", "Parrot AR.Drone"}, {"EVO-", "Autel EVO"}, {"SKYDIO", "Skydio"},
            {"YUNEEC", "Yuneec"}, {"TYPHOON", "Yuneec Typhoon"}, {"MANTIS", "Yuneec Mantis"},
            {"HOLYSTONE", "Holy Stone"}, {"HS720", "Holy Stone"}, {"FIMI_", "FIMI"},
            {"HUBSAN", "Hubsan"}, {"BETAFPV", "BetaFPV"}, {"EXPRESSLRS", "ELRS Link"}
    };

    private DroneSignatureMatcher() {}

    /** Returns maker/model label if BSSID/MAC OUI or SSID/BLE name matches a known drone, else null. */
    public static String match(String mac, String name) {
        if (mac != null && mac.length() >= 8) {
            String oui = mac.substring(0, 8).toUpperCase(Locale.US);
            for (String[] pair : OUI_MAKERS) {
                if (oui.equals(pair[0])) return pair[1];
            }
        }
        if (name != null && !name.isEmpty()) {
            String upper = name.trim().toUpperCase(Locale.US);
            for (String[] pair : NAME_PREFIXES) {
                if (upper.startsWith(pair[0])) return pair[1];
            }
        }
        return null;
    }
}
