"""
channels.py

The published analog FPV channel plans (MHz). Analog video transmitters sit on
these fixed frequencies, which is what lets a scan label a peak as "R8" and lets
you pick a channel by name instead of typing a frequency.
"""

BANDS = {
    "A": ("Band A", (5865, 5845, 5825, 5805, 5785, 5765, 5745, 5725)),
    "B": ("Band B", (5733, 5752, 5771, 5790, 5809, 5828, 5847, 5866)),
    "E": ("Band E", (5705, 5685, 5665, 5645, 5885, 5905, 5925, 5945)),
    "F": ("Fatshark / Airwave", (5740, 5760, 5780, 5800, 5820, 5840, 5860, 5880)),
    "R": ("Raceband", (5658, 5695, 5732, 5769, 5806, 5843, 5880, 5917)),
    "L": ("Low race", (5362, 5399, 5436, 5473, 5510, 5547, 5584, 5621)),
}


def all_channels():
    """[{name, band, band_name, mhz}] for every channel, sorted by frequency."""
    out = []
    for code, (band_name, freqs) in BANDS.items():
        for i, mhz in enumerate(freqs, start=1):
            out.append({"name": f"{code}{i}", "band": code, "band_name": band_name, "mhz": mhz})
    return sorted(out, key=lambda c: (c["mhz"], c["name"]))


def nearest(freq_mhz: float, max_distance_mhz: float = 4.0):
    """The closest named channel, or None if none is within max_distance_mhz.

    Several bands share frequencies (5880 is both F8 and R7), so the first
    match by name wins; the frequency is what matters for tuning.
    """
    best = None
    for ch in all_channels():
        d = abs(ch["mhz"] - freq_mhz)
        if d <= max_distance_mhz and (best is None or d < best[1]):
            best = (ch, d)
    return best[0] if best else None
