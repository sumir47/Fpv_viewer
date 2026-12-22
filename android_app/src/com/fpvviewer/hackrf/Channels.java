package com.fpvviewer.hackrf;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Full 100 MHz - 6 GHz drone RF channel plans & multi-band patrol presets:
 * 433 MHz, 868/915 MHz (ELRS/Crossfire/MAVLink), 1.2-1.4 GHz, 2.4 GHz,
 * 3.3 GHz, 4.9-5.2 GHz, 5.8 GHz (R/A/B/E/F/L), and 5.9-6.0 GHz.
 */
public final class Channels {
    public static final class Channel {
        public final String name;
        public final String band;
        public final String bandName;
        public final int mhz;

        public Channel(String name, String band, String bandName, int mhz) {
            this.name = name;
            this.band = band;
            this.bandName = bandName;
            this.mhz = mhz;
        }

        @Override
        public String toString() {
            return name + " (" + mhz + " MHz)";
        }
    }

    public static final class Band {
        public final String code;
        public final String name;
        public final int[] freqsMhz;

        public Band(String code, String name, int[] freqsMhz) {
            this.code = code;
            this.name = name;
            this.freqsMhz = freqsMhz;
        }

        @Override
        public String toString() {
            return code + " - " + name;
        }
    }

    public static final class BandRange {
        public final String label;
        public final int startMhz;
        public final int endMhz;
        public final boolean verifyAnalogVideo;

        public BandRange(String label, int startMhz, int endMhz, boolean verifyAnalogVideo) {
            this.label = label;
            this.startMhz = startMhz;
            this.endMhz = endMhz;
            this.verifyAnalogVideo = verifyAnalogVideo;
        }
    }

    public static final class ScanPreset {
        public final String id;
        public final String label;
        public final int startMhz;
        public final int endMhz;
        public final List<BandRange> ranges;

        public ScanPreset(String id, String label, int startMhz, int endMhz, boolean verifyAnalog) {
            this(id, label, Collections.singletonList(new BandRange(label, startMhz, endMhz, verifyAnalog)));
        }

