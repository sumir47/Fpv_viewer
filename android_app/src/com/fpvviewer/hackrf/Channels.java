package com.fpvviewer.hackrf;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Multi-band analog FPV & tactical video channel plans (1.2 GHz - 6.0 GHz).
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

    public static final class ScanPreset {
        public final String id;
        public final String label;
        public final int startMhz;
        public final int endMhz;

        public ScanPreset(String id, String label, int startMhz, int endMhz) {
            this.id = id;
            this.label = label;
            this.startMhz = startMhz;
            this.endMhz = endMhz;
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
            new Band("4G", "4.9-5.2G Band", new int[]{4990, 5020, 5050, 5080, 5110, 5140, 5170, 5200}),
            new Band("3G", "3.3G Tactical", new int[]{3330, 3350, 3370, 3390, 3410, 3430, 3450, 3470}),
            new Band("2G", "2.4G Analog", new int[]{2370, 2390, 2410, 2430, 2450, 2470, 2490, 2510}),
            new Band("1G", "1.2-1.3G Long", new int[]{1080, 1120, 1160, 1200, 1240, 1258, 1280, 1320, 1360})
    ));

    public static final List<ScanPreset> SCAN_PRESETS = Collections.unmodifiableList(Arrays.asList(
            new ScanPreset("fpv58", "5.8 GHz FPV (5645-5945)", 5645, 5945),
            new ScanPreset("wide58", "5.8 GHz Wide (5330-5990)", 5330, 5990),
            new ScanPreset("band49", "4.9 GHz (4980-5220)", 4980, 5220),
            new ScanPreset("band33", "3.3 GHz (3310-3490)", 3310, 3490),
            new ScanPreset("band24", "2.4 GHz (2360-2520)", 2360, 2520),
            new ScanPreset("band12", "1.2-1.3 GHz (1070-1370)", 1070, 1370)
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
