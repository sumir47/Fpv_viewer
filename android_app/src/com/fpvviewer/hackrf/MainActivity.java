package com.fpvviewer.hackrf;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * FPV HackRF v2.0 (Field-Hardened)
 * - Foreground service + wake lock (survives screen lock / backgrounding)
 * - USB watchdog & auto-recovery on disconnect / stall
 * - Multi-band presets (1.2G / 2.4G / 3.3G / 4.9G / 5.8G / 5.9-6.0G)
 * - Band scanner with FFT peak finder & analog video verification
 * - Hardware H.264 MP4 DVR with 5-minute segments, UTC OSD burn-in & JSON sidecar
 * - Live RSSI + 30-second trend graph, fullscreen immersive mode, NVG red-light mode
 * - Battery/thermal monitor, EMCON check, rotating session log, and wipe captures
 */
public class MainActivity extends Activity {
    private static final String PREFS = "fpv_hackrf_v2";
    private static final int REQ_RADAR_PERMS = 2047;
    private static final int[] SAMPLE_RATES = {20_000_000, 16_000_000, 10_000_000};
    private static final String[] SAMPLE_RATE_LABELS = {"20 MSPS", "16 MSPS", "10 MSPS"};
    private static final String[] STD_LABELS = {"Auto", "PAL", "NTSC"};
    private static final String[] ALERT_MODES = {"Vib Only", "Sound+Vib", "Silent"};

    private static final double TARGET_RMS_MIN = 12.0;
    private static final double TARGET_RMS_MAX = 60.0;
    private static final double CLIP_LIMIT = 0.005;
    private static final double NORM_ALPHA = 0.25;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private HackRfUsb hackRf;
    private SessionLogger sessionLogger;
    private VideoRecorder recorder;
    private BandScanner activeScanner;
    private DroneTracker droneTracker;
    private BleDroneScanner bleScanner;
    private WifiDroneScanner wifiScanner;
    private LocationManager locationManager;
    private volatile boolean radarEnabled = false;
    private volatile int alertMode = 0; // 0=Vib Only, 1=Sound+Vib, 2=Silent
    private volatile boolean patrolLoop = true;
    private volatile boolean autoInterceptFpv = false;
    private volatile KepyurNative kepyurEngine = null;
    private SimSource simSource;

    // Radio & operator state
    private volatile String mode = "idle"; // idle, hackrf, sim, scanning
    private volatile boolean userWantsHackRf = false;
    private volatile int reconnectBackoffMs = 1000;
    private volatile double freqMhz = 5806.0;
    private volatile int sampleRateHz = 20_000_000;
    private volatile String stdSetting = "Auto";
    private volatile String stdResolved = null;
    private volatile boolean colourEnabled = true;
    private volatile boolean combEnabled = false;
    private volatile boolean smoothLinesEnabled = true;
    private volatile boolean autoGain = true;
    private volatile int lnaGain = 24;
    private volatile int vgaGain = 24;
    private volatile boolean ampEnabled = false;
    private volatile boolean nightMode = false;
    private volatile boolean privateCaptureStore = false;
    private volatile boolean fullscreen = false;

    private volatile Double cachedOffsetHz = null;
    private volatile int frameCycles = 0;
    private Double smoothLo = null, smoothHi = null;

    // Single-owner gain synchronization (fixes dual-thread gain race)
    private final Object gainLock = new Object();
    private long lastGainStepMs = 0;

    // Decode pipeline (zero-copy triple-buffered window swap)
    private final Object windowLock = new Object();
    private byte[] captureAccum = new byte[0];
    private int capturePos = 0;
    private byte[] readyWindow = null;
    private int readyWindowLen = 0;
    private double readyWindowFs = 20_000_000.0;
    private long windowSeq = 0;
    private long readyWindowSeq = 0;
    private long lastPublishedSeq = -1;
    private final AtomicBoolean workerRunning = new AtomicBoolean(false);
    private Thread[] workerThreads = new Thread[0];
    private Bitmap boundBitmap = null;
    private long lastHudUpdateMs = 0;
    private long lastRssiUpdateMs = 0;

    // FPS tracking
    private long fpsWinStartMs = 0;
    private int fpsFrames = 0;
    private double currentFps = 0.0;

    // Display bitmap
    private Bitmap lastBitmap = null;
    private int lastBmpW = 0, lastBmpH = 0;
    private final Object bmpLock = new Object();

    // Battery / thermal
    private volatile int batteryPct = -1;
    private volatile float batteryTempC = 0f;
    private volatile String thermalLabel = "OK";
    private boolean thermalSteppedDown = false;

    // UI widgets
    private ScrollView rootScroll;
    private LinearLayout rootLayout;
    private LinearLayout headerSection, tabBar, fpvTabSection, controlsSection, radarSection, scanSection, logSection;
    private Button tabFpv, tabRadar, tabScan;
    private int activeTab = 0; // 0=FPV, 1=Fieldwatch Radar, 2=Band Scan
    private FrameLayout videoBox;
    private TextView tvTitle, tvDeviceStatus, tvEmconStatus, tvPowerStatus;
    private ImageView ivVideo;
    private TextView tvOverlayHint;
    private TextView badgeLock, badgeVsync, badgeColour, badgeStd, badgeRec;
    private TextView tvTelemetry;
    private RssiGraphView rssiGraph;
    private DroneRadarView radarView;
    private SpectrumView spectrumView;
    private TextView tvRadarTelemetry, tvRadarStatus, tvRadarAlert;
    private LinearLayout radarListBox;
    private Button btnRadarToggle;
    private Spinner spAlertMode;
    private CheckBox cbPatrolLoop, cbAutoIntercept;
    private TextView tvScanStatus;
    private LinearLayout scanResultsBox;
    private TextView tvLog;
    private ScrollView svLog;
    private Button btnStartRf, btnStartSim, btnStop, btnRec, btnSnapshot, btnScan, btnNight;
    private Spinner spBand, spChannel, spRate, spStd, spScanPreset;
    private EditText etFreq;
    private CheckBox cbColour, cbAutoGain, cbAmp, cbComb, cbSmooth, cbPrivateStore;
    private SeekBar sbLna, sbVga;
    private TextView tvLnaVal, tvVgaVal;
    private final StringBuilder logBuf = new StringBuilder();
    private boolean receiversRegistered = false;
    private boolean suppressSpinnerEvents = true;

    private final Runnable reconnectRunnable = () -> {
        if (!userWantsHackRf || !"idle".equals(mode)) return;
        UsbDevice dev = hackRf.findDevice();
        if (dev != null && hackRf.hasPermission(dev)) {
            log("Watchdog: reconnecting HackRF...");
            startHackRfInternal(dev);
        } else {
            scheduleReconnect();
        }
    };

    private final LocationListener gpsListener = new LocationListener() {
        @Override public void onLocationChanged(Location loc) {
            if (loc != null && droneTracker != null) {
                droneTracker.setPhoneLocation(loc.getLatitude(), loc.getLongitude());
                refreshRadarUi();
            }
        }
        @Override public void onStatusChanged(String p, int s, Bundle b) {}
        @Override public void onProviderEnabled(String p) {}
        @Override public void onProviderDisabled(String p) {}
    };

    private final Runnable radarSweepRunnable = new Runnable() {
        @Override
        public void run() {
            if (radarView != null && radarEnabled) {
                radarView.tickSweep();
                if (tvRadarTelemetry != null) {
                    tvRadarTelemetry.setText(String.format(Locale.US,
                            "BLE pkts: %d | WiFi APs: %d (scans %d) | Last BLE: %s",
                            bleScanner != null ? bleScanner.packetsSeen : 0,
                            wifiScanner != null ? wifiScanner.lastApCount : 0,
                            wifiScanner != null ? wifiScanner.scansCompleted : 0,
                            bleScanner != null && !bleScanner.lastSeenDevice.isEmpty()
                                    ? bleScanner.lastSeenDevice : "listening..."));
                }
                ui.postDelayed(this, 80);
            }
        }
    };