        public ScanPreset(String id, String label, List<BandRange> ranges) {
            this.id = id;
            this.label = label;
            this.ranges = Collections.unmodifiableList(ranges);
            this.startMhz = ranges.get(0).startMhz;
            this.endMhz = ranges.get(ranges.size() - 1).endMhz;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    public static final List<Band> BANDS = Collections.unmodifiableList(Arrays.asList(
            new Band("R", "5.8G Raceband", new int[]{5658, 5695, 5732, 5769, 5806, 5843, 5880, 5917}),
            new Band("A", "5.8G Band A", new int[]{5865, 5845, 5825, 5805, 5785, 5765, 5745, 5725}),
            new Band("B", "5.8G Band B", new int[]{5733, 5752, 5771, 5790, 5809, 5828, 5847, 5866}),
            new Band("E", "5.8G Band E", new int[]{5705, 5685, 5665, 5645, 5885, 5905, 5925, 5945}),
            new Band("F", "5.8G Fatshark", new int[]{5740, 5760, 5780, 5800, 5820, 5840, 5860, 5880}),
            new Band("L", "5.8G Low Race", new int[]{5362, 5399, 5436, 5473, 5510, 5547, 5584, 5621}),
            new Band("X", "5.9-6.0G High", new int[]{5945, 5960, 5980, 6000}),
            new Band("5L", "5.1-5.3G Band", new int[]{5120, 5160, 5180, 5200, 5240, 5280, 5320}),
            new Band("4G", "4.9-5.1G Band", new int[]{4990, 5020, 5050, 5080, 5110}),
            new Band("3G", "3.3G Tactical", new int[]{3330, 3350, 3370, 3390, 3410, 3430, 3450, 3470}),
            new Band("2G", "2.4G ISM/FPV", new int[]{2370, 2400, 2412, 2437, 2450, 2462, 2480, 2510}),
            new Band("14G", "1.4G Telemetry", new int[]{1400, 1420, 1435, 1450, 1470}),
            new Band("1G", "1.2-1.3G FPV", new int[]{1080, 1120, 1160, 1200, 1240, 1258, 1280, 1320, 1360}),
            new Band("900", "868/915M Ctrl", new int[]{868, 880, 902, 915, 922, 928}),
            new Band("433", "433M Control", new int[]{430, 433, 435, 438, 440})
    ));

    public static final List<ScanPreset> SCAN_PRESETS = Collections.unmodifiableList(Arrays.asList(
            new ScanPreset("patrol_all", "ALL DRONE BANDS (433M-5.9G Patrol)", Arrays.asList(
                    new BandRange("433M Ctrl", 428, 444, false),
                    new BandRange("868/915M Ctrl", 862, 930, false),
                    new BandRange("1.2-1.4G FPV", 1080, 1450, true),
                    new BandRange("2.4G ISM/OcuSync", 2400, 2484, true),
                    new BandRange("3.3G Tactical", 3320, 3480, true),
                    new BandRange("5.2G OcuSync", 5150, 5330, false),
                    new BandRange("5.8G FPV", 5645, 5945, true)
            )),
            new ScanPreset("fpv58", "5.8 GHz FPV (5645-5945)", 5645, 5945, true),
            new ScanPreset("wide58", "5.8 GHz Wide (5330-5990)", 5330, 5990, true),
            new ScanPreset("band52", "5.2 GHz OcuSync (5150-5350)", 5150, 5350, false),
            new ScanPreset("band33", "3.3 GHz Tactical (3310-3490)", 3310, 3490, true),
            new ScanPreset("band24", "2.4 GHz Drone/ISM (2390-2490)", 2390, 2490, true),
            new ScanPreset("band12", "1.2-1.4 GHz FPV (1070-1460)", 1070, 1460, true),
            new ScanPreset("band900", "868/915 MHz ELRS/CRSF (860-935)", 860, 935, false),
            new ScanPreset("band433", "433 MHz Control (420-450)", 420, 450, false),
            new ScanPreset("full_100_6g", "Full 100M-6G Wide (Slow)", Arrays.asList(
                    new BandRange("100-500M", 100, 500, false),
                    new BandRange("800-1000M", 800, 1000, false),
                    new BandRange("1080-1500M", 1080, 1500, true),
                    new BandRange("2350-2550M", 2350, 2550, true),
                    new BandRange("3300-3500M", 3300, 3500, true),
                    new BandRange("4900-6000M", 4900, 6000, true)
            ))
    ));

    private static final List<Channel> ALL_SORTED;
    private static final Map<String, List<Channel>> BY_BAND;

    static {
        List<Channel> all = new ArrayList<>();
        Map<String, List<Channel>> byBand = new LinkedHashMap<>();
        for (Band b : BANDS) {
            List<Channel> list = new ArrayList<>();
            for (int i = 0; i < b.freqsMhz.length; i++) {
                Channel c = new Channel(b.code + (i + 1), b.code, b.name, b.freqsMhz[i]);
                all.add(c);
                list.add(c);
            }
            byBand.put(b.code, Collections.unmodifiableList(list));
        }
        all.sort(Comparator.comparingInt((Channel c) -> c.mhz).thenComparing(c -> c.name));
        ALL_SORTED = Collections.unmodifiableList(all);
        BY_BAND = Collections.unmodifiableMap(byBand);
    }

    private Channels() {}

    public static List<Channel> all() {
        return ALL_SORTED;
    }

    public static List<Channel> forBand(String bandCode) {
        List<Channel> list = BY_BAND.get(bandCode);
        return list != null ? list : Collections.emptyList();
    }

    public static Channel nearest(double freqMhz, double maxDistanceMhz) {
        Channel best = null;
        double bestDist = Double.MAX_VALUE;
        for (Channel ch : ALL_SORTED) {
            double d = Math.abs(ch.mhz - freqMhz);
            if (d <= maxDistanceMhz && d < bestDist) {
                best = ch;
                bestDist = d;
            }
        }
        return best;
    }
}
