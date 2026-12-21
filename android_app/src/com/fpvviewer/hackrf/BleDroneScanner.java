package com.fpvviewer.hackrf;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Build;
import android.os.ParcelUuid;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Passive BLE Remote ID (0xFFFA) and drone signature scanner,
 * modeled after OffGridPete/Fieldwatch BleRadio.kt (MIT License).
 */
public final class BleDroneScanner {
    private static final ParcelUuid UUID_ODID =
            ParcelUuid.fromString("0000fffa-0000-1000-8000-00805f9b34fb");

    public interface Listener {
        void onRemoteId(String mac, String name, int rssi, OpenDroneIdParser.Decoded decoded);
        void onSignature(String mac, String name, String maker, int rssi);
        void onStatus(String message);
    }

    private final Context context;
    private final Listener listener;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private BluetoothLeScanner scanner;
    public volatile long packetsSeen = 0;
    public volatile String lastSeenDevice = "";

    private final ScanCallback callback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            handleResult(result);
        }

        @Override
        public void onBatchScanResults(List<ScanResult> results) {
            if (results == null) return;
            for (ScanResult r : results) handleResult(r);
        }

        @Override
        public void onScanFailed(int errorCode) {
            if (errorCode != SCAN_FAILED_ALREADY_STARTED) {
                running.set(false);
                listener.onStatus("BLE scan error code " + errorCode);
            }
        }
    };

    public BleDroneScanner(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    public boolean isRunning() {
        return running.get();
    }

    public boolean start() {
        if (running.get()) return true;
        try {
            BluetoothManager bm = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = (bm != null) ? bm.getAdapter() : null;
            if (adapter == null || !adapter.isEnabled()) {
                listener.onStatus("BLE radar skipped: Bluetooth is OFF.");
                return false;
            }
            scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) {
                listener.onStatus("BLE scanner unavailable.");
                return false;
            }
            // Empty ScanFilter (not null list) keeps scanning alive with screen off on Samsung devices
            List<ScanFilter> filters = Collections.singletonList(new ScanFilter.Builder().build());
            ScanSettings.Builder sb = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY);
            if (Build.VERSION.SDK_INT >= 26) {
                sb.setLegacy(false); // include BLE 5 Coded PHY / Extended Advertising Remote ID!
            }
            scanner.startScan(filters, sb.build(), callback);
            running.set(true);
            listener.onStatus("BLE Remote ID scanner active (0xFFFA + BLE 5 Long Range).");
            return true;
        } catch (SecurityException se) {
            listener.onStatus("BLE permission missing: " + se.getMessage());
            return false;
        } catch (Exception e) {
            listener.onStatus("BLE start error: " + e.getMessage());
            return false;
        }
    }

    public void stop() {
        if (!running.getAndSet(false)) return;
        try {
            if (scanner != null) scanner.stopScan(callback);
        } catch (Exception ignored) {}
        scanner = null;
    }

    private void handleResult(ScanResult res) {
        if (res == null) return;
        ScanRecord rec = res.getScanRecord();
        if (rec == null) return;
        String mac = (res.getDevice() != null) ? res.getDevice().getAddress() : "";
        String name = rec.getDeviceName();
        int rssi = res.getRssi();
        packetsSeen++;
        if (name != null && !name.isEmpty()) lastSeenDevice = name + " (" + rssi + " dBm)";
        else if (!mac.isEmpty()) lastSeenDevice = mac + " (" + rssi + " dBm)";

        // 1. Check ASTM F3411 / OpenDroneID Service Data UUID 0xFFFA
        byte[] odidData = rec.getServiceData(UUID_ODID);
        if (odidData == null) {
            Map<ParcelUuid, byte[]> map = rec.getServiceData();
            if (map != null) {
                for (Map.Entry<ParcelUuid, byte[]> e : map.entrySet()) {
                    String u = e.getKey().toString().toUpperCase();
                    if (u.startsWith("0000FFFA")) {
                        odidData = e.getValue();
                        break;
                    }
                }
            }
        }
        if (odidData != null) {
            OpenDroneIdParser.Decoded dec = OpenDroneIdParser.parseBleServiceData(odidData);
            if (dec != null) {
                listener.onRemoteId(mac, name, rssi, dec);
                return;
            }
        }

        // 2. Fallback: drone MAC OUI or BLE device name signature
        String maker = DroneSignatureMatcher.match(mac, name);
        if (maker != null) {
            listener.onSignature(mac, name, maker, rssi);
        }
    }
}
