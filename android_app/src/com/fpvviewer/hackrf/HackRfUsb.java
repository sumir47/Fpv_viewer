package com.fpvviewer.hackrf;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.hardware.usb.UsbRequest;
import android.os.Build;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java HackRF One USB Host driver using Android's UsbManager directly.
 * Uses an asynchronous multi-URB UsbRequest ring queue so 20 MSPS (40 MB/s)
 * streams continuously without dropping packets between transfers.
 */
public final class HackRfUsb {
    public static final int VID_GREAT_SCOTT = 0x1D50;
    public static final int PID_HACKRF_JAWBREAKER = 0x604B;
    public static final int PID_HACKRF_ONE = 0x6089;
    public static final int PID_RAD1O = 0xCC15;

    public static final String ACTION_USB_PERMISSION = "com.fpvviewer.hackrf.USB_PERMISSION";

    // libhackrf USB vendor request codes
    private static final int REQ_SET_TRANSCEIVER_MODE = 1;
    private static final int REQ_SAMPLE_RATE_SET = 6;
    private static final int REQ_BASEBAND_FILTER_BANDWIDTH_SET = 7;
    private static final int REQ_BOARD_ID_READ = 14;
    private static final int REQ_VERSION_STRING_READ = 15;
    private static final int REQ_SET_FREQ = 16;
    private static final int REQ_AMP_ENABLE = 17;
    private static final int REQ_BOARD_PARTID_SERIALNO_READ = 18;
    private static final int REQ_SET_LNA_GAIN = 19;
    private static final int REQ_SET_VGA_GAIN = 20;

    private static final int TRANSCEIVER_MODE_OFF = 0;
    private static final int TRANSCEIVER_MODE_RECEIVE = 1;

    private static final int REQ_TYPE_OUT = UsbConstants.USB_DIR_OUT
            | UsbConstants.USB_TYPE_VENDOR | 0x00;
    private static final int REQ_TYPE_IN = UsbConstants.USB_DIR_IN
            | UsbConstants.USB_TYPE_VENDOR | 0x00;

    private static final int TIMEOUT_MS = 1000;
    public static final int BULK_CHUNK_BYTES = 262144;

    // Async URB pool: 16 x 128 KB (2 MB in-flight) on Android 9+, 32 x 16 KB on older Android
    private static final int ASYNC_BUF_BYTES = (Build.VERSION.SDK_INT >= 28) ? 131072 : 16384;
    private static final int ASYNC_QUEUE_DEPTH = (Build.VERSION.SDK_INT >= 28) ? 16 : 32;

    // MAX2837 supported baseband filter bandwidths (Hz)
    private static final int[] MAX2837_BW_HZ = {
            1_750_000, 2_500_000, 3_500_000, 5_000_000, 5_500_000, 6_000_000,
            7_000_000, 8_000_000, 9_000_000, 10_000_000, 12_000_000, 14_000_000,
            15_000_000, 20_000_000, 24_000_000, 28_000_000
    };

    public interface StreamListener {
        void onSamples(byte[] iqBytes, int length);
        void onError(String message);
    }

    private final UsbManager usbManager;
    private UsbDevice device;
    private UsbDeviceConnection connection;
    private UsbInterface usbInterface;
    private UsbEndpoint inEndpoint;
    private volatile boolean streaming = false;
    private Thread rxThread;

    public volatile int boardId = -1;
    public volatile String boardName = "Unknown";
    public volatile String firmwareVersion = "";
    public volatile String serialNumber = "";
    public volatile double measuredMsps = 0.0;
    public volatile long totalBytes = 0;
    public volatile long readErrors = 0;

    public HackRfUsb(Context context) {
        this.usbManager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
    }

    public static boolean isHackRf(UsbDevice dev) {
        if (dev == null) return false;
        if (dev.getVendorId() != VID_GREAT_SCOTT) return false;
        int pid = dev.getProductId();
        return pid == PID_HACKRF_ONE || pid == PID_HACKRF_JAWBREAKER || pid == PID_RAD1O;
    }

