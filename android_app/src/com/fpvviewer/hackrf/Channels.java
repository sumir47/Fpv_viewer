package com.fpvviewer.hackrf;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Published analog FPV channel plans (MHz), ported from fpvv/channels.py.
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

    public static final List<Band> BANDS = Collections.unmodifiableList(Arrays.asList(
            new Band("R", "Raceband", new int[]{5658, 5695, 5732, 5769, 5806, 5843, 5880, 5917}),
            new Band("A", "Band A", new int[]{5865, 5845, 5825, 5805, 5785, 5765, 5745, 5725}),
            new Band("B", "Band B", new int[]{5733, 5752, 5771, 5790, 5809, 5828, 5847, 5866}),
            new Band("E", "Band E", new int[]{5705, 5685, 5665, 5645, 5885, 5905, 5925, 5945}),
            new Band("F", "Fatshark / Airwave", new int[]{5740, 5760, 5780, 5800, 5820, 5840, 5860, 5880}),
            new Band("L", "Low race", new int[]{5362, 5399, 5436, 5473, 5510, 5547, 5584, 5621})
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
