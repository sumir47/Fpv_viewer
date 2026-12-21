package com.fpvviewer.hackrf;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Passive Wi-Fi Beacon Remote ID (Vendor IE 221, OUI FA:0B:BC, type 0x0D)
 * and drone OUI/SSID scanner, modeled after OffGridPete/Fieldwatch WifiRadio.kt
 * and WifiIeParser.kt (MIT License).
 */
public final class WifiDroneScanner {
    private static final long POLL_INTERVAL_MS = 10_000L; // respectful of Android scan throttling

    public interface Listener {
        void onRemoteId(String bssid, String ssid, int freqMhz, int rssi, OpenDroneIdParser.Decoded decoded);
        void onSignature(String bssid, String ssid, String maker, int freqMhz, int rssi);
        void onStatus(String message);
    }

    private final Context context;
    private final Listener listener;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean running = new AtomicBoolean(false);
    private WifiManager wifiManager;
    private boolean receiverRegistered = false;
    public volatile int lastApCount = 0;
    public volatile long scansCompleted = 0;

    private final BroadcastReceiver scanReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            if (running.get()) {
                inspectLatestResults();
            }
        }
    };

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            if (!running.get()) return;
            inspectLatestResults();
            try {
                if (wifiManager != null && wifiManager.isWifiEnabled()) {
                    wifiManager.startScan();
                }
            } catch (Exception ignored) {}
            handler.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    public WifiDroneScanner(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    public boolean isRunning() {
        return running.get();
    }

    public boolean start() {
        if (running.get()) return true;
        wifiManager = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
        if (wifiManager == null) {
            listener.onStatus("Wi-Fi service unavailable.");
            return false;
        }
        if (!wifiManager.isWifiEnabled()) {
            listener.onStatus("Wi-Fi radar skipped: Wi-Fi is OFF.");
            return false;
        }
        try {
            IntentFilter f = new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(scanReceiver, f, Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(scanReceiver, f);
            }
            receiverRegistered = true;
            running.set(true);
            handler.post(pollTask);
            listener.onStatus("Wi-Fi Remote ID & signature scanner active (Vendor IE FA:0B:BC).");
            return true;
        } catch (Exception e) {
            listener.onStatus("Wi-Fi scan start error: " + e.getMessage());
            return false;
        }
    }

    public void stop() {
        running.set(false);
        handler.removeCallbacks(pollTask);
        if (receiverRegistered) {
            try { context.unregisterReceiver(scanReceiver); } catch (Exception ignored) {}
            receiverRegistered = false;
        }
    }

    private void inspectLatestResults() {
        if (wifiManager == null) return;
        List<ScanResult> results;
        try {
            results = wifiManager.getScanResults();
        } catch (SecurityException se) {
            listener.onStatus("Wi-Fi scan needs Location permission.");
            return;
        } catch (Exception e) {
            return;
        }
        if (results == null) return;
        lastApCount = results.size();
        scansCompleted++;

        for (ScanResult sr : results) {
            if (sr == null) continue;
            String bssid = sr.BSSID != null ? sr.BSSID : "";
            String ssid = sr.SSID != null ? sr.SSID : "";
            int freq = sr.frequency;
            int rssi = sr.level;

            boolean matchedRid = false;
            if (Build.VERSION.SDK_INT >= 30) {
                try {
                    List<ScanResult.InformationElement> ies = sr.getInformationElements();
                    if (ies != null) {
                        for (ScanResult.InformationElement ie : ies) {
                            if (ie.getId() != 221) continue; // Vendor Specific IE
                            ByteBuffer bb = ie.getBytes();
                            if (bb == null || bb.remaining() < 4) continue;
                            byte[] bytes = new byte[bb.remaining()];
                            bb.get(bytes);
                            String oui = String.format(Locale.US, "%02X:%02X:%02X",
                                    bytes[0] & 0xFF, bytes[1] & 0xFF, bytes[2] & 0xFF);
                            int type = bytes[3] & 0xFF;
                            if (OpenDroneIdParser.WIFI_OUI.equals(oui)
                                    && type == OpenDroneIdParser.WIFI_TYPE
                                    && bytes.length > 4) {
                                byte[] payload = new byte[bytes.length - 4];
                                System.arraycopy(bytes, 4, payload, 0, payload.length);
                                OpenDroneIdParser.Decoded dec = OpenDroneIdParser.parseWifiVendorPayload(payload);
                                if (dec != null) {
                                    listener.onRemoteId(bssid, ssid, freq, rssi, dec);
                                    matchedRid = true;
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {}
            }

            if (!matchedRid) {
                String maker = DroneSignatureMatcher.match(bssid, ssid);
                if (maker != null) {
                    listener.onSignature(bssid, ssid, maker, freq, rssi);
                }
            }
        }
    }
}
