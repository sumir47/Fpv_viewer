"""The HackRF tool wrappers, tested against canned tool output (no radio needed)."""

import subprocess

import pytest

from fpvv import hackrf

# hackrf_sweep prints its usage screen when it cannot open a device.
USAGE = """Usage:
\t[-h] # this help
\t[-d serial_number] # Serial number of desired HackRF
\t-r filename # output file
Output fields:
\tdate, time, hz_low, hz_high, hz_bin_width, num_samples, dB, dB, . . ."""


def test_explain_picks_the_failure_line_not_the_usage_text():
    msg = hackrf._explain("hackrf_open() failed: HackRF not found (-5)\n" + USAGE)
    assert "plugged in" in msg and "hz_low" not in msg
    assert "hz_low" not in hackrf._explain(USAGE)


def test_explain_recognises_a_busy_radio():
    msg = hackrf._explain("hackrf_open() failed: Resource busy (-1000)")
    assert "another program" in msg


def test_explain_never_returns_empty():
    assert hackrf._explain("") and hackrf._explain("\n\n")


def _fake_run(stdout="", stderr="", returncode=0):
    def run(cmd, **kw):
        return subprocess.CompletedProcess(cmd, returncode, stdout=stdout, stderr=stderr)
    return run


def test_sweep_parses_real_format_and_keeps_the_strongest_reading(monkeypatch):
    out = ("2026-09-21, 10:00:00.000000, 5645000000, 5650000000, 1000000.00, 5, -70.0, -71.0, -60.0, -72.0, -73.0\n"
           "2026-09-21, 10:00:00.100000, 5650000000, 5655000000, 1000000.00, 5, -74.0, -75.0, -50.0, -76.0, -77.0\n"
           "2026-09-21, 10:00:00.200000, 5645000000, 5650000000, 1000000.00, 5, -90.0, -90.0, -90.0, -90.0, -90.0\n")
    monkeypatch.setattr(hackrf.subprocess, "run", _fake_run(stdout=out))
    snap = hackrf.sweep(5645, 5655)
    assert snap[5647.0] == -60.0          # kept the strongest of the two readings
    assert snap[5652.0] == -50.0
    assert len(snap) == 10


def test_sweep_with_no_device_gives_a_useful_error(monkeypatch):
    monkeypatch.setattr(hackrf.subprocess, "run", _fake_run(stderr="hackrf_open() failed: HackRF not found (-5)\n" + USAGE,
                                                            returncode=1))
    with pytest.raises(hackrf.HackRFError) as exc:
        hackrf.sweep(5645, 5945)
    assert "plugged in" in str(exc.value)


def test_capture_no_device_error(monkeypatch):
    monkeypatch.setattr(hackrf.subprocess, "run", _fake_run(stderr="hackrf_open() failed: HackRF not found (-5)",
                                                            returncode=1))
    with pytest.raises(hackrf.HackRFError) as exc:
        hackrf.capture(5806e6, 20_000_000, 1_000_000, 24, 24)
    assert "plugged in" in str(exc.value)


def test_serial_parsing_ignores_all_zero_entries(monkeypatch):
    info = ("hackrf_info version: 2024.02.1\nFound HackRF\nIndex: 0\nSerial number: 0000000000000000a32868dc33327147\n"
            "Found HackRF\nIndex: 1\nSerial number: 0000000000000000a32868dc33526647\n"
            "Serial number: 00000000000000000000000000000000\n")
    monkeypatch.setattr(hackrf.shutil, "which", lambda name: "x")
    monkeypatch.setattr(hackrf.subprocess, "run", _fake_run(stdout=info))
    assert hackrf.list_serials() == ["0000000000000000a32868dc33327147", "0000000000000000a32868dc33526647"]