    private final Runnable healthRunnable = new Runnable() {
        @Override
        public void run() {
            updateHealthAndEmcon();
            ui.postDelayed(this, 5000);
        }
    };

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (HackRfUsb.ACTION_USB_PERMISSION.equals(action)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                if (granted && dev != null) {
                    log("USB permission granted for " + dev.getProductName());
                    startHackRfInternal(dev);
                } else {
                    userWantsHackRf = false;
                    log("USB permission DENIED by user.");
                    updateDeviceBanner();
                }
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (HackRfUsb.isHackRf(dev)) {
                    log("HackRF attached via USB.");
                    updateDeviceBanner();
                    if (userWantsHackRf && "idle".equals(mode) && hackRf.hasPermission(dev)) {
                        reconnectBackoffMs = 1000;
                        startHackRfInternal(dev);
                    }
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (HackRfUsb.isHackRf(dev)) {
                    log("HackRF detached.");
                    if ("hackrf".equals(mode)) {
                        stopStreamKeepIntent();
                        if (userWantsHackRf) {
                            log("Watchdog armed: will auto-resume when HackRF returns.");
                            scheduleReconnect();
                        }
                    }
                    updateDeviceBanner();
                }
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        sessionLogger = new SessionLogger(this);
        hackRf = new HackRfUsb(this);
        File detLog = new File(sessionLogger.getLogFile().getParentFile(), "drone_detections.jsonl");
        droneTracker = new DroneTracker(detLog);
        initDroneScanners();
        loadPrefs();
        droneTracker.loadFriendlyKeys(getSharedPreferences(PREFS, MODE_PRIVATE).getStringSet("friendly_keys", null));
        recorder = new VideoRecorder(this, privateCaptureStore);
        buildUi();
        applySavedUiSelections();
        applyThemePalette();
        registerUsbReceivers();
        updateDeviceBanner();
        updateHealthAndEmcon();
        ui.postDelayed(healthRunnable, 5000);

        if (KepyurNative.AVAILABLE) {
            log("v2.0 ready | Engine: kepyur C++20 native (720px, strips, weak-signal hold).");
        } else {
            log("v2.0 ready | Engine: Java dual-worker decoder (build in CI/Codespace for kepyur C++).");
        }
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(reconnectRunnable);
        ui.removeCallbacks(healthRunnable);
        ui.removeCallbacks(radarSweepRunnable);
        stopDroneRadar();
        userWantsHackRf = false;
        stopAll();
        FpvForegroundService.stop(this);
        if (receiversRegistered) {
            try { unregisterReceiver(usbReceiver); } catch (Exception ignored) {}
            receiversRegistered = false;
        }
        super.onDestroy();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        // Gloved hardware-button shortcuts: Volume Up/Down cycles channels in current band
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            int count = spChannel.getCount();
            if (count > 0) {
                int cur = spChannel.getSelectedItemPosition();
                int next = (keyCode == KeyEvent.KEYCODE_VOLUME_UP)
                        ? (cur + 1) % count
                        : (cur - 1 + count) % count;
                spChannel.setSelection(next);
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    private void registerUsbReceivers() {
        IntentFilter permFilter = new IntentFilter(HackRfUsb.ACTION_USB_PERMISSION);
        IntentFilter devFilter = new IntentFilter();
        devFilter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        devFilter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbReceiver, permFilter, Context.RECEIVER_NOT_EXPORTED);
            registerReceiver(usbReceiver, devFilter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(usbReceiver, permFilter);
            registerReceiver(usbReceiver, devFilter);
        }
        receiversRegistered = true;
    }

    // --------------------------------------------------------- Persistence
    private void loadPrefs() {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        freqMhz = Double.longBitsToDouble(p.getLong("freq_bits", Double.doubleToLongBits(5806.0)));
        sampleRateHz = p.getInt("sample_rate", 20_000_000);
        stdSetting = p.getString("std", "Auto");
        stdResolved = "Auto".equals(stdSetting) ? null : stdSetting;
        colourEnabled = p.getBoolean("colour", true);
        combEnabled = p.getBoolean("comb", false);
        smoothLinesEnabled = p.getBoolean("smooth", true);
        autoGain = p.getBoolean("auto_gain", true);
        lnaGain = p.getInt("lna", 24);
        vgaGain = p.getInt("vga", 24);
        ampEnabled = p.getBoolean("amp", false);
        nightMode = p.getBoolean("night_mode", false);
        privateCaptureStore = p.getBoolean("private_store", false);
        alertMode = p.getInt("alert_mode", 0);
        patrolLoop = p.getBoolean("patrol_loop", true);
        autoInterceptFpv = p.getBoolean("auto_intercept", false);
    }

    private void savePrefs() {
        SharedPreferences.Editor ed = getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putLong("freq_bits", Double.doubleToLongBits(freqMhz))
                .putInt("sample_rate", sampleRateHz)
                .putString("std", stdSetting)
                .putBoolean("colour", colourEnabled)
                .putBoolean("comb", combEnabled)
                .putBoolean("smooth", smoothLinesEnabled)
                .putBoolean("auto_gain", autoGain)
                .putInt("lna", lnaGain)
                .putInt("vga", vgaGain)
                .putBoolean("amp", ampEnabled)
                .putBoolean("night_mode", nightMode)
                .putBoolean("private_store", privateCaptureStore)
                .putInt("alert_mode", alertMode)
                .putBoolean("patrol_loop", patrolLoop)
                .putBoolean("auto_intercept", autoInterceptFpv);
        if (droneTracker != null) {
            ed.putStringSet("friendly_keys", droneTracker.getFriendlyKeys());
        }
        ed.apply();
    }

    // --------------------------------------------------------- UI Builders
    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private GradientDrawable roundBg(int color, int radiusDp, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) d.setStroke(dp(1), strokeColor);
        return d;
    }

    private Button makeButton(String label, int bgColor) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(12);
        b.setSingleLine(true);
        b.setBackground(roundBg(bgColor, 8, 0));
        b.setPadding(dp(6), dp(9), dp(6), dp(9));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(3), 0, dp(3), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private <T> ArrayAdapter<T> makeDarkAdapter(List<T> items) {
        return new ArrayAdapter<T>(this, android.R.layout.simple_spinner_item, items) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getView(position, convertView, parent);
                tv.setTextColor(nightMode ? Color.parseColor("#FCA5A5") : Color.WHITE);
                tv.setTextSize(13);
                tv.setPadding(dp(6), dp(6), dp(4), dp(6));
                return tv;
            }

            @Override
            public View getDropDownView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getDropDownView(position, convertView, parent);
                tv.setTextColor(nightMode ? Color.parseColor("#FCA5A5") : Color.WHITE);
                tv.setBackgroundColor(nightMode ? Color.parseColor("#1F0707") : Color.parseColor("#1E2430"));
                tv.setTextSize(14);
                tv.setPadding(dp(12), dp(10), dp(12), dp(10));
                return tv;
            }
        };
    }

    private CheckBox makeCheckBox(String label, boolean checked, boolean enabled) {
        CheckBox cb = new CheckBox(this);
        cb.setText(label);
        cb.setChecked(checked);
        cb.setEnabled(enabled);
        cb.setTextColor(enabled ? Color.WHITE : Color.parseColor("#64748B"));
        cb.setTextSize(12.5f);
        int[][] states = new int[][]{
                new int[]{-android.R.attr.state_enabled},
                new int[]{android.R.attr.state_checked},
                new int[]{}
        };
        int[] colors = new int[]{
                Color.parseColor("#475569"),
                Color.parseColor("#3B82F6"),
                Color.parseColor("#94A3B8")
        };
        cb.setButtonTintList(new ColorStateList(states, colors));
        return cb;
    }

    private TextView makeBadge(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(10);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setTextColor(Color.parseColor("#9BA3B4"));
        tv.setBackground(roundBg(Color.parseColor("#1E2430"), 5, Color.parseColor("#333C4D")));
        tv.setPadding(dp(6), dp(3), dp(6), dp(3));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginEnd(dp(4));
        tv.setLayoutParams(lp);
        return tv;
    }

    private void setBadge(TextView tv, String text, boolean good, boolean warn) {
        tv.setText(text);
        if (nightMode) {
            tv.setTextColor(good ? Color.parseColor("#FEE2E2") : Color.parseColor("#FCA5A5"));
            tv.setBackground(roundBg(good ? Color.parseColor("#991B1B") : Color.parseColor("#2A0808"), 5,
                    Color.parseColor("#7F1D1D")));
            return;
        }
        if (good) {
            tv.setTextColor(Color.parseColor("#0B2A1A"));
            tv.setBackground(roundBg(Color.parseColor("#34D399"), 5, 0));
        } else if (warn) {
            tv.setTextColor(Color.parseColor("#2B1B05"));
            tv.setBackground(roundBg(Color.parseColor("#FBBF24"), 5, 0));
        } else {
            tv.setTextColor(Color.parseColor("#9BA3B4"));
            tv.setBackground(roundBg(Color.parseColor("#1E2430"), 5, Color.parseColor("#333C4D")));
        }
    }

    private void buildUi() {
        rootScroll = new ScrollView(this);
        rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        rootLayout.setPadding(dp(10), dp(8), dp(10), dp(16));
        rootScroll.addView(rootLayout);

        // Header section
        headerSection = new LinearLayout(this);
        headerSection.setOrientation(LinearLayout.VERTICAL);

        tvTitle = new TextView(this);
        tvTitle.setText("Drone Detector v2.0 FlySpark (" + (KepyurNative.AVAILABLE ? "kepyur C++" : "Java") + ")");
        tvTitle.setTextColor(Color.WHITE);
        tvTitle.setTextSize(17);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        headerSection.addView(tvTitle);

        tvDeviceStatus = new TextView(this);
        tvDeviceStatus.setTextSize(12);
        tvDeviceStatus.setTextColor(Color.parseColor("#9BA3B4"));
        headerSection.addView(tvDeviceStatus);

        LinearLayout statusMetaRow = new LinearLayout(this);
        statusMetaRow.setOrientation(LinearLayout.HORIZONTAL);
        statusMetaRow.setPadding(0, dp(2), 0, dp(6));
        tvEmconStatus = new TextView(this);
        tvEmconStatus.setTextSize(11);
        tvEmconStatus.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tvPowerStatus = new TextView(this);
        tvPowerStatus.setTextSize(11);
        tvPowerStatus.setTypeface(Typeface.MONOSPACE);
        tvPowerStatus.setGravity(Gravity.END);
        statusMetaRow.addView(tvEmconStatus, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        statusMetaRow.addView(tvPowerStatus, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        headerSection.addView(statusMetaRow);

        // Primary action row
        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        btnStartRf = makeButton("Start RF", Color.parseColor("#2563EB"));
        btnStartSim = makeButton("Sim", Color.parseColor("#0D9488"));
        btnStop = makeButton("Stop", Color.parseColor("#DC2626"));
        btnRec = makeButton("REC", Color.parseColor("#7C3AED"));
        btnSnapshot = makeButton("Snap", Color.parseColor("#475569"));
        btnStop.setEnabled(false);
        actionRow.addView(btnStartRf);
        actionRow.addView(btnStartSim);
        actionRow.addView(btnStop);
        actionRow.addView(btnRec);
        actionRow.addView(btnSnapshot);
        headerSection.addView(actionRow);

        // Top-level Tab Bar: FPV Video | Fieldwatch Radar | Band Scan
        tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setPadding(0, dp(8), 0, dp(2));
        tabFpv = makeButton("FPV Video", Color.parseColor("#1E293B"));
        tabRadar = makeButton("Radar (0)", Color.parseColor("#1D4ED8"));
        tabScan = makeButton("100M-6G Patrol", Color.parseColor("#1E293B"));
        tabBar.addView(tabFpv);
        tabBar.addView(tabRadar);
        tabBar.addView(tabScan);
        headerSection.addView(tabBar);

        // Global alert banner visible across all tabs (tap to dismiss)
        tvRadarAlert = new TextView(this);
        tvRadarAlert.setVisibility(View.GONE);
        tvRadarAlert.setTextColor(Color.WHITE);
        tvRadarAlert.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tvRadarAlert.setTextSize(11.5f);
        tvRadarAlert.setBackground(roundBg(Color.parseColor("#991B1B"), 6, Color.parseColor("#EF4444")));
        tvRadarAlert.setPadding(dp(8), dp(6), dp(8), dp(6));
        LinearLayout.LayoutParams galp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        galp.setMargins(0, dp(4), 0, 0);
        headerSection.addView(tvRadarAlert, galp);
        tvRadarAlert.setOnClickListener(v -> tvRadarAlert.setVisibility(View.GONE));

        rootLayout.addView(headerSection);

        tabFpv.setOnClickListener(v -> switchTab(0));
        tabRadar.setOnClickListener(v -> switchTab(1));
        tabScan.setOnClickListener(v -> switchTab(2));

        // Tab 0 container: FPV Video + Telemetry + RSSI + Controls
        fpvTabSection = new LinearLayout(this);
        fpvTabSection.setOrientation(LinearLayout.VERTICAL);

        // Video display container (tap to toggle fullscreen!)
        videoBox = new FrameLayout(this);
        videoBox.setBackground(roundBg(Color.BLACK, 8, Color.parseColor("#293241")));
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(250));
        vlp.setMargins(0, dp(8), 0, dp(6));
        videoBox.setLayoutParams(vlp);

        ivVideo = new ImageView(this);
        ivVideo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        videoBox.addView(ivVideo, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        tvOverlayHint = new TextView(this);
        tvOverlayHint.setText("Tap video for Fullscreen  |  Vol+/- changes channel\nPlug HackRF One via OTG or tap 'Sim'");
        tvOverlayHint.setTextColor(Color.parseColor("#6B7280"));
        tvOverlayHint.setGravity(Gravity.CENTER);
        tvOverlayHint.setTextSize(12.5f);
        videoBox.addView(tvOverlayHint, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout badgeBar = new LinearLayout(this);
        badgeBar.setOrientation(LinearLayout.HORIZONTAL);
        badgeBar.setPadding(dp(8), dp(8), dp(8), 0);
        badgeLock = makeBadge("NO LOCK");
        badgeVsync = makeBadge("ROLL");
        badgeColour = makeBadge("GREY");
        badgeStd = makeBadge("AUTO");
        badgeRec = makeBadge("REC");
        badgeRec.setVisibility(View.GONE);
        badgeBar.addView(badgeLock);
        badgeBar.addView(badgeVsync);
        badgeBar.addView(badgeColour);
        badgeBar.addView(badgeStd);
        badgeBar.addView(badgeRec);
        videoBox.addView(badgeBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START));
        fpvTabSection.addView(videoBox);

        // Telemetry line
        tvTelemetry = new TextView(this);
        tvTelemetry.setTypeface(Typeface.MONOSPACE);
        tvTelemetry.setTextSize(11);
        tvTelemetry.setTextColor(Color.parseColor("#CBD5E1"));
        tvTelemetry.setBackground(roundBg(Color.parseColor("#161B24"), 6, Color.parseColor("#263042")));
        tvTelemetry.setPadding(dp(8), dp(6), dp(8), dp(6));
        tvTelemetry.setText("FPS: 0.0 | Dec: 0 ms | USB: 0.0 MSPS | RMS: 0.0 | LNA 24 / VGA 24");
        fpvTabSection.addView(tvTelemetry);

        // RSSI 30s signal graph (for antenna pointing / DF)
        rssiGraph = new RssiGraphView(this);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        rlp.setMargins(0, dp(6), 0, 0);
        rssiGraph.setLayoutParams(rlp);
        fpvTabSection.addView(rssiGraph);

        // Controls card
        controlsSection = new LinearLayout(this);
        controlsSection.setOrientation(LinearLayout.VERTICAL);
        controlsSection.setBackground(roundBg(Color.parseColor("#161B24"), 8, Color.parseColor("#263042")));
        controlsSection.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.setMargins(0, dp(8), 0, 0);
        controlsSection.setLayoutParams(clp);

        LinearLayout chRow = new LinearLayout(this);
        chRow.setOrientation(LinearLayout.HORIZONTAL);
        spBand = new Spinner(this);
        spBand.setAdapter(makeDarkAdapter(Channels.BANDS));
        spBand.setPopupBackgroundDrawable(roundBg(Color.parseColor("#1E2430"), 6, Color.parseColor("#334155")));
        spChannel = new Spinner(this);
        spChannel.setPopupBackgroundDrawable(roundBg(Color.parseColor("#1E2430"), 6, Color.parseColor("#334155")));
        chRow.addView(spBand, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.05f));
        chRow.addView(spChannel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f));
        controlsSection.addView(chRow);

        LinearLayout freqRow = new LinearLayout(this);
        freqRow.setOrientation(LinearLayout.HORIZONTAL);
        freqRow.setPadding(0, dp(4), 0, 0);
        etFreq = new EditText(this);
        etFreq.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        etFreq.setTextColor(Color.WHITE);
        etFreq.setHintTextColor(Color.parseColor("#64748B"));
        etFreq.setHint("MHz (1-6000)");
        Button btnTune = new Button(this);
        btnTune.setText("Tune");
        btnTune.setAllCaps(false);
        btnTune.setTextColor(Color.WHITE);
        btnTune.setBackground(roundBg(Color.parseColor("#334155"), 6, 0));
        btnNight = new Button(this);
        btnNight.setText("NVG");
        btnNight.setAllCaps(false);
        btnNight.setTextColor(Color.WHITE);
        btnNight.setBackground(roundBg(Color.parseColor("#7F1D1D"), 6, 0));
        freqRow.addView(etFreq, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams tbp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tbp.setMarginStart(dp(6));
        freqRow.addView(btnTune, tbp);
        freqRow.addView(btnNight, tbp);
        controlsSection.addView(freqRow);

        LinearLayout optRow = new LinearLayout(this);
        optRow.setOrientation(LinearLayout.HORIZONTAL);
        optRow.setPadding(0, dp(6), 0, 0);
        spRate = new Spinner(this);
        spRate.setAdapter(makeDarkAdapter(Arrays.asList(SAMPLE_RATE_LABELS)));
        spRate.setPopupBackgroundDrawable(roundBg(Color.parseColor("#1E2430"), 6, Color.parseColor("#334155")));
        spStd = new Spinner(this);
        spStd.setAdapter(makeDarkAdapter(Arrays.asList(STD_LABELS)));
        spStd.setPopupBackgroundDrawable(roundBg(Color.parseColor("#1E2430"), 6, Color.parseColor("#334155")));
        cbColour = makeCheckBox("Colour", colourEnabled, true);
        optRow.addView(spRate, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        optRow.addView(spStd, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
        optRow.addView(cbColour, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        controlsSection.addView(optRow);

        LinearLayout gainToggleRow = new LinearLayout(this);
        gainToggleRow.setOrientation(LinearLayout.HORIZONTAL);
        cbAutoGain = makeCheckBox("Auto Gain", autoGain, true);
        cbAmp = makeCheckBox("RF Amp (+14 dB)", ampEnabled, true);
        gainToggleRow.addView(cbAutoGain, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        gainToggleRow.addView(cbAmp, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        controlsSection.addView(gainToggleRow);

        LinearLayout picRow = new LinearLayout(this);
        picRow.setOrientation(LinearLayout.HORIZONTAL);
        cbComb = makeCheckBox("Comb Filter", combEnabled, KepyurNative.AVAILABLE);
        cbSmooth = makeCheckBox("Smooth Lines", smoothLinesEnabled, KepyurNative.AVAILABLE);
        picRow.addView(cbComb, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        picRow.addView(cbSmooth, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        controlsSection.addView(picRow);

        LinearLayout lnaRow = new LinearLayout(this);
        lnaRow.setOrientation(LinearLayout.HORIZONTAL);
        lnaRow.setGravity(Gravity.CENTER_VERTICAL);
        tvLnaVal = new TextView(this);
        tvLnaVal.setTextColor(Color.parseColor("#CBD5E1"));
        tvLnaVal.setTypeface(Typeface.MONOSPACE);
        tvLnaVal.setWidth(dp(76));
        sbLna = new SeekBar(this);
        sbLna.setMax(5);
        lnaRow.addView(tvLnaVal);
        lnaRow.addView(sbLna, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        controlsSection.addView(lnaRow);

        LinearLayout vgaRow = new LinearLayout(this);
        vgaRow.setOrientation(LinearLayout.HORIZONTAL);
        vgaRow.setGravity(Gravity.CENTER_VERTICAL);
        tvVgaVal = new TextView(this);
        tvVgaVal.setTextColor(Color.parseColor("#CBD5E1"));
        tvVgaVal.setTypeface(Typeface.MONOSPACE);
        tvVgaVal.setWidth(dp(76));
        sbVga = new SeekBar(this);
        sbVga.setMax(31);
        vgaRow.addView(tvVgaVal);
        vgaRow.addView(sbVga, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        controlsSection.addView(vgaRow);
        fpvTabSection.addView(controlsSection);
        rootLayout.addView(fpvTabSection);

        // Tab 1: Unified Fieldwatch Drone Radar (BLE/Wi-Fi Remote ID + Signatures + HackRF RF)
        radarSection = new LinearLayout(this);
        radarSection.setOrientation(LinearLayout.VERTICAL);
        radarSection.setBackground(roundBg(Color.parseColor("#161B24"), 8, Color.parseColor("#263042")));
        radarSection.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams rdlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rdlp.setMargins(0, dp(8), 0, 0);
        radarSection.setLayoutParams(rdlp);

        radarView = new DroneRadarView(this);
        LinearLayout.LayoutParams rvlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(235));
        rvlp.setMargins(0, 0, 0, dp(8));
        radarView.setLayoutParams(rvlp);
        radarView.setOnClickListener(v -> radarView.cycleZoom());
        radarSection.addView(radarView);

        tvRadarTelemetry = new TextView(this);
        tvRadarTelemetry.setTypeface(Typeface.MONOSPACE);
        tvRadarTelemetry.setTextSize(10.5f);
        tvRadarTelemetry.setTextColor(Color.parseColor("#93C5FD"));
        tvRadarTelemetry.setBackground(roundBg(Color.parseColor("#0B0E14"), 6, Color.parseColor("#1E293B")));
        tvRadarTelemetry.setPadding(dp(8), dp(5), dp(8), dp(5));
        tvRadarTelemetry.setText("BLE pkts: 0 | WiFi APs: 0 | Tap 'Start Fieldwatch' to scan");
        radarSection.addView(tvRadarTelemetry);

        LinearLayout radarHdr = new LinearLayout(this);
        radarHdr.setOrientation(LinearLayout.HORIZONTAL);
        radarHdr.setGravity(Gravity.CENTER_VERTICAL);
        radarHdr.setPadding(0, dp(6), 0, 0);
        btnRadarToggle = new Button(this);
        btnRadarToggle.setText("Start Fieldwatch");
        btnRadarToggle.setAllCaps(false);
        btnRadarToggle.setTextColor(Color.WHITE);
        btnRadarToggle.setTextSize(12);
        btnRadarToggle.setBackground(roundBg(Color.parseColor("#047857"), 6, 0));
        btnRadarToggle.setPadding(dp(8), dp(6), dp(8), dp(6));
        Button btnTestRid = new Button(this);
        btnTestRid.setText("Test Drone");
        btnTestRid.setAllCaps(false);
        btnTestRid.setTextColor(Color.WHITE);
        btnTestRid.setTextSize(11.5f);
        btnTestRid.setBackground(roundBg(Color.parseColor("#0284C7"), 6, 0));
        btnTestRid.setPadding(dp(8), dp(6), dp(8), dp(6));
        spAlertMode = new Spinner(this);
        spAlertMode.setAdapter(makeDarkAdapter(Arrays.asList(ALERT_MODES)));
        spAlertMode.setPopupBackgroundDrawable(roundBg(Color.parseColor("#1E2430"), 6, Color.parseColor("#334155")));
        spAlertMode.setSelection(alertMode);
        Button btnClearRadar = new Button(this);
        btnClearRadar.setText("Clear");
        btnClearRadar.setAllCaps(false);
        btnClearRadar.setTextColor(Color.WHITE);
        btnClearRadar.setTextSize(11.5f);
        btnClearRadar.setBackground(roundBg(Color.parseColor("#1E2430"), 6, Color.parseColor("#334155")));
        btnClearRadar.setPadding(dp(8), dp(6), dp(8), dp(6));
        radarHdr.addView(btnRadarToggle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f));
        LinearLayout.LayoutParams tdbp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tdbp.setMarginStart(dp(4));
        radarHdr.addView(btnTestRid, tdbp);
        radarHdr.addView(spAlertMode, tdbp);
        radarHdr.addView(btnClearRadar, tdbp);
        radarSection.addView(radarHdr);

        tvRadarStatus = new TextView(this);
        tvRadarStatus.setText("Fieldwatch OFF (strict HackRF-only EMCON). Tap 'Start Fieldwatch' for BLE/Wi-Fi Remote ID + Signatures.");
        tvRadarStatus.setTextColor(Color.parseColor("#94A3B8"));
        tvRadarStatus.setTextSize(11f);
        tvRadarStatus.setPadding(0, dp(4), 0, dp(4));
        radarSection.addView(tvRadarStatus);

        radarListBox = new LinearLayout(this);
        radarListBox.setOrientation(LinearLayout.VERTICAL);
        radarSection.addView(radarListBox);
        rootLayout.addView(radarSection);

        btnRadarToggle.setOnClickListener(v -> toggleDroneRadar());
        btnTestRid.setOnClickListener(v -> injectTestDrone());
        spAlertMode.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                alertMode = pos;
                savePrefs();
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        btnClearRadar.setOnClickListener(v -> {
            droneTracker.clear();
            tvRadarAlert.setVisibility(View.GONE);
            refreshRadarUi();
        });

        // Band Scanner / Patrol Sweep card
        scanSection = new LinearLayout(this);
        scanSection.setOrientation(LinearLayout.VERTICAL);
        scanSection.setBackground(roundBg(Color.parseColor("#161B24"), 8, Color.parseColor("#263042")));
        scanSection.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.setMargins(0, dp(8), 0, 0);
        scanSection.setLayoutParams(slp);

        spectrumView = new SpectrumView(this);
        LinearLayout.LayoutParams spvlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(145));
        spvlp.setMargins(0, 0, 0, dp(8));
        spectrumView.setLayoutParams(spvlp);
        scanSection.addView(spectrumView);

        LinearLayout scanRow = new LinearLayout(this);
        scanRow.setOrientation(LinearLayout.HORIZONTAL);
        spScanPreset = new Spinner(this);
        spScanPreset.setAdapter(makeDarkAdapter(Channels.SCAN_PRESETS));
        spScanPreset.setPopupBackgroundDrawable(roundBg(Color.parseColor("#1E2430"), 6, Color.parseColor("#334155")));
        btnScan = new Button(this);
        btnScan.setText("Start Patrol");
        btnScan.setAllCaps(false);
        btnScan.setTextColor(Color.WHITE);
        btnScan.setBackground(roundBg(Color.parseColor("#0284C7"), 6, 0));
        scanRow.addView(spScanPreset, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams scbp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scbp.setMarginStart(dp(6));
        scanRow.addView(btnScan, scbp);
        scanSection.addView(scanRow);

        LinearLayout patrolOptRow = new LinearLayout(this);
        patrolOptRow.setOrientation(LinearLayout.HORIZONTAL);
        cbPatrolLoop = makeCheckBox("Continuous Patrol", patrolLoop, true);
        cbAutoIntercept = makeCheckBox("Auto-Intercept FPV + REC", autoInterceptFpv, true);
        patrolOptRow.addView(cbPatrolLoop, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        patrolOptRow.addView(cbAutoIntercept, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f));
        scanSection.addView(patrolOptRow);

        cbPatrolLoop.setOnCheckedChangeListener((b, c) -> { patrolLoop = c; savePrefs(); });
        cbAutoIntercept.setOnCheckedChangeListener((b, c) -> { autoInterceptFpv = c; savePrefs(); });

        tvScanStatus = new TextView(this);
        tvScanStatus.setText("Band scanner idle (sweeps & verifies analog FPV locks).");
        tvScanStatus.setTextColor(Color.parseColor("#94A3B8"));
        tvScanStatus.setTextSize(11.5f);
        tvScanStatus.setPadding(0, dp(4), 0, dp(4));
        scanSection.addView(tvScanStatus);

        scanResultsBox = new LinearLayout(this);
        scanResultsBox.setOrientation(LinearLayout.VERTICAL);
        scanSection.addView(scanResultsBox);
        rootLayout.addView(scanSection);

        // OPSEC + Log section
        logSection = new LinearLayout(this);
        logSection.setOrientation(LinearLayout.VERTICAL);

        LinearLayout opsecRow = new LinearLayout(this);
        opsecRow.setOrientation(LinearLayout.HORIZONTAL);
        opsecRow.setPadding(0, dp(8), 0, dp(4));
        cbPrivateStore = makeCheckBox("Private Store", privateCaptureStore, true);
        Button btnEmcon = makeButton("EMCON Check", Color.parseColor("#334155"));
        Button btnWipe = makeButton("Wipe Data", Color.parseColor("#991B1B"));
        opsecRow.addView(cbPrivateStore, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f));
        opsecRow.addView(btnEmcon);
        opsecRow.addView(btnWipe);
        logSection.addView(opsecRow);

        svLog = new ScrollView(this);
        svLog.setBackground(roundBg(Color.parseColor("#0B0E14"), 6, Color.parseColor("#263042")));
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(120));
        svLog.setLayoutParams(llp);
        tvLog = new TextView(this);
        tvLog.setTypeface(Typeface.MONOSPACE);
        tvLog.setTextSize(10f);
        tvLog.setTextColor(Color.parseColor("#94A3B8"));
        tvLog.setPadding(dp(8), dp(6), dp(8), dp(6));
        svLog.addView(tvLog);
        logSection.addView(svLog);
        rootLayout.addView(logSection);

        setContentView(rootScroll);

        // Listeners
        videoBox.setOnClickListener(v -> toggleFullscreen());
        btnNight.setOnClickListener(v -> {
            nightMode = !nightMode;
            savePrefs();
            applyThemePalette();
        });
        btnEmcon.setOnClickListener(v -> showEmconDialog());
        btnWipe.setOnClickListener(v -> confirmWipeCaptures());

        cbPrivateStore.setOnCheckedChangeListener((b, checked) -> {
            privateCaptureStore = checked;
            savePrefs();
            if (!recorder.isActive()) {
                recorder = new VideoRecorder(this, privateCaptureStore);
            }
            log("Capture store: " + (checked ? "App-Private (hidden from gallery)" : "Movies/FPVViewer"));
        });

        spBand.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                Channels.Band band = Channels.BANDS.get(pos);
                List<Channels.Channel> chs = Channels.forBand(band.code);
                spChannel.setAdapter(makeDarkAdapter(chs));
                int sel = 0;
                for (int i = 0; i < chs.size(); i++) {
                    if (Math.abs(chs.get(i).mhz - freqMhz) < 1.0) { sel = i; break; }
                }
                spChannel.setSelection(sel);
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });

        spChannel.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (suppressSpinnerEvents) return;
                Channels.Channel ch = (Channels.Channel) spChannel.getSelectedItem();
                if (ch == null) return;
                etFreq.setText(String.valueOf(ch.mhz));
                applyFrequency(ch.mhz);
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });

        btnTune.setOnClickListener(v -> {
            try {
                double mhz = Double.parseDouble(etFreq.getText().toString().trim());
                if (mhz < 1.0 || mhz > 6000.0) {
                    toast("Frequency must be 1-6000 MHz");
                    return;
                }
                applyFrequency(mhz);
            } catch (NumberFormatException e) {
                toast("Enter valid MHz");
            }
        });

        spRate.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (suppressSpinnerEvents) return;
                sampleRateHz = SAMPLE_RATES[pos];
                savePrefs();
                cachedOffsetHz = null;
                log("Sample rate: " + (sampleRateHz / 1_000_000) + " MSPS");
                if ("hackrf".equals(mode) && hackRf.isOpen()) {
                    new Thread(() -> {
                        try { hackRf.setSampleRate(sampleRateHz); }
                        catch (Exception e) { log("Sample rate error: " + e.getMessage()); }
                    }).start();
                } else if ("sim".equals(mode)) {
                    simSource = new SimSource(sampleRateHz);
                }
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });

        spStd.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (suppressSpinnerEvents) return;
                stdSetting = STD_LABELS[pos];
                stdResolved = "Auto".equals(stdSetting) ? null : stdSetting;
                savePrefs();
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });

        cbColour.setOnCheckedChangeListener((b, checked) -> { colourEnabled = checked; savePrefs(); });
        cbComb.setOnCheckedChangeListener((b, checked) -> {
            combEnabled = checked;
            savePrefs();
            if (kepyurEngine != null) log("Comb filter applies on next start.");
        });
        cbSmooth.setOnCheckedChangeListener((b, checked) -> {
            smoothLinesEnabled = checked;
            savePrefs();
            KepyurNative k = kepyurEngine;
            if (k != null) k.setPictureOpts(combEnabled, smoothLinesEnabled, true);
        });
        cbAutoGain.setOnCheckedChangeListener((b, checked) -> { autoGain = checked; savePrefs(); });
        cbAmp.setOnCheckedChangeListener((b, checked) -> {
            ampEnabled = checked;
            savePrefs();
            if ("hackrf".equals(mode) && hackRf.isOpen()) {
                new Thread(() -> {
                    try { hackRf.setAmpEnable(checked); log("RF Amp: " + (checked ? "ON" : "OFF")); }
                    catch (Exception e) { log("Amp error: " + e.getMessage()); }
                }).start();
            }
        });

        sbLna.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                int val = p * 8;
                tvLnaVal.setText(String.format(Locale.US, "LNA %2ddB", val));
                if (fromUser) {
                    autoGain = false;
                    cbAutoGain.setChecked(false);
                    synchronized (gainLock) { lnaGain = val; }
                    savePrefs();
                    pushGainToHackRf();
                }
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });

        sbVga.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                int val = p * 2;
                tvVgaVal.setText(String.format(Locale.US, "VGA %2ddB", val));
                if (fromUser) {
                    autoGain = false;
                    cbAutoGain.setChecked(false);
                    synchronized (gainLock) { vgaGain = val; }
                    savePrefs();
                    pushGainToHackRf();
                }
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });

        btnStartRf.setOnClickListener(v -> onStartHackRfClicked());
        btnStartSim.setOnClickListener(v -> startSim());
        btnStop.setOnClickListener(v -> { userWantsHackRf = false; stopAll(); });
        btnRec.setOnClickListener(v -> toggleRecording());
        btnSnapshot.setOnClickListener(v -> saveSnapshot());
        btnScan.setOnClickListener(v -> toggleScan());
        switchTab(1); // Launch directly into Radar view so v2.0 FlySpark features are immediately visible!
    }

    private void switchTab(int idx) {
        activeTab = idx;
        fpvTabSection.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
        radarSection.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
        scanSection.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
        int activeCol = nightMode ? Color.parseColor("#991B1B") : Color.parseColor("#1D4ED8");
        int idleCol = nightMode ? Color.parseColor("#2A0808") : Color.parseColor("#1E293B");
        tabFpv.setBackground(roundBg(idx == 0 ? activeCol : idleCol, 8, 0));
        tabRadar.setBackground(roundBg(idx == 1 ? activeCol : idleCol, 8, 0));
        tabScan.setBackground(roundBg(idx == 2 ? activeCol : idleCol, 8, 0));
    }

    private void injectTestDrone() {
        // Feeds a real ASTM F3411 binary message pack through OpenDroneIdParser + DroneTracker
        byte[] msg0 = new byte[25];
        msg0[0] = 0x00; msg0[1] = 0x12;
        byte[] ser = "1581F5BKD000TEST0001".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(ser, 0, msg0, 2, ser.length);

        byte[] msg1 = new byte[25];
        msg1[0] = 0x10; msg1[1] = (byte) ((2 << 4) | (1 << 1)); // airborne, EW=1
        msg1[2] = 45; // 225 deg
        msg1[3] = 48; // 12.0 m/s
        java.nio.ByteBuffer bb1 = java.nio.ByteBuffer.wrap(msg1).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        bb1.putInt(5, 286139000); bb1.putInt(9, 772090000); bb1.putShort(15, (short) 2240); // 120m

        byte[] msg4 = new byte[25];
        msg4[0] = 0x40; msg4[1] = 0x01;
        java.nio.ByteBuffer bb4 = java.nio.ByteBuffer.wrap(msg4).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        bb4.putInt(2, 286125000); bb4.putInt(6, 772080000); bb4.putShort(18, (short) 2420); // pilot

        byte[] pack = new byte[2 + 3 + 75];
        pack[0] = 0x0D; pack[1] = 0x01;
        pack[2] = (byte) 0xF0; pack[3] = 25; pack[4] = 3;
        System.arraycopy(msg0, 0, pack, 5, 25);
        System.arraycopy(msg1, 0, pack, 30, 25);
        System.arraycopy(msg4, 0, pack, 55, 25);

        droneTracker.setPhoneLocation(28.6135, 77.2088);
        long now = System.currentTimeMillis();
        // Inject 4 trajectory points so the flight path trail + Pilot link line render visibly!
        int[][] trailPts = {
                {286175000, 772135000}, {286162000, 772118000},
                {286150000, 772102000}, {286139000, 772090000}
        };
        List<DroneTracker.AlertEvent> e1 = null;
        for (int i = 0; i < trailPts.length; i++) {
            bb1.putInt(5, trailPts[i][0]);
            bb1.putInt(9, trailPts[i][1]);
            System.arraycopy(msg1, 0, pack, 30, 25);
            OpenDroneIdParser.Decoded dec = OpenDroneIdParser.parseBleServiceData(pack);
            e1 = droneTracker.onRemoteId(true, "60:60:1F:DE:AD:01", "DJI-TEST", 2400, -58, dec, now + i * 500L);
        }
        List<DroneTracker.AlertEvent> e2 = droneTracker.onHackRfHit(5806.0, 14.0, 19.2, true, "PAL", true, "ANALOG PAL", now);
        droneTracker.onHackRfHit(2437.0, 15.0, 16.5, false, null, false, "DIGITAL FPV / OCUSYNC?", now);
        droneTracker.onHackRfHit(915.0, 2.0, 14.0, false, null, false, "900M ELRS/CRSF", now);
        refreshRadarUi();
        if (e1 != null && !e1.isEmpty()) handleDroneAlerts(e1);
        else if (!e2.isEmpty()) handleDroneAlerts(e2);
        log("Injected simulated DJI Remote ID (trail + Pilot), 5806M Analog FPV, 2.4G OcuSync, & 915M ELRS.");
    }

    private void applySavedUiSelections() {
        suppressSpinnerEvents = true;
        etFreq.setText(String.format(Locale.US, "%.0f", freqMhz));
        sbLna.setProgress(lnaGain / 8);
        tvLnaVal.setText(String.format(Locale.US, "LNA %2ddB", lnaGain));
        sbVga.setProgress(vgaGain / 2);
        tvVgaVal.setText(String.format(Locale.US, "VGA %2ddB", vgaGain));
        for (int i = 0; i < SAMPLE_RATES.length; i++) {
            if (SAMPLE_RATES[i] == sampleRateHz) { spRate.setSelection(i); break; }
        }
        for (int i = 0; i < STD_LABELS.length; i++) {
            if (STD_LABELS[i].equalsIgnoreCase(stdSetting)) { spStd.setSelection(i); break; }
        }
        Channels.Channel ch = Channels.nearest(freqMhz, 2.0);
        if (ch != null) {
            for (int i = 0; i < Channels.BANDS.size(); i++) {
                if (Channels.BANDS.get(i).code.equals(ch.band)) {
                    spBand.setSelection(i);
                    break;
                }
            }
        }
        ui.postDelayed(() -> suppressSpinnerEvents = false, 350);
    }

    private void applyThemePalette() {
        int bg = nightMode ? Color.parseColor("#080202") : Color.parseColor("#0F131A");
        int card = nightMode ? Color.parseColor("#160505") : Color.parseColor("#161B24");
        int border = nightMode ? Color.parseColor("#450A0A") : Color.parseColor("#263042");
        int text = nightMode ? Color.parseColor("#FCA5A5") : Color.WHITE;
        rootScroll.setBackgroundColor(bg);
        tvTitle.setTextColor(text);
        tvTelemetry.setBackground(roundBg(card, 6, border));
        tvTelemetry.setTextColor(nightMode ? Color.parseColor("#FCA5A5") : Color.parseColor("#CBD5E1"));
        controlsSection.setBackground(roundBg(card, 8, border));
        radarSection.setBackground(roundBg(card, 8, border));
        scanSection.setBackground(roundBg(card, 8, border));
        rssiGraph.setNightMode(nightMode);
        if (radarView != null) radarView.setNightMode(nightMode);
        if (spectrumView != null) spectrumView.setNightMode(nightMode);
        btnNight.setText(nightMode ? "DAY" : "NVG");
        switchTab(activeTab);
    }

    private void toggleFullscreen() {
        fullscreen = !fullscreen;
        int vis = fullscreen ? View.GONE : View.VISIBLE;
        headerSection.setVisibility(vis);
        controlsSection.setVisibility(vis);
        if (fullscreen) {
            fpvTabSection.setVisibility(View.VISIBLE);
            radarSection.setVisibility(View.GONE);
            scanSection.setVisibility(View.GONE);
        } else {
            switchTab(activeTab);
        }
        logSection.setVisibility(vis);
        LinearLayout.LayoutParams vlp = (LinearLayout.LayoutParams) videoBox.getLayoutParams();
        vlp.height = fullscreen
                ? Math.max(dp(360), getResources().getDisplayMetrics().heightPixels - dp(120))
                : dp(250);
        videoBox.setLayoutParams(vlp);
        if (fullscreen) {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION);
        } else {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        }
    }

    // --------------------------------------------------------- Health & OPSEC
    private void updateHealthAndEmcon() {
        boolean airplane = Settings.Global.getInt(getContentResolver(), Settings.Global.AIRPLANE_MODE_ON, 0) != 0;
        if (airplane) {
            tvEmconStatus.setText("EMCON: PASSIVE (Airplane)");
            tvEmconStatus.setTextColor(nightMode ? Color.parseColor("#FCA5A5") : Color.parseColor("#34D399"));
        } else {
            tvEmconStatus.setText("EMCON WARN: Phone TX ON");
            tvEmconStatus.setTextColor(Color.parseColor("#FBBF24"));
        }

        Intent bat = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (bat != null) {
            int lvl = bat.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            batteryPct = (lvl >= 0 && scale > 0) ? (lvl * 100 / scale) : -1;
            batteryTempC = bat.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f;
        }
        thermalLabel = "OK";
        if (Build.VERSION.SDK_INT >= 29) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                int st = pm.getCurrentThermalStatus();
                if (st >= PowerManager.THERMAL_STATUS_SEVERE) {
                    thermalLabel = "HOT!";
                    if (colourEnabled && !thermalSteppedDown && !"idle".equals(mode)) {
                        thermalSteppedDown = true;
                        colourEnabled = false;
                        cbColour.setChecked(false);
                        log("THERMAL GUARD: stepped down to GREY to prevent throttling.");
                    }
                } else if (st >= PowerManager.THERMAL_STATUS_MODERATE) {
                    thermalLabel = "WARM";
                }
            }
        }
        tvPowerStatus.setText(String.format(Locale.US, "BAT %d%% %.0fC [%s]",
                batteryPct, batteryTempC, thermalLabel));
        tvPowerStatus.setTextColor("HOT!".equals(thermalLabel) || (batteryPct >= 0 && batteryPct < 15)
                ? Color.parseColor("#EF4444")
                : (nightMode ? Color.parseColor("#FCA5A5") : Color.parseColor("#94A3B8")));
    }

    private void showEmconDialog() {
        boolean airplane = Settings.Global.getInt(getContentResolver(), Settings.Global.AIRPLANE_MODE_ON, 0) != 0;
        String msg = "HackRF is strictly RECEIVE-ONLY (never transmits).\n\n"
                + "Phone EMCON Checklist:\n"
                + (airplane ? "[OK] Airplane mode is ON\n" : "[!!] Airplane mode is OFF — cellular/Wi-Fi/BT may emit!\n")
                + "• Verify Bluetooth & Wi-Fi are OFF\n"
                + "• Use NVG mode at night to reduce screen signature\n"
                + "• Use Private Store + Wipe Data for sensitive missions\n\n"
                + "Session log:\n" + sessionLogger.getLogFile().getAbsolutePath();
        new AlertDialog.Builder(this)
                .setTitle("EMCON & Operational Status")
                .setMessage(msg)
                .setPositiveButton("OK", null)
                .show();
    }

    private void confirmWipeCaptures() {
        new AlertDialog.Builder(this)
                .setTitle("Wipe Captures & Logs?")
                .setMessage("Deletes all DVR videos, snapshots, JSON sidecars, and session logs stored in app directories.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Wipe All", (d, w) -> {
                    if (recorder.isActive()) recorder.stop();
                    int deleted = 0;
                    deleted += deleteTree(new File(getFilesDir(), "captures"));
                    File extMov = getExternalFilesDir(Environment.DIRECTORY_MOVIES);
                    if (extMov != null) deleted += deleteTree(new File(extMov, "FPVViewer"));
                    File extPic = getExternalFilesDir(Environment.DIRECTORY_PICTURES);
                    if (extPic != null) deleted += deleteTree(new File(extPic, "FPVViewer"));
                    sessionLogger.clear();
                    File detLog = new File(sessionLogger.getLogFile().getParentFile(), "drone_detections.jsonl");
                    if (detLog.exists()) detLog.delete();
                    droneTracker.clear();
                    refreshRadarUi();
                    logBuf.setLength(0);
                    tvLog.setText("");
                    toast("Wiped " + deleted + " file(s) & logs");
                })
                .show();
    }

    private int deleteTree(File dir) {
        if (dir == null || !dir.exists()) return 0;
        int n = 0;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isDirectory()) n += deleteTree(f);
                else if (f.delete()) n++;
            }
        }
        return n;
    }

    // --------------------------------------------------------- Unified Drone Radar
    private void initDroneScanners() {
        bleScanner = new BleDroneScanner(this, new BleDroneScanner.Listener() {
            @Override
            public void onRemoteId(String mac, String name, int rssi, OpenDroneIdParser.Decoded dec) {
                List<DroneTracker.AlertEvent> evs = droneTracker.onRemoteId(
                        true, mac, name, 2400.0, rssi, dec, System.currentTimeMillis());
                ui.post(() -> {
                    refreshRadarUi();
                    handleDroneAlerts(evs);
                });
            }

            @Override
            public void onSignature(String mac, String name, String maker, int rssi) {
                List<DroneTracker.AlertEvent> evs = droneTracker.onSignature(
                        true, mac, name, maker, 2400.0, rssi, System.currentTimeMillis());
                ui.post(() -> {
                    refreshRadarUi();
                    handleDroneAlerts(evs);
                });
            }

            @Override
            public void onStatus(String msg) {
                log("[BLE Radar] " + msg);
            }
        });

        wifiScanner = new WifiDroneScanner(this, new WifiDroneScanner.Listener() {
            @Override
            public void onRemoteId(String bssid, String ssid, int freqMhz, int rssi, OpenDroneIdParser.Decoded dec) {
                List<DroneTracker.AlertEvent> evs = droneTracker.onRemoteId(
                        false, bssid, ssid, freqMhz, rssi, dec, System.currentTimeMillis());
                ui.post(() -> {
                    refreshRadarUi();
                    handleDroneAlerts(evs);
                });
            }

            @Override
            public void onSignature(String bssid, String ssid, String maker, int freqMhz, int rssi) {
                List<DroneTracker.AlertEvent> evs = droneTracker.onSignature(
                        false, bssid, ssid, maker, freqMhz, rssi, System.currentTimeMillis());
                ui.post(() -> {
                    refreshRadarUi();
                    handleDroneAlerts(evs);
                });
            }

            @Override
            public void onStatus(String msg) {
                log("[WiFi Radar] " + msg);
            }
        });
    }

    private void toggleDroneRadar() {
        if (radarEnabled) {
            stopDroneRadar();
            return;
        }
        java.util.ArrayList<String> needed = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission("android.permission.BLUETOOTH_SCAN") != PackageManager.PERMISSION_GRANTED) {
                needed.add("android.permission.BLUETOOTH_SCAN");
            }
        }
        if (checkSelfPermission("android.permission.ACCESS_FINE_LOCATION") != PackageManager.PERMISSION_GRANTED) {
            needed.add("android.permission.ACCESS_FINE_LOCATION");
        }
        if (!needed.isEmpty() && Build.VERSION.SDK_INT >= 23) {
            requestPermissions(needed.toArray(new String[0]), REQ_RADAR_PERMS);
            return;
        }
        startDroneRadarInternal();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RADAR_PERMS) {
            startDroneRadarInternal();
        }
    }

    private void startDroneRadarInternal() {
        radarEnabled = true;
        boolean bleOk = bleScanner.start();
        boolean wifiOk = wifiScanner.start();
        // Optional passive GPS-only fix (never network location) for distance/bearing
        try {
            locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (locationManager != null && locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                Location last = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
                if (last != null) droneTracker.setPhoneLocation(last.getLatitude(), last.getLongitude());
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 5000L, 5f, gpsListener);
            }
        } catch (SecurityException ignored) {} catch (Exception ignored) {}

        btnRadarToggle.setText("Stop Fieldwatch");
        btnRadarToggle.setBackground(roundBg(Color.parseColor("#B91C1C"), 6, 0));
        if (radarView != null) radarView.setActive(true);
        ui.removeCallbacks(radarSweepRunnable);
        ui.post(radarSweepRunnable);
        String activeStr = (bleOk ? "BLE " : "") + (wifiOk ? "WiFi " : "") + "+ HackRF";
        tvRadarStatus.setText("Fieldwatch LIVE: " + activeStr.trim() + "  (Remote ID 0xFFFA / FA:0B:BC + OUI/SSID)");
        log("Fieldwatch Radar ENABLED (" + activeStr.trim() + ")");
        refreshRadarUi();
    }

    private void stopDroneRadar() {
        radarEnabled = false;
        ui.removeCallbacks(radarSweepRunnable);
        if (radarView != null) radarView.setActive(false);
        if (bleScanner != null) bleScanner.stop();
        if (wifiScanner != null) wifiScanner.stop();
        try {
            if (locationManager != null) locationManager.removeUpdates(gpsListener);
        } catch (Exception ignored) {}
        if (btnRadarToggle != null) {
            btnRadarToggle.setText("Start Fieldwatch");
            btnRadarToggle.setBackground(roundBg(Color.parseColor("#047857"), 6, 0));
            tvRadarStatus.setText("Fieldwatch OFF (strict HackRF-only EMCON). Tap 'Start Fieldwatch' for BLE/Wi-Fi Remote ID + Signatures.");
        }
    }

    private void handleDroneAlerts(List<DroneTracker.AlertEvent> events) {
        if (events == null || events.isEmpty()) return;
        DroneTracker.AlertEvent top = events.get(0);
        tvRadarAlert.setText("! " + top.message);
        tvRadarAlert.setVisibility(View.VISIBLE);
        log("ALERT [" + top.kind + "] " + top.message);

        // Alert profile: 0=Vib Only, 1=Sound+Vib, 2=Silent
        if (alertMode == 0 || alertMode == 1) {
            try {
                Vibrator vib = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
                if (vib != null && vib.hasVibrator()) {
                    long dur = "EMERGENCY".equals(top.kind) ? 600 : 250;
                    if (Build.VERSION.SDK_INT >= 26) {
                        vib.vibrate(VibrationEffect.createOneShot(dur, VibrationEffect.DEFAULT_AMPLITUDE));
                    } else {
                        vib.vibrate(dur);
                    }
                }
            } catch (Exception ignored) {}
        }

        if (alertMode == 1) {
            try {
                ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_ALARM, 85);
                int tone = "EMERGENCY".equals(top.kind) ? ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK
                        : ("ANALOG".equals(top.kind) ? ToneGenerator.TONE_PROP_ACK : ToneGenerator.TONE_PROP_BEEP2);
                tg.startTone(tone, 350);
            } catch (Exception ignored) {}
        }
    }

    private void refreshRadarUi() {
        if (radarListBox == null) return;
        List<DroneTracker.Contact> list = droneTracker.snapshot(System.currentTimeMillis());
        if (radarView != null) {
            radarView.setContacts(list, droneTracker.getPhoneLat(), droneTracker.getPhoneLon());
        }
        if (tabRadar != null) tabRadar.setText("Radar (" + list.size() + ")");
        radarListBox.removeAllViews();
        if (list.isEmpty()) {
            if (radarEnabled) {
                tvRadarStatus.setText("Drone Radar ON — 0 active contacts (BLE/Wi-Fi + HackRF)");
            }
            return;
        }
        tvRadarStatus.setText("Active Drone Contacts: " + list.size() + " (tap for telemetry / watch)");
        for (DroneTracker.Contact c : list) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            boolean urgent = c.rid.isEmergency() || (c.distanceM != null && c.distanceM <= DroneTracker.DEFAULT_NEAR_M);
            int bgCol = urgent ? Color.parseColor("#3B0A0A")
                    : (c.source == DroneTracker.Source.HACKRF_ANALOG ? Color.parseColor("#112A1F")
                    : Color.parseColor("#1E2430"));
            int strokeCol = urgent ? Color.parseColor("#EF4444")
                    : (c.source == DroneTracker.Source.HACKRF_ANALOG ? Color.parseColor("#34D399")
                    : Color.parseColor("#3B82F6"));
            row.setBackground(roundBg(bgCol, 6, strokeCol));
            row.setPadding(dp(8), dp(6), dp(8), dp(6));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, dp(4), 0, 0);
            row.setLayoutParams(lp);

            TextView t1 = new TextView(this);
            t1.setText("[" + c.tag() + "] " + c.displayTitle());
            t1.setTextColor(Color.WHITE);
            t1.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            t1.setTextSize(11.5f);
            row.addView(t1);

            TextView t2 = new TextView(this);
            t2.setText(c.detailLine());
            t2.setTextColor(Color.parseColor("#CBD5E1"));
            t2.setTypeface(Typeface.MONOSPACE);
            t2.setTextSize(10.5f);
            row.addView(t2);

            row.setOnClickListener(v -> {
                if (c.source == DroneTracker.Source.HACKRF_ANALOG) {
                    switchTab(0);
                    etFreq.setText(String.format(Locale.US, "%.0f", c.freqMhz));
                    applyFrequency(c.freqMhz);
                    if (hackRf.findDevice() != null) onStartHackRfClicked();
                    else startSim();
                } else {
                    showContactDetail(c);
                }
            });
            radarListBox.addView(row);
        }
    }

    private void showContactDetail(DroneTracker.Contact c) {
        StringBuilder sb = new StringBuilder();
        sb.append("Source: ").append(c.tag()).append("\n");
        if (c.maker != null && !c.maker.isEmpty()) sb.append("Maker: ").append(c.maker).append("\n");
        if (c.uasId != null && !c.uasId.isEmpty()) sb.append("UAS ID: ").append(c.uasId).append("\n");
        if (c.mac != null && !c.mac.isEmpty()) sb.append("MAC/BSSID: ").append(c.mac).append("\n");
        if (c.name != null && !c.name.isEmpty()) sb.append("Name/SSID: ").append(c.name).append("\n");
        if (c.freqMhz > 0) sb.append(String.format(Locale.US, "Freq: %.1f MHz\n", c.freqMhz));
        if (c.rssiDbm != 0) sb.append("RSSI: ").append(c.rssiDbm).append(" dBm\n");
        if (c.rid.lat != null && c.rid.lon != null) {
            sb.append(String.format(Locale.US, "\nDrone GPS: %.6f, %.6f\n", c.rid.lat, c.rid.lon));
        }
        if (c.rid.altGeoM != null) sb.append(String.format(Locale.US, "Altitude: %.1f m\n", c.rid.altGeoM));
        if (c.rid.speedMps != null) sb.append(String.format(Locale.US, "Speed: %.1f m/s\n", c.rid.speedMps));
        if (c.rid.headingDeg != null) sb.append(String.format(Locale.US, "Heading: %.0f deg\n", c.rid.headingDeg));
        if (c.distanceM != null) {
            sb.append(String.format(Locale.US, "Distance: %.0f m (bearing %.0f deg)\n",
                    c.distanceM, c.bearingDeg != null ? c.bearingDeg : 0.0));
        }
        if (c.rid.opLat != null && c.rid.opLon != null) {
            sb.append(String.format(Locale.US, "\nPilot/Operator GPS: %.6f, %.6f\n", c.rid.opLat, c.rid.opLon));
            if (c.rid.opAltM != null) sb.append(String.format(Locale.US, "Operator Alt: %.1f m\n", c.rid.opAltM));
        }
        if (c.rid.selfId != null && !c.rid.selfId.isEmpty()) {
            sb.append("\nSelf-ID: ").append(c.rid.selfId).append("\n");
        }
        if (c.rid.isEmergency()) sb.append("\n!!! EMERGENCY STATUS DECLARED !!!\n");

        new AlertDialog.Builder(this)
                .setTitle("Drone Contact Telemetry")
                .setMessage(sb.toString())
                .setNeutralButton(c.friendly ? "Unmark Friendly" : "Mark Friendly", (d, w) -> {
                    droneTracker.setFriendly(c.key, !c.friendly);
                    savePrefs();
                    refreshRadarUi();
                    log((c.friendly ? "Whitelisted friendly: " : "Removed friendly: ") + c.displayTitle());
                })
                .setPositiveButton("Close", null)
                .show();
    }

    // --------------------------------------------------------- Band Scanner
    private void toggleScan() {
        if ("scanning".equals(mode)) {
            if (activeScanner != null) activeScanner.cancel();
            return;
        }
        userWantsHackRf = false;
        stopAll();
        Channels.ScanPreset preset = (Channels.ScanPreset) spScanPreset.getSelectedItem();
        if (preset == null) return;

        UsbDevice dev = hackRf.findDevice();
        final boolean simMode = (dev == null);
        if (!simMode && !hackRf.hasPermission(dev)) {
            log("Grant USB permission first, then tap Scan Band.");
            hackRf.requestPermission(this, dev);
            return;
        }

        mode = "scanning";
        btnScan.setText("Cancel");
        btnStartRf.setEnabled(false);
        btnStartSim.setEnabled(false);
        scanResultsBox.removeAllViews();
        tvScanStatus.setText((simMode ? "[SIM] " : "") + "Starting scan: " + preset.label);
        log("Starting band scan: " + preset.label + (simMode ? " (simulator)" : ""));

        activeScanner = new BandScanner();
        final boolean loopMode = patrolLoop;
        new Thread(() -> {
            try {
                if (!simMode) hackRf.open(dev);
                activeScanner.run(hackRf, preset, simMode, loopMode, new BandScanner.Callback() {
                    @Override public void onProgress(String msg, int step, int total) {
                        ui.post(() -> tvScanStatus.setText(msg));
                    }

                    @Override public void onSpectrum(String bandLabel, double startMhz, double endMhz,
                                                     float[] dbs, float floorDb) {
                        ui.post(() -> {
                            if (spectrumView != null) {
                                spectrumView.pushSpectrum(bandLabel, startMhz, endMhz, dbs, floorDb);
                            }
                        });
                    }

                    @Override public void onHit(BandScanner.Hit hit) {
                        List<DroneTracker.AlertEvent> evs = droneTracker.onHackRfHit(
                                hit.tuneMhz, hit.bwMhz, hit.overDb, hit.analog, hit.standard,
                                hit.colour, hit.rfClass, System.currentTimeMillis());
                        ui.post(() -> {
                            addScanHitRow(hit);
                            refreshRadarUi();
                            handleDroneAlerts(evs);
                        });
                        // Auto-Intercept FPV: immediately stop patrol, switch to FPV Video, tune, and start DVR!
                        if (hit.analog && autoInterceptFpv && !droneTracker.isFriendly("ANALOG:" + Math.round(hit.tuneMhz))) {
                            activeScanner.cancel();
                            ui.postDelayed(() -> {
                                log("AUTO-INTERCEPT: locking onto " + Math.round(hit.tuneMhz) + " MHz + starting DVR!");
                                switchTab(0);
                                etFreq.setText(String.format(Locale.US, "%.0f", hit.tuneMhz));
                                applyFrequency(hit.tuneMhz);
                                if (hackRf.findDevice() != null) onStartHackRfClicked();
                                else startSim();
                                ui.postDelayed(() -> {
                                    if (!recorder.isActive() && !"idle".equals(mode)) toggleRecording();
                                }, 900);
                            }, 350);
                        }
                    }

                    @Override public void onPassComplete(int passNum, List<BandScanner.Hit> hits) {
                        if (loopMode) {
                            ui.post(() -> {
                                scanResultsBox.removeAllViews();
                                for (BandScanner.Hit h : hits) addScanHitRow(h);
                            });
                        }
                    }

                    @Override public void onComplete(List<BandScanner.Hit> hits) {
                        if (!simMode) hackRf.close();
                        int analogCnt = 0;
                        for (BandScanner.Hit h : hits) if (h.analog) analogCnt++;
                        final int ac = analogCnt;
                        final int tot = hits.size();
                        ui.post(() -> {
                            mode = "idle";
                            btnScan.setText("Start Patrol");
                            btnStartRf.setEnabled(true);
                            btnStartSim.setEnabled(true);
                            tvScanStatus.setText("Patrol stopped: " + ac + " analog FPV / " + tot + " RF peak(s). Tap any hit.");
                            log("Patrol complete: " + ac + " analog / " + tot + " peaks.");
                            updateDeviceBanner();
                        });
                    }

                    @Override public void onError(String error) {
                        if (!simMode) hackRf.close();
                        ui.post(() -> {
                            mode = "idle";
                            btnScan.setText("Start Patrol");
                            btnStartRf.setEnabled(true);
                            btnStartSim.setEnabled(true);
                            tvScanStatus.setText("Scan error: " + error);
                            log("Scan error: " + error);
                            updateDeviceBanner();
                        });
                    }
                });
            } catch (Exception e) {
                ui.post(() -> {
                    mode = "idle";
                    btnScan.setText("Start Patrol");
                    btnStartRf.setEnabled(true);
                    btnStartSim.setEnabled(true);
                    tvScanStatus.setText("Scan failed: " + e.getMessage());
                    log("Scan failed: " + e.getMessage());
                });
            }
        }, "fpv-scanner").start();
    }

    private void addScanHitRow(BandScanner.Hit hit) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(roundBg(hit.analog ? Color.parseColor("#112A1F") : Color.parseColor("#1E2430"),
                6, hit.analog ? Color.parseColor("#34D399") : Color.parseColor("#334155")));
        row.setPadding(dp(8), dp(6), dp(8), dp(6));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, 0);
        row.setLayoutParams(lp);

        if (hit.thumbnail != null) {
            ImageView iv = new ImageView(this);
            iv.setImageBitmap(hit.thumbnail);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(72), dp(54));
            ilp.setMarginEnd(dp(8));
            row.addView(iv, ilp);
        }

        TextView tv = new TextView(this);
        tv.setText(hit.summary());
        tv.setTextColor(hit.analog ? Color.parseColor("#D1FAE5") : Color.parseColor("#94A3B8"));
        tv.setTextSize(12);
        tv.setTypeface(Typeface.MONOSPACE);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        row.setOnClickListener(v -> {
            etFreq.setText(String.format(Locale.US, "%.0f", hit.tuneMhz));
            applyFrequency(hit.tuneMhz);
            if (hackRf.findDevice() != null) onStartHackRfClicked();
            else startSim();
        });
        scanResultsBox.addView(row);
    }

    // --------------------------------------------------------- Recording (DVR)
    private void toggleRecording() {
        if (recorder.isActive()) {
            long frames = recorder.getFramesWritten();
            String name = recorder.getCurrentFileName();
            recorder.stop();
            btnRec.setText("REC");
            btnRec.setBackground(roundBg(Color.parseColor("#7C3AED"), 8, 0));
            badgeRec.setVisibility(View.GONE);
            log("DVR stopped: " + name + " (" + frames + " frames)");
            toast("Saved " + name);
            return;
        }
        if ("idle".equals(mode) || "scanning".equals(mode)) {
            toast("Start HackRF or Sim before recording");
            return;
        }
        try {
            Channels.Channel ch = Channels.nearest(freqMhz, 2.0);
            recorder.start(freqMhz, ch != null ? ch.name : null);
            btnRec.setText("STOP");
            btnRec.setBackground(roundBg(Color.parseColor("#B91C1C"), 8, 0));
            badgeRec.setVisibility(View.VISIBLE);
            setBadge(badgeRec, "REC 00:00", false, true);
            log("DVR started -> " + recorder.getOutputDir().getAbsolutePath() + "/" + recorder.getCurrentFileName());
            FpvForegroundService.startOrUpdate(this,
                    String.format(Locale.US, "REC %.0f MHz", freqMhz));
        } catch (Exception e) {
            log("DVR start failed: " + e.getMessage());
            toast("DVR error: " + e.getMessage());
        }
    }

    // --------------------------------------------------------- Control actions
    private void onStartHackRfClicked() {
        stopAll();
        userWantsHackRf = true;
        reconnectBackoffMs = 1000;
        UsbDevice dev = hackRf.findDevice();
        if (dev == null) {
            log("No HackRF found via USB OTG. Watchdog armed — plug in HackRF to auto-start.");
            toast("No HackRF detected (auto-start armed)");
            updateDeviceBanner();
            scheduleReconnect();
            return;
        }
        if (!hackRf.hasPermission(dev)) {
            log("Requesting Android USB permission for HackRF...");
            hackRf.requestPermission(this, dev);
            return;
        }
        startHackRfInternal(dev);
    }

    private void scheduleReconnect() {
        ui.removeCallbacks(reconnectRunnable);
        if (!userWantsHackRf) return;
        int delay = reconnectBackoffMs;
        reconnectBackoffMs = Math.min(8000, reconnectBackoffMs * 2);
        ui.postDelayed(reconnectRunnable, delay);
    }

    private int currentStdForce() {
        if ("NTSC".equalsIgnoreCase(stdSetting)) return 1;
        if ("PAL".equalsIgnoreCase(stdSetting)) return 2;
        return 0;
    }

    private void startNativeEngine(int sr) {
        stopNativeEngine();
        kepyurEngine = new KepyurNative(sr, currentStdForce(), colourEnabled,
                combEnabled, smoothLinesEnabled, true);
    }

    private void stopNativeEngine() {
        KepyurNative k = kepyurEngine;
        kepyurEngine = null;
        if (k != null) k.close();
    }

    private void startHackRfInternal(UsbDevice dev) {
        ui.removeCallbacks(reconnectRunnable);
        mode = "hackrf";
        reconnectBackoffMs = 1000;
        setRunningUi(true);
        resetDecoderState();
        FpvForegroundService.startOrUpdate(this, String.format(Locale.US, "RX %.0f MHz", freqMhz));

        final boolean useNative = KepyurNative.AVAILABLE;
        final int sr = sampleRateHz;
        if (useNative) {
            startNativeEngine(sr);
            startNativePollWorker();
        } else {
            startDecodeWorker();
        }

        new Thread(() -> {
            try {
                log("Opening " + dev.getDeviceName() + "...");
                hackRf.open(dev);
                log("Connected: " + hackRf.boardName + " | FW: " + hackRf.firmwareVersion);
                long fHz = Math.round(freqMhz * 1_000_000.0);
                hackRf.setSampleRate(sr);
                hackRf.setFrequency(fHz);
                hackRf.setLnaGain(lnaGain);
                hackRf.setVgaGain(vgaGain);
                hackRf.setAmpEnable(ampEnabled);
                log(String.format(Locale.US, "Tuned %.1f MHz @ %d MSPS (LNA %d, VGA %d) [%s]",
                        freqMhz, sr / 1_000_000, lnaGain, vgaGain, useNative ? "kepyur C++" : "Java"));
                ui.post(this::updateDeviceBanner);

                final int windowBytes = Math.max(HackRfUsb.BULK_CHUNK_BYTES, ((int) (sr * 0.042)) * 2);
                synchronized (windowLock) {
                    captureAccum = new byte[windowBytes];
                    capturePos = 0;
                    readyWindow = new byte[windowBytes];
                    readyWindowLen = 0;
                }

                hackRf.startRx(new HackRfUsb.StreamListener() {
                    @Override
                    public void onSamples(byte[] iqBytes, int length) {
                        if (useNative) {
                            KepyurNative k = kepyurEngine;
                            if (k != null) k.feedIq(iqBytes, length);
                            return;
                        }
                        synchronized (windowLock) {
                            if (captureAccum.length != windowBytes) {
                                captureAccum = new byte[windowBytes];
                                capturePos = 0;
                            }
                            int off = 0;
                            while (off < length) {
                                int copy = Math.min(windowBytes - capturePos, length - off);
                                System.arraycopy(iqBytes, off, captureAccum, capturePos, copy);
                                capturePos += copy;
                                off += copy;
                                if (capturePos >= windowBytes) {
                                    byte[] tmp = readyWindow;
                                    if (tmp == null || tmp.length != windowBytes) tmp = new byte[windowBytes];
                                    readyWindow = captureAccum;
                                    captureAccum = tmp;
                                    readyWindowLen = windowBytes;
                                    readyWindowFs = sr;
                                    readyWindowSeq = ++windowSeq;
                                    capturePos = 0;
                                    windowLock.notify();
                                }
                            }
                        }
                    }

                    @Override
                    public void onError(String message) {
                        log("USB RX ERROR: " + message);
                        ui.post(() -> {
                            stopStreamKeepIntent();
                            if (userWantsHackRf) {
                                log("Watchdog: retrying HackRF in " + (reconnectBackoffMs / 1000) + "s...");
                                scheduleReconnect();
                            }
                        });
                    }
                });
            } catch (Exception e) {
                log("HackRF start failed: " + e.getMessage());
                ui.post(() -> {
                    stopStreamKeepIntent();
                    if (userWantsHackRf) scheduleReconnect();
                });
            }
        }, "hackrf-init").start();
    }

    private void startSim() {
        userWantsHackRf = false;
        stopAll();
        mode = "sim";
        setRunningUi(true);
        resetDecoderState();
        final boolean useNative = KepyurNative.AVAILABLE;
        final int sr = sampleRateHz;
        simSource = new SimSource(sr, 4.0e6, useNative ? 1.0e6 : 0.0);
        log("Starting REAL DSP simulator (" + (sr / 1_000_000) + " MSPS PAL, "
                + (useNative ? "kepyur C++" : "Java") + ")...");
        if (useNative) {
            startNativeEngine(sr);
            startNativePollWorker();
        } else {
            startDecodeWorker();
        }

        new Thread(() -> {
            if (useNative) {
                int chunkSamples = 32768;
                byte[] buf = new byte[chunkSamples * 2];
                long startNs = System.nanoTime();
                long pushed = 0;
                while ("sim".equals(mode) && workerRunning.get()) {
                    SimSource s = simSource;
                    KepyurNative k = kepyurEngine;
                    if (s == null || k == null) break;
                    s.capture(buf, chunkSamples, 3.0);
                    k.feedIq(buf, buf.length);
                    pushed += chunkSamples;
                    long sleepMs = Math.round(((double) pushed / sr - (System.nanoTime() - startNs) * 1e-9) * 1000.0);
                    if (sleepMs > 0) {
                        try { Thread.sleep(Math.min(sleepMs, 5)); } catch (InterruptedException e) { break; }
                    }
                }
                return;
            }
            int nSamples = (int) (sr * 0.042);
            byte[] bufA = new byte[nSamples * 2];
            long startNs = System.nanoTime();
            long pushed = 0;
            while ("sim".equals(mode) && workerRunning.get()) {
                SimSource s = simSource;
                if (s == null) break;
                s.capture(bufA, nSamples, 3.0);
                synchronized (windowLock) {
                    byte[] tmp = readyWindow;
                    if (tmp == null || tmp.length != bufA.length) tmp = new byte[bufA.length];
                    readyWindow = bufA;
                    bufA = tmp;
                    readyWindowLen = readyWindow.length;
                    readyWindowFs = sr;
                    readyWindowSeq = ++windowSeq;
                    windowLock.notify();
                }
                pushed += nSamples;
                long sleepMs = Math.round(((double) pushed / sr - (System.nanoTime() - startNs) * 1e-9) * 1000.0);
                if (sleepMs > 2) {
                    try { Thread.sleep(Math.min(sleepMs, 15)); } catch (InterruptedException e) { break; }
                }
            }
        }, "sim-source").start();
    }

    private void stopStreamKeepIntent() {
        mode = "idle";
        workerRunning.set(false);
        synchronized (windowLock) { windowLock.notifyAll(); }
        for (Thread t : workerThreads) {
            if (t != null) {
                try { t.join(1000); } catch (InterruptedException ignored) {}
            }
        }
        workerThreads = new Thread[0];
        stopNativeEngine();
        if (recorder != null && recorder.isActive()) {
            recorder.stop();
            btnRec.setText("REC");
            btnRec.setBackground(roundBg(Color.parseColor("#7C3AED"), 8, 0));
            badgeRec.setVisibility(View.GONE);
        }
        new Thread(() -> {
            hackRf.close();
            ui.post(this::updateDeviceBanner);
        }, "hackrf-close").start();
        setRunningUi(false);
    }

    private void stopAll() {
        ui.removeCallbacks(reconnectRunnable);
        if (activeScanner != null) activeScanner.cancel();
        stopStreamKeepIntent();
        FpvForegroundService.stop(this);
    }

    private void resetDecoderState() {
        cachedOffsetHz = null;
        stdResolved = "Auto".equals(stdSetting) ? null : stdSetting;
        smoothLo = null;
        smoothHi = null;
        frameCycles = 0;
        windowSeq = 0;
        readyWindowSeq = 0;
        lastPublishedSeq = -1;
        boundBitmap = null;
        lastHudUpdateMs = 0;
        lastRssiUpdateMs = 0;
        thermalSteppedDown = false;
        fpsWinStartMs = System.currentTimeMillis();
        fpsFrames = 0;
        currentFps = 0.0;
        rssiGraph.reset();
    }

    private void applyFrequency(double mhz) {
        freqMhz = mhz;
        savePrefs();
        cachedOffsetHz = null;
        Channels.Channel ch = Channels.nearest(mhz, 1.0);
        log("Tuning " + String.format(Locale.US, "%.1f MHz", mhz) + (ch != null ? " (" + ch.name + ")" : ""));
        if ("hackrf".equals(mode) && hackRf.isOpen()) {
            FpvForegroundService.startOrUpdate(this,
                    String.format(Locale.US, "%s %.0f MHz", recorder.isActive() ? "REC" : "RX", mhz));
            final long fHz = Math.round(mhz * 1_000_000.0);
            KepyurNative k = kepyurEngine;
            if (k != null) k.setShift(0.0, true);
            new Thread(() -> {
                try { hackRf.setFrequency(fHz); }
                catch (Exception e) { log("Tune failed: " + e.getMessage()); }
            }).start();
        }
    }

    private void pushGainToHackRf() {
        if ("hackrf".equals(mode) && hackRf.isOpen()) {
            final int lna, vga;
            synchronized (gainLock) { lna = lnaGain; vga = vgaGain; }
            new Thread(() -> {
                try { hackRf.setLnaGain(lna); hackRf.setVgaGain(vga); }
                catch (Exception e) { log("Gain error: " + e.getMessage()); }
            }).start();
        }
    }

    /** Single-owner synchronized auto-gain with 250 ms hysteresis (no dual-thread oscillation). */
    private void stepAutoGain(double rms, double clipFrac) {
        final int nl, nv;
        synchronized (gainLock) {
            long now = System.currentTimeMillis();
            if (now - lastGainStepMs < 250) return;
            int oldLna = lnaGain, oldVga = vgaGain;
            if (clipFrac > CLIP_LIMIT || rms > TARGET_RMS_MAX) {
                if (vgaGain > 6) vgaGain -= 6;
                else if (lnaGain > 0) { lnaGain -= 8; vgaGain = 24; }
            } else if (rms < TARGET_RMS_MIN) {
                if (vgaGain < 46) vgaGain += 6;
                else if (lnaGain < 40) { lnaGain += 8; vgaGain = 30; }
            }
            if (lnaGain == oldLna && vgaGain == oldVga) return;
            lastGainStepMs = now;
            nl = lnaGain;
            nv = vgaGain;
        }
        pushGainToHackRf();
        ui.post(() -> {
            sbLna.setProgress(nl / 8);
            sbVga.setProgress(nv / 2);
        });
    }

    // --------------------------------------------------------- Native kepyur poller
    private void startNativePollWorker() {
        workerRunning.set(true);
        Thread t = new Thread(() -> {
            java.nio.ByteBuffer rgbaBuf = java.nio.ByteBuffer.allocateDirect(720 * 576 * 4);
            int[] meta = new int[12];
            int lastFrameSeq = -1;

            while (workerRunning.get()) {
                KepyurNative k = kepyurEngine;
                if (k == null) break;
                int rc = k.pollFrame(rgbaBuf, meta);
                if (rc == -1) {
                    int w = meta[0], h = meta[1];
                    if (w > 0 && h > 0) {
                        rgbaBuf = java.nio.ByteBuffer.allocateDirect(w * h * 4);
                        continue;
                    }
                }
                if (rc == 1) {
                    final int w = meta[0], h = meta[1], fSeq = meta[2];
                    final boolean locked = (meta[3] == 0);
                    final boolean colourOk = (meta[4] != 0);
                    final String stdName = (meta[5] == 1) ? "NTSC" : (meta[5] == 2 ? "PAL" : "AUTO");
                    final double lockPct = meta[6] / 10.0;
                    final double lineUs = meta[7] / 1000.0;
                    final double snr = meta[8] / 10.0;
                    final double shiftMhz = meta[9] / 1000.0;
                    final double rms = meta[10] / 10.0;
                    final double clipFrac = meta[11] / 10000.0;

                    boolean newFullFrame = (fSeq != lastFrameSeq);
                    if (newFullFrame) {
                        lastFrameSeq = fSeq;
                        fpsFrames++;
                    }
                    long nowMs = System.currentTimeMillis();
                    if (nowMs - fpsWinStartMs >= 1000) {
                        currentFps = fpsFrames * 1000.0 / Math.max(1, nowMs - fpsWinStartMs);
                        fpsFrames = 0;
                        fpsWinStartMs = nowMs;
                    }
                    if ("hackrf".equals(mode) && autoGain) stepAutoGain(rms, clipFrac);

                    rgbaBuf.rewind();
                    Bitmap bmp;
                    synchronized (bmpLock) {
                        if (lastBitmap == null || lastBmpW != w || lastBmpH != h) {
                            lastBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                            lastBmpW = w;
                            lastBmpH = h;
                        }
                        lastBitmap.copyPixelsFromBuffer(rgbaBuf);
                        bmp = lastBitmap;
                        if (newFullFrame && recorder.isActive()) {
                            String osd = String.format(Locale.US, "%.0fMHz %s SNR:%.0f RMS:%.0f",
                                    freqMhz, stdName, snr, rms);
                            recorder.pushFrame(bmp, osd);
                        }
                    }

                    final boolean updateHud = (nowMs - lastHudUpdateMs >= 200);
                    if (updateHud) lastHudUpdateMs = nowMs;
                    final boolean updateRssi = (nowMs - lastRssiUpdateMs >= 250);
                    if (updateRssi) lastRssiUpdateMs = nowMs;
                    final Bitmap fBmp = bmp;
                    final double fFps = currentFps;
                    final double msps = "hackrf".equals(mode) ? hackRf.measuredMsps : sampleRateHz / 1e6;
                    final long dropped = k.getDroppedSamples();
                    ui.post(() -> {
                        if ("idle".equals(mode)) return;
                        if (boundBitmap != fBmp) {
                            tvOverlayHint.setVisibility(View.GONE);
                            ivVideo.setImageBitmap(fBmp);
                            boundBitmap = fBmp;
                        } else {
                            ivVideo.invalidate();
                        }
                        if (updateRssi) rssiGraph.pushSample((float) rms);
                        if (updateHud) {
                            setBadge(badgeLock, locked ? "LOCK" : "ACQ", locked, !locked);
                            setBadge(badgeVsync, String.format(Locale.US, "%.0f%%", lockPct), locked && lockPct > 60, !locked);
                            setBadge(badgeColour, colourOk ? "COLOUR" : "GREY", colourOk, !colourOk && locked);
                            setBadge(badgeStd, stdName, locked, false);
                            updateRecBadge();
                            tvTelemetry.setText(String.format(Locale.US,
                                    "FPS: %.1f | USB: %.1f MSPS | SNR: %.1f | %.2f us | Off: %+.2f MHz | RMS: %.1f | LNA %d / VGA %d | Drp: %d",
                                    fFps, msps, snr, lineUs, shiftMhz, rms, lnaGain, vgaGain, dropped));
                        }
                    });
                } else {
                    try { Thread.sleep(6); } catch (InterruptedException e) { break; }
                }
            }
        }, "kepyur-poll");
        t.setPriority(Thread.NORM_PRIORITY + 1);
        workerThreads = new Thread[]{t};
        t.start();
    }

    // --------------------------------------------------------- Parallel Java decode workers
    private void startDecodeWorker() {
        workerRunning.set(true);
        final int nWorkers = 2;
        workerThreads = new Thread[nWorkers];
        for (int wi = 0; wi < nWorkers; wi++) {
            final int id = wi;
            Thread t = new Thread(() -> {
                AnalogVideoDecoder localDecoder = new AnalogVideoDecoder();
                byte[] localBuf = null;
                while (workerRunning.get()) {
                    int len;
                    double fs;
                    long mySeq;
                    synchronized (windowLock) {
                        while (readyWindowLen == 0 && workerRunning.get()) {
                            try { windowLock.wait(250); } catch (InterruptedException e) { return; }
                        }
                        if (!workerRunning.get() || readyWindowLen == 0) continue;
                        byte[] grabbed = readyWindow;
                        readyWindow = (localBuf != null && localBuf.length == grabbed.length)
                                ? localBuf : new byte[grabbed.length];
                        localBuf = grabbed;
                        len = readyWindowLen;
                        fs = readyWindowFs;
                        mySeq = readyWindowSeq;
                        readyWindowLen = 0;
                    }

                    boolean remeasure;
                    Double useOff, sLo, sHi;
                    String useStd;
                    synchronized (windowLock) {
                        int cyc = frameCycles++;
                        remeasure = (cachedOffsetHz == null) || (cyc % 40 == 0);
                        useOff = remeasure ? null : cachedOffsetHz;
                        sLo = smoothLo;
                        sHi = smoothHi;
                        useStd = (stdResolved != null) ? stdResolved : "PAL";
                    }

                    AnalogVideoDecoder.Result res = localDecoder.decode(
                            localBuf, len, fs, useStd, colourEnabled, useOff, sLo, sHi);

                    if ("Auto".equals(stdSetting) && stdResolved == null && res.locked) {
                        String detected = AnalogVideoDecoder.standardFromLineRate(res.measuredLineHz);
                        stdResolved = detected;
                        if (!detected.equals(useStd)) {
                            res = localDecoder.decode(localBuf, len, fs, detected, colourEnabled, useOff, sLo, sHi);
                        }
                    }
                    synchronized (windowLock) {
                        if (remeasure && res.locked) cachedOffsetHz = res.offsetHz;
                        if (res.vsyncFound) {
                            if (smoothLo == null) {
                                smoothLo = res.normLo;
                                smoothHi = res.normHi;
                            } else {
                                smoothLo = (1.0 - NORM_ALPHA) * smoothLo + NORM_ALPHA * res.normLo;
                                smoothHi = (1.0 - NORM_ALPHA) * smoothHi + NORM_ALPHA * res.normHi;
                            }
                        }
                    }
                    if ("hackrf".equals(mode) && autoGain) stepAutoGain(res.rms, res.clipFraction);

                    Bitmap bmp;
                    boolean updateHud, updateRssi;
                    double fFps;
                    synchronized (bmpLock) {
                        if (mySeq <= lastPublishedSeq) continue;
                        lastPublishedSeq = mySeq;
                        if (lastBitmap == null || lastBmpW != res.width || lastBmpH != res.height) {
                            lastBitmap = Bitmap.createBitmap(res.width, res.height, Bitmap.Config.ARGB_8888);
                            lastBmpW = res.width;
                            lastBmpH = res.height;
                        }
                        lastBitmap.setPixels(res.argb, 0, res.width, 0, 0, res.width, res.height);
                        bmp = lastBitmap;
                        if (recorder.isActive()) {
                            String osd = String.format(Locale.US, "%.0fMHz %s RMS:%.0f",
                                    freqMhz, res.standard, res.rms);
                            recorder.pushFrame(bmp, osd);
                        }
                        fpsFrames++;
                        long nowMs = System.currentTimeMillis();
                        if (nowMs - fpsWinStartMs >= 1000) {
                            currentFps = fpsFrames * 1000.0 / Math.max(1, nowMs - fpsWinStartMs);
                            fpsFrames = 0;
                            fpsWinStartMs = nowMs;
                        }
                        fFps = currentFps;
                        updateHud = (nowMs - lastHudUpdateMs >= 200);
                        if (updateHud) lastHudUpdateMs = nowMs;
                        updateRssi = (nowMs - lastRssiUpdateMs >= 250);
                        if (updateRssi) lastRssiUpdateMs = nowMs;
                    }

                    final AnalogVideoDecoder.Result fRes = res;
                    final Bitmap fBmp = bmp;
                    final double msps = "hackrf".equals(mode) ? hackRf.measuredMsps : fs / 1e6;
                    ui.post(() -> {
                        if ("idle".equals(mode)) return;
                        if (boundBitmap != fBmp) {
                            tvOverlayHint.setVisibility(View.GONE);
                            ivVideo.setImageBitmap(fBmp);
                            boundBitmap = fBmp;
                        } else {
                            ivVideo.invalidate();
                        }
                        if (updateRssi) rssiGraph.pushSample((float) fRes.rms);
                        if (updateHud) {
                            setBadge(badgeLock, fRes.locked ? "LOCK" : "NO LOCK", fRes.locked, false);
                            setBadge(badgeVsync, fRes.vsyncFound ? "VSYNC" : "ROLL", fRes.vsyncFound, false);
                            setBadge(badgeColour, fRes.colourOk ? "COLOUR" : "GREY", fRes.colourOk, !fRes.colourOk && fRes.locked);
                            setBadge(badgeStd, fRes.standard, fRes.locked, false);
                            updateRecBadge();
                            tvTelemetry.setText(String.format(Locale.US,
                                    "FPS: %.1f | Dec: %d ms | USB: %.1f MSPS | RMS: %.1f | Off: %+.2f MHz | LNA %d / VGA %d",
                                    fFps, fRes.decodeMs, msps, fRes.rms, fRes.offsetHz / 1e6, lnaGain, vgaGain));
                        }
                    });
                }
            }, "fpv-decoder-" + id);
            t.setPriority(Thread.NORM_PRIORITY + 1);
            workerThreads[id] = t;
            t.start();
        }
    }

    private void updateRecBadge() {
        if (recorder != null && recorder.isActive()) {
            long s = recorder.getElapsedSec();
            badgeRec.setVisibility(View.VISIBLE);
            setBadge(badgeRec, String.format(Locale.US, "REC %02d:%02d", s / 60, s % 60), false, true);
        } else {
            badgeRec.setVisibility(View.GONE);
        }
    }

    private void setRunningUi(boolean running) {
        if (running) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            tvOverlayHint.setVisibility(View.VISIBLE);
        }
        btnStartRf.setEnabled(!running);
        btnStartSim.setEnabled(!running);
        btnStop.setEnabled(running);
        btnScan.setEnabled(!running);
    }

    private void updateDeviceBanner() {
        if (hackRf.isOpen()) {
            tvDeviceStatus.setText("Connected: " + hackRf.boardName
                    + (hackRf.firmwareVersion.isEmpty() ? "" : " (FW " + hackRf.firmwareVersion + ")"));
            tvDeviceStatus.setTextColor(nightMode ? Color.parseColor("#FCA5A5") : Color.parseColor("#34D399"));
            return;
        }
        UsbDevice dev = hackRf.findDevice();
        if (dev != null) {
            boolean perm = hackRf.hasPermission(dev);
            tvDeviceStatus.setText("Detected HackRF" + (perm ? " (ready)" : " (tap Start RF for USB permission)"));
            tvDeviceStatus.setTextColor(Color.parseColor("#FBBF24"));
        } else {
            tvDeviceStatus.setText(userWantsHackRf
                    ? "Watchdog waiting for HackRF USB OTG..."
                    : "No HackRF detected via USB OTG");
            tvDeviceStatus.setTextColor(Color.parseColor("#9BA3B4"));
        }
    }

    private void saveSnapshot() {
        Bitmap copy;
        synchronized (bmpLock) {
            if (lastBitmap == null) {
                toast("No frame to save yet");
                return;
            }
            copy = lastBitmap.copy(Bitmap.Config.ARGB_8888, true);
        }
        SimpleDateFormat utc = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss'Z'", Locale.US);
        utc.setTimeZone(TimeZone.getTimeZone("UTC"));
        SimpleDateFormat fnFmt = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US);
        fnFmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        String utcStr = utc.format(new Date());

        // Burn compact tactical UTC + frequency stamp onto snapshot
        Canvas c = new Canvas(copy);
        Paint bg = new Paint(); bg.setColor(0xAA000000);
        Paint tx = new Paint(); tx.setColor(Color.WHITE); tx.setTypeface(Typeface.MONOSPACE);
        tx.setTextSize(Math.max(12f, copy.getHeight() * 0.045f)); tx.setAntiAlias(true);
        int barH = Math.round(tx.getTextSize() + 8);
        c.drawRect(0, copy.getHeight() - barH, copy.getWidth(), copy.getHeight(), bg);
        Channels.Channel ch = Channels.nearest(freqMhz, 2.0);
        String chTag = ch != null ? (" " + ch.name) : "";
        c.drawText(utcStr + chTag + String.format(Locale.US, " %.0fMHz", freqMhz), 6, copy.getHeight() - 5, tx);

        String name = String.format(Locale.US, "fpv_%s_%.0fMHz.png", fnFmt.format(new Date()), freqMhz);
        try {
            if (privateCaptureStore || Build.VERSION.SDK_INT < 29) {
                File dir = privateCaptureStore
                        ? new File(getFilesDir(), "captures")
                        : new File(getExternalFilesDir(Environment.DIRECTORY_PICTURES), "FPVViewer");
                dir.mkdirs();
                File f = new File(dir, name);
                try (FileOutputStream fos = new FileOutputStream(f)) {
                    copy.compress(Bitmap.CompressFormat.PNG, 100, fos);
                }
                try (FileWriter fw = new FileWriter(new File(f.getAbsolutePath() + ".json"))) {
                    fw.write(String.format(Locale.US,
                            "{\"file\":\"%s\",\"utc\":\"%s\",\"freq_mhz\":%.2f,\"channel\":\"%s\"}\n",
                            name, utcStr, freqMhz, ch != null ? ch.name : ""));
                }
                log("Snapshot saved: " + f.getAbsolutePath());
            } else {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                cv.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/FPVViewer");
                ContentResolver cr = getContentResolver();
                Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) throw new IllegalStateException("MediaStore insert returned null");
                try (OutputStream os = cr.openOutputStream(uri)) {
                    copy.compress(Bitmap.CompressFormat.PNG, 100, os);
                }
                log("Snapshot saved to Pictures/FPVViewer/" + name);
            }
            toast("Saved " + name);
        } catch (Exception e) {
            log("Snapshot error: " + e.getMessage());
            toast("Save failed: " + e.getMessage());
        } finally {
            copy.recycle();
        }
    }

    private void log(String msg) {
        String line = sessionLogger.append(msg);
        ui.post(() -> {
            logBuf.append(line);
            if (logBuf.length() > 8000) logBuf.delete(0, logBuf.length() - 5000);
            tvLog.setText(logBuf.toString());
            svLog.post(() -> svLog.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void toast(String msg) {
        ui.post(() -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show());
    }
}