    public UsbDevice findDevice() {
        for (UsbDevice dev : usbManager.getDeviceList().values()) {
            if (isHackRf(dev)) {
                return dev;
            }
        }
        return null;
    }

    public boolean hasPermission(UsbDevice dev) {
        return dev != null && usbManager.hasPermission(dev);
    }

    public void requestPermission(Context context, UsbDevice dev) {
        Intent intent = new Intent(ACTION_USB_PERMISSION);
        intent.setPackage(context.getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) {
            flags |= PendingIntent.FLAG_MUTABLE;
        }
        PendingIntent pi = PendingIntent.getBroadcast(context, 0, intent, flags);
        usbManager.requestPermission(dev, pi);
    }

    public boolean isOpen() {
        return connection != null && inEndpoint != null;
    }

    public synchronized void open(UsbDevice dev) {
        close();
        if (dev == null) {
            throw new IllegalStateException("No HackRF USB device found");
        }
        if (!usbManager.hasPermission(dev)) {
            throw new IllegalStateException("USB permission not granted yet");
        }
        UsbDeviceConnection conn = usbManager.openDevice(dev);
        if (conn == null) {
            throw new IllegalStateException("UsbManager.openDevice returned null");
        }
        UsbInterface iface = null;
        UsbEndpoint epIn = null;
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface cand = dev.getInterface(i);
            for (int e = 0; e < cand.getEndpointCount(); e++) {
                UsbEndpoint ep = cand.getEndpoint(e);
                if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK
                        && ep.getDirection() == UsbConstants.USB_DIR_IN) {
                    iface = cand;
                    epIn = ep;
                    break;
                }
            }
            if (epIn != null) break;
        }
        if (iface == null || epIn == null) {
            conn.close();
            throw new IllegalStateException("Could not find HackRF bulk IN endpoint");
        }
        if (!conn.claimInterface(iface, true)) {
            conn.close();
            throw new IllegalStateException("Failed to claim USB interface 0 (busy?)");
        }
        this.device = dev;
        this.connection = conn;
        this.usbInterface = iface;
        this.inEndpoint = epIn;

        readDeviceInfo();
        setTransceiverMode(TRANSCEIVER_MODE_OFF);
    }

    public synchronized void close() {
        stopRx();
        if (connection != null) {
            try {
                connection.controlTransfer(REQ_TYPE_OUT, REQ_SET_TRANSCEIVER_MODE,
                        TRANSCEIVER_MODE_OFF, 0, null, 0, 200);
            } catch (Exception ignored) {}
            try {
                if (usbInterface != null) {
                    connection.releaseInterface(usbInterface);
                }
            } catch (Exception ignored) {}
            try {
                connection.close();
            } catch (Exception ignored) {}
        }
        connection = null;
        usbInterface = null;
        inEndpoint = null;
        device = null;
    }

    private void readDeviceInfo() {
        byte[] idBuf = new byte[1];
        if (connection.controlTransfer(REQ_TYPE_IN, REQ_BOARD_ID_READ, 0, 0, idBuf, 1, TIMEOUT_MS) == 1) {
            boardId = idBuf[0] & 0xFF;
            switch (boardId) {
                case 0: boardName = "Jellybean"; break;
                case 1: boardName = "Jawbreaker"; break;
                case 2: boardName = "HackRF One"; break;
                case 3: boardName = "rad1o"; break;
                case 4: boardName = "HackRF One r9"; break;
                default: boardName = "HackRF (ID " + boardId + ")"; break;
            }
        }
        byte[] verBuf = new byte[255];
        int verLen = connection.controlTransfer(REQ_TYPE_IN, REQ_VERSION_STRING_READ, 0, 0, verBuf, verBuf.length, TIMEOUT_MS);
        if (verLen > 0) {
            firmwareVersion = new String(verBuf, 0, verLen, StandardCharsets.US_ASCII).trim();
        }
        byte[] snBuf = new byte[24];
        int snLen = connection.controlTransfer(REQ_TYPE_IN, REQ_BOARD_PARTID_SERIALNO_READ, 0, 0, snBuf, snBuf.length, TIMEOUT_MS);
        if (snLen == 24) {
            ByteBuffer bb = ByteBuffer.wrap(snBuf).order(ByteOrder.LITTLE_ENDIAN);
            bb.getInt();
            bb.getInt();
            int s0 = bb.getInt();
            int s1 = bb.getInt();
            int s2 = bb.getInt();
            int s3 = bb.getInt();
            serialNumber = String.format(Locale.US, "%08x%08x%08x%08x", s0, s1, s2, s3);
        }
    }

    public static int computeBasebandFilterBwRoundDown(int targetBwHz) {
        int chosen = MAX2837_BW_HZ[0];
        for (int bw : MAX2837_BW_HZ) {
            if (bw >= targetBwHz) {
                break;
            }
            chosen = bw;
        }
        return chosen;
    }

    public synchronized void setSampleRate(int sampleRateHz) {
        ensureOpen();
        ByteBuffer bb = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(sampleRateHz);
        bb.putInt(1);
        byte[] payload = bb.array();
        int res = connection.controlTransfer(REQ_TYPE_OUT, REQ_SAMPLE_RATE_SET, 0, 0, payload, 8, TIMEOUT_MS);
        if (res != 8) {
            throw new IllegalStateException("setSampleRate failed (rc=" + res + ")");
        }
        int bw = computeBasebandFilterBwRoundDown((int) (sampleRateHz * 0.75));
        setBasebandFilterBandwidth(bw);
    }

    public synchronized void setBasebandFilterBandwidth(int bandwidthHz) {
        ensureOpen();
        int wValue = bandwidthHz & 0xFFFF;
        int wIndex = (bandwidthHz >>> 16) & 0xFFFF;
        int res = connection.controlTransfer(REQ_TYPE_OUT, REQ_BASEBAND_FILTER_BANDWIDTH_SET,
                wValue, wIndex, null, 0, TIMEOUT_MS);
        if (res < 0) {
            throw new IllegalStateException("setBasebandFilterBandwidth failed (rc=" + res + ")");
        }
    }

    public synchronized void setFrequency(long freqHz) {
        ensureOpen();
        long mhz = freqHz / 1_000_000L;
        long rem = freqHz - mhz * 1_000_000L;
        ByteBuffer bb = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt((int) mhz);
        bb.putInt((int) rem);
        byte[] payload = bb.array();
        int res = connection.controlTransfer(REQ_TYPE_OUT, REQ_SET_FREQ, 0, 0, payload, 8, TIMEOUT_MS);
        if (res != 8) {
            throw new IllegalStateException("setFrequency failed (rc=" + res + ")");
        }
    }

    public synchronized void setLnaGain(int db) {
        ensureOpen();
        int val = Math.max(0, Math.min(40, (db / 8) * 8));
        byte[] ret = new byte[1];
        int res = connection.controlTransfer(REQ_TYPE_IN, REQ_SET_LNA_GAIN, 0, val, ret, 1, TIMEOUT_MS);
        if (res != 1 || ret[0] == 0) {
            throw new IllegalStateException("setLnaGain(" + val + ") failed (rc=" + res + ")");
        }
    }

    public synchronized void setVgaGain(int db) {
        ensureOpen();
        int val = Math.max(0, Math.min(62, (db / 2) * 2));
        byte[] ret = new byte[1];
        int res = connection.controlTransfer(REQ_TYPE_IN, REQ_SET_VGA_GAIN, 0, val, ret, 1, TIMEOUT_MS);
        if (res != 1 || ret[0] == 0) {
            throw new IllegalStateException("setVgaGain(" + val + ") failed (rc=" + res + ")");
        }
    }

    public synchronized void setAmpEnable(boolean enabled) {
        ensureOpen();
        int res = connection.controlTransfer(REQ_TYPE_OUT, REQ_AMP_ENABLE, enabled ? 1 : 0, 0, null, 0, TIMEOUT_MS);
        if (res < 0) {
            throw new IllegalStateException("setAmpEnable failed (rc=" + res + ")");
        }
    }

    private void setTransceiverMode(int mode) {
        if (connection == null) return;
        int res = connection.controlTransfer(REQ_TYPE_OUT, REQ_SET_TRANSCEIVER_MODE, mode, 0, null, 0, TIMEOUT_MS);
        if (res < 0) {
            throw new IllegalStateException("setTransceiverMode(" + mode + ") failed (rc=" + res + ")");
        }
    }

    public synchronized void startRx(final StreamListener listener) {
        ensureOpen();
        stopRx();
        setTransceiverMode(TRANSCEIVER_MODE_RECEIVE);
        streaming = true;
        totalBytes = 0;
        readErrors = 0;
        measuredMsps = 0.0;

        rxThread = new Thread(() -> runAsyncLoop(listener), "hackrf-usb-rx");
        rxThread.setPriority(Thread.MAX_PRIORITY);
        rxThread.start();
    }

    private void runAsyncLoop(final StreamListener listener) {
        UsbDeviceConnection conn = this.connection;
        UsbEndpoint ep = this.inEndpoint;
        if (conn == null || ep == null) return;

        List<UsbRequest> pool = new ArrayList<>(ASYNC_QUEUE_DEPTH);
        boolean asyncOk = true;
        try {
            for (int i = 0; i < ASYNC_QUEUE_DEPTH; i++) {
                UsbRequest req = new UsbRequest();
                if (!req.initialize(conn, ep)) {
                    asyncOk = false;
                    break;
                }
                ByteBuffer buf = ByteBuffer.allocateDirect(ASYNC_BUF_BYTES);
                req.setClientData(buf);
                boolean queued = (Build.VERSION.SDK_INT >= 26)
                        ? req.queue(buf)
                        : req.queue(buf, ASYNC_BUF_BYTES);
                if (!queued) {
                    req.close();
                    asyncOk = false;
                    break;
                }
                pool.add(req);
            }
        } catch (Exception e) {
            asyncOk = false;
        }

        if (!asyncOk || pool.isEmpty()) {
            for (UsbRequest r : pool) {
                try { r.cancel(); r.close(); } catch (Exception ignored) {}
            }
            runSyncFallbackLoop(listener);
            return;
        }

        byte[] copyBuf = new byte[ASYNC_BUF_BYTES];
        long winStartNs = System.nanoTime();
        long winBytes = 0;
        int consecutiveErrors = 0;

        try {
            while (streaming) {
                UsbRequest done;
                try {
                    if (Build.VERSION.SDK_INT >= 26) {
                        done = conn.requestWait(1000);
                    } else {
                        done = conn.requestWait();
                    }
                } catch (Exception e) {
                    if (!streaming) break;
                    readErrors++;
                    consecutiveErrors++;
                    if (consecutiveErrors >= 5) {
                        listener.onError("USB requestWait failed: " + e.getMessage());
                        break;
                    }
                    continue;
                }
                if (done == null) {
                    if (!streaming) break;
                    readErrors++;
                    consecutiveErrors++;
                    if (consecutiveErrors >= 5) {
                        listener.onError("USB stream timed out x5. Check OTG cable or power.");
                        break;
                    }
                    continue;
                }
                Object cd = done.getClientData();
                if (!(cd instanceof ByteBuffer)) {
                    continue;
                }
                ByteBuffer buf = (ByteBuffer) cd;
                int n = buf.position();
                if (n > 0) {
                    consecutiveErrors = 0;
                    buf.flip();
                    if (n > copyBuf.length) {
                        copyBuf = new byte[n];
                    }
                    buf.get(copyBuf, 0, n);
                    // Re-queue immediately so the kernel USB stack stays full before invoking listener!
                    buf.clear();
                    boolean requeued = (Build.VERSION.SDK_INT >= 26)
                            ? done.queue(buf)
                            : done.queue(buf, ASYNC_BUF_BYTES);
                    if (!requeued && streaming) {
                        readErrors++;
                    }
                    totalBytes += n;
                    winBytes += n;
                    long now = System.nanoTime();
                    double dt = (now - winStartNs) * 1e-9;
                    if (dt >= 0.5) {
                        measuredMsps = (winBytes / 2.0) / dt / 1e6;
                        winBytes = 0;
                        winStartNs = now;
                    }
                    listener.onSamples(copyBuf, n);
                } else {
                    buf.clear();
                    if (streaming) {
                        if (Build.VERSION.SDK_INT >= 26) done.queue(buf);
                        else done.queue(buf, ASYNC_BUF_BYTES);
                    }
                }
            }
        } finally {
            for (UsbRequest r : pool) {
                try { r.cancel(); } catch (Exception ignored) {}
                try { r.close(); } catch (Exception ignored) {}
            }
        }
    }

    private void runSyncFallbackLoop(final StreamListener listener) {
        byte[] buf = new byte[BULK_CHUNK_BYTES];
        long winStartNs = System.nanoTime();
        long winBytes = 0;
        int consecutiveErrors = 0;
        while (streaming) {
            UsbDeviceConnection conn = this.connection;
            UsbEndpoint ep = this.inEndpoint;
            if (conn == null || ep == null) break;
            int n = conn.bulkTransfer(ep, buf, buf.length, 1000);
            if (n > 0) {
                consecutiveErrors = 0;
                totalBytes += n;
                winBytes += n;
                long now = System.nanoTime();
                double dt = (now - winStartNs) * 1e-9;
                if (dt >= 0.5) {
                    measuredMsps = (winBytes / 2.0) / dt / 1e6;
                    winBytes = 0;
                    winStartNs = now;
                }
                listener.onSamples(buf, n);
            } else {
                if (!streaming) break;
                readErrors++;
                consecutiveErrors++;
                if (consecutiveErrors >= 5) {
                    listener.onError("USB bulk transfer failed (" + n + ") x5. Check OTG cable or power.");
                    break;
                }
            }
        }
    }

    public synchronized void stopRx() {
        streaming = false;
        Thread t = rxThread;
        rxThread = null;
        if (t != null) {
            try {
                t.join(1500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        if (connection != null) {
            try {
                setTransceiverMode(TRANSCEIVER_MODE_OFF);
            } catch (Exception ignored) {}
        }
        measuredMsps = 0.0;
    }

    /**
     * Synchronous burst capture for BandScanner (device must already be open and not streaming).
     * Flushes initial tuning transient (~64 KB) then reads `numSamples * 2` bytes.
     */
    public synchronized int captureBurst(long freqHz, int sampleRateHz, int lnaDb, int vgaDb,
                                         byte[] outBuf, int numSamples) {
        ensureOpen();
        if (streaming) {
            throw new IllegalStateException("Cannot captureBurst while streaming RX");
        }
        setSampleRate(sampleRateHz);
        setFrequency(freqHz);
        setLnaGain(lnaDb);
        setVgaGain(vgaDb);
        setTransceiverMode(TRANSCEIVER_MODE_RECEIVE);
        int wantBytes = Math.min(outBuf.length, numSamples * 2);
        int gotTotal = 0;
        try {
            byte[] flush = new byte[65536];
            connection.bulkTransfer(inEndpoint, flush, flush.length, 400);
            byte[] chunk = new byte[65536];
            long deadline = System.currentTimeMillis() + 1500;
            while (gotTotal < wantBytes && System.currentTimeMillis() < deadline) {
                int n = connection.bulkTransfer(inEndpoint, chunk,
                        Math.min(chunk.length, wantBytes - gotTotal), 400);
                if (n > 0) {
                    System.arraycopy(chunk, 0, outBuf, gotTotal, n);
                    gotTotal += n;
                } else {
                    break;
                }
            }
        } finally {
            try {
                setTransceiverMode(TRANSCEIVER_MODE_OFF);
            } catch (Exception ignored) {}
        }
        return gotTotal;
    }

    private void ensureOpen() {
        if (connection == null || inEndpoint == null) {
            throw new IllegalStateException("HackRF is not open");
        }
    }
}
