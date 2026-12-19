package com.fpvviewer.hackrf;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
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
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Test APK Activity for receiving & decoding analog FPV video from a HackRF One
 * over Android USB Host (OTG), with a built-in real FM simulator for testing.
 */
public class MainActivity extends Activity {
    private static final int[] SAMPLE_RATES = {20_000_000, 16_000_000, 10_000_000};
    private static final String[] SAMPLE_RATE_LABELS = {"20 MSPS", "16 MSPS", "10 MSPS"};
    private static final String[] STD_LABELS = {"Auto", "PAL", "NTSC"};

    private static final double TARGET_RMS_MIN = 12.0;
    private static final double TARGET_RMS_MAX = 60.0;
    private static final double CLIP_LIMIT = 0.005;
    private static final double NORM_ALPHA = 0.25;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private HackRfUsb hackRf;
    private volatile KepyurNative kepyurEngine = null;
    private SimSource simSource;

    // Radio state
    private volatile String mode = "idle"; // idle, hackrf, sim
    private volatile double freqMhz = 5806.0; // R5 default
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
    private volatile Double cachedOffsetHz = null;
    private volatile int frameCycles = 0;
    private Double smoothLo = null, smoothHi = null;

    // Decode pipeline (zero-copy triple-buffered window swap so USB never stalls)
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

    // FPS tracking
    private long fpsWinStartMs = 0;
    private int fpsFrames = 0;
    private double currentFps = 0.0;

    // Display bitmap
    private Bitmap lastBitmap = null;
    private int lastBmpW = 0, lastBmpH = 0;
    private final Object bmpLock = new Object();

    // UI widgets
    private TextView tvDeviceStatus;
    private ImageView ivVideo;
    private TextView tvOverlayHint;
    private TextView badgeLock, badgeVsync, badgeColour, badgeStd;
    private TextView tvTelemetry;
    private TextView tvLog;
    private ScrollView svLog;
    private Button btnStartRf, btnStartSim, btnStop, btnSnapshot;
    private Spinner spBand, spChannel, spRate, spStd;
    private EditText etFreq;
    private CheckBox cbColour, cbAutoGain, cbAmp, cbComb, cbSmooth;
    private SeekBar sbLna, sbVga;
    private TextView tvLnaVal, tvVgaVal;
    private final StringBuilder logBuf = new StringBuilder();
    private boolean receiversRegistered = false;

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
                    log("USB permission DENIED by user.");
                    updateDeviceBanner();
                }
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (HackRfUsb.isHackRf(dev)) {
                    log("HackRF attached via USB.");
                    updateDeviceBanner();
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (HackRfUsb.isHackRf(dev)) {
                    log("HackRF detached.");
                    if ("hackrf".equals(mode)) {
                        stopAll();
                    }
                    updateDeviceBanner();
                }
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        hackRf = new HackRfUsb(this);
        buildUi();
        registerUsbReceivers();
        updateDeviceBanner();
        if (KepyurNative.AVAILABLE) {
            log("Native kepyur C++20 DSP engine LOADED (720px PAL/NTSC, strips, weak-signal hold).");
        } else {
            log("Native kepyur not bundled (" + KepyurNative.LOAD_ERROR + "). Using Java fallback decoder.");
        }
        log("Ready. Tap 'Test Sim' to verify decoder, or plug HackRF One via OTG and tap 'Start HackRF'.");
    }

    @Override
    protected void onDestroy() {
        stopAll();
        if (receiversRegistered) {
            try {
                unregisterReceiver(usbReceiver);
            } catch (Exception ignored) {}
            receiversRegistered = false;
        }
        super.onDestroy();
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

    // ------------------------------------------------------------------ UI
    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private GradientDrawable roundBg(int color, int radiusDp, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) {
            d.setStroke(dp(1), strokeColor);
        }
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
        b.setPadding(dp(6), dp(8), dp(6), dp(8));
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
                tv.setTextColor(Color.WHITE);
                tv.setTextSize(13);
                tv.setPadding(dp(6), dp(6), dp(4), dp(6));
                return tv;
            }

            @Override
            public View getDropDownView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getDropDownView(position, convertView, parent);
                tv.setTextColor(Color.WHITE);
                tv.setBackgroundColor(Color.parseColor("#1E2430"));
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
        cb.setTextSize(13);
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
        lp.setMarginEnd(dp(5));
        tv.setLayoutParams(lp);
        return tv;
    }

    private void setBadge(TextView tv, String text, boolean good, boolean warn) {
        tv.setText(text);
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
        ScrollView rootScroll = new ScrollView(this);
        rootScroll.setBackgroundColor(Color.parseColor("#0F131A"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(10), dp(10), dp(10), dp(16));
        rootScroll.addView(root);

        // Header
        TextView title = new TextView(this);
        title.setText("FPV Analog Receiver — HackRF ("
                + (KepyurNative.AVAILABLE ? "kepyur C++" : "Java Test") + ")");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        tvDeviceStatus = new TextView(this);
        tvDeviceStatus.setTextSize(12);
        tvDeviceStatus.setTextColor(Color.parseColor("#9BA3B4"));
        tvDeviceStatus.setPadding(0, dp(2), 0, dp(8));
        root.addView(tvDeviceStatus);

        // Action buttons
        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        btnStartRf = makeButton("Start HackRF", Color.parseColor("#2563EB"));
        btnStartSim = makeButton("Test Sim", Color.parseColor("#0D9488"));
        btnStop = makeButton("Stop", Color.parseColor("#DC2626"));
        btnSnapshot = makeButton("Snap", Color.parseColor("#475569"));
        btnStop.setEnabled(false);
        actionRow.addView(btnStartRf);
        actionRow.addView(btnStartSim);
        actionRow.addView(btnStop);
        actionRow.addView(btnSnapshot);
        root.addView(actionRow);

        // Video display container
        FrameLayout videoBox = new FrameLayout(this);
        videoBox.setBackground(roundBg(Color.BLACK, 8, Color.parseColor("#293241")));
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(255));
        vlp.setMargins(0, dp(8), 0, dp(6));
        videoBox.setLayoutParams(vlp);

        ivVideo = new ImageView(this);
        ivVideo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        videoBox.addView(ivVideo, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        tvOverlayHint = new TextView(this);
        tvOverlayHint.setText("No active stream\nPlug HackRF One via OTG or tap 'Test Sim'");
        tvOverlayHint.setTextColor(Color.parseColor("#6B7280"));
        tvOverlayHint.setGravity(Gravity.CENTER);
        tvOverlayHint.setTextSize(13);
        videoBox.addView(tvOverlayHint, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout badgeBar = new LinearLayout(this);
        badgeBar.setOrientation(LinearLayout.HORIZONTAL);
        badgeBar.setPadding(dp(8), dp(8), dp(8), 0);
        badgeLock = makeBadge("NO LOCK");
        badgeVsync = makeBadge("NO VSYNC");
        badgeColour = makeBadge("GREY");
        badgeStd = makeBadge("AUTO");
        badgeBar.addView(badgeLock);
        badgeBar.addView(badgeVsync);
        badgeBar.addView(badgeColour);
        badgeBar.addView(badgeStd);
        videoBox.addView(badgeBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START));
        root.addView(videoBox);

        // Telemetry line
        tvTelemetry = new TextView(this);
        tvTelemetry.setTypeface(Typeface.MONOSPACE);
        tvTelemetry.setTextSize(11);
        tvTelemetry.setTextColor(Color.parseColor("#CBD5E1"));
        tvTelemetry.setBackground(roundBg(Color.parseColor("#161B24"), 6, Color.parseColor("#263042")));
        tvTelemetry.setPadding(dp(8), dp(6), dp(8), dp(6));
        tvTelemetry.setText("FPS: 0.0 | Decode: 0 ms | USB: 0.0 MSPS | RMS: 0.0 | LNA 24 / VGA 24");
        root.addView(tvTelemetry);

        // Channel / Frequency card
        LinearLayout tuneCard = new LinearLayout(this);
        tuneCard.setOrientation(LinearLayout.VERTICAL);
        tuneCard.setBackground(roundBg(Color.parseColor("#161B24"), 8, Color.parseColor("#263042")));
        tuneCard.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.setMargins(0, dp(8), 0, 0);
        tuneCard.setLayoutParams(clp);

        LinearLayout chRow = new LinearLayout(this);
        chRow.setOrientation(LinearLayout.HORIZONTAL);
        spBand = new Spinner(this);
        spBand.setAdapter(makeDarkAdapter(Channels.BANDS));
        spBand.setPopupBackgroundDrawable(roundBg(Color.parseColor("#1E2430"), 6, Color.parseColor("#334155")));
        spChannel = new Spinner(this);
        spChannel.setPopupBackgroundDrawable(roundBg(Color.parseColor("#1E2430"), 6, Color.parseColor("#334155")));
        chRow.addView(spBand, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        chRow.addView(spChannel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f));
        tuneCard.addView(chRow);

        LinearLayout freqRow = new LinearLayout(this);
        freqRow.setOrientation(LinearLayout.HORIZONTAL);
        freqRow.setPadding(0, dp(4), 0, 0);
        etFreq = new EditText(this);
        etFreq.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        etFreq.setTextColor(Color.WHITE);
        etFreq.setHintTextColor(Color.parseColor("#64748B"));
        etFreq.setHint("MHz (e.g. 5806)");
        etFreq.setText(String.format(Locale.US, "%.0f", freqMhz));
        Button btnTune = new Button(this);
        btnTune.setText("Tune");
        btnTune.setAllCaps(false);
        btnTune.setTextColor(Color.WHITE);
        btnTune.setBackground(roundBg(Color.parseColor("#334155"), 6, 0));
        freqRow.addView(etFreq, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams tbp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tbp.setMarginStart(dp(6));
        freqRow.addView(btnTune, tbp);
        tuneCard.addView(freqRow);

        LinearLayout optRow = new LinearLayout(this);
        optRow.setOrientation(LinearLayout.HORIZONTAL);
        optRow.setPadding(0, dp(6), 0, 0);
        spRate = new Spinner(this);
        spRate.setAdapter(makeDarkAdapter(java.util.Arrays.asList(SAMPLE_RATE_LABELS)));
        spRate.setPopupBackgroundDrawable(roundBg(Color.parseColor("#1E2430"), 6, Color.parseColor("#334155")));
        spStd = new Spinner(this);
        spStd.setAdapter(makeDarkAdapter(java.util.Arrays.asList(STD_LABELS)));
        spStd.setPopupBackgroundDrawable(roundBg(Color.parseColor("#1E2430"), 6, Color.parseColor("#334155")));
        cbColour = makeCheckBox("Colour", true, true);
        optRow.addView(spRate, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        optRow.addView(spStd, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
        optRow.addView(cbColour, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        tuneCard.addView(optRow);

        // Gain controls
        LinearLayout gainToggleRow = new LinearLayout(this);
        gainToggleRow.setOrientation(LinearLayout.HORIZONTAL);
        gainToggleRow.setPadding(0, dp(4), 0, 0);
        cbAutoGain = makeCheckBox("Auto Gain", true, true);
        cbAmp = makeCheckBox("RF Amp (+14 dB)", false, true);
        gainToggleRow.addView(cbAutoGain, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        gainToggleRow.addView(cbAmp, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tuneCard.addView(gainToggleRow);

        LinearLayout picRow = new LinearLayout(this);
        picRow.setOrientation(LinearLayout.HORIZONTAL);
        cbComb = makeCheckBox("Comb Filter", combEnabled, KepyurNative.AVAILABLE);
        cbSmooth = makeCheckBox("Smooth Lines", smoothLinesEnabled, KepyurNative.AVAILABLE);
        picRow.addView(cbComb, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        picRow.addView(cbSmooth, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tuneCard.addView(picRow);

        LinearLayout lnaRow = new LinearLayout(this);
        lnaRow.setOrientation(LinearLayout.HORIZONTAL);
        lnaRow.setGravity(Gravity.CENTER_VERTICAL);
        tvLnaVal = new TextView(this);
        tvLnaVal.setTextColor(Color.parseColor("#CBD5E1"));
        tvLnaVal.setTypeface(Typeface.MONOSPACE);
        tvLnaVal.setText("LNA 24dB");
        tvLnaVal.setWidth(dp(76));
        sbLna = new SeekBar(this);
        sbLna.setMax(5); // 0..40 step 8
        sbLna.setProgress(3);
        lnaRow.addView(tvLnaVal);
        lnaRow.addView(sbLna, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tuneCard.addView(lnaRow);

        LinearLayout vgaRow = new LinearLayout(this);
        vgaRow.setOrientation(LinearLayout.HORIZONTAL);
        vgaRow.setGravity(Gravity.CENTER_VERTICAL);
        tvVgaVal = new TextView(this);
        tvVgaVal.setTextColor(Color.parseColor("#CBD5E1"));
        tvVgaVal.setTypeface(Typeface.MONOSPACE);
        tvVgaVal.setText("VGA 24dB");
        tvVgaVal.setWidth(dp(76));
        sbVga = new SeekBar(this);
        sbVga.setMax(31); // 0..62 step 2
        sbVga.setProgress(12);
        vgaRow.addView(tvVgaVal);
        vgaRow.addView(sbVga, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tuneCard.addView(vgaRow);

        root.addView(tuneCard);

        // Diagnostic log
        TextView logTitle = new TextView(this);
        logTitle.setText("Diagnostic Log");
        logTitle.setTextColor(Color.parseColor("#9BA3B4"));
        logTitle.setTextSize(12);
        logTitle.setPadding(0, dp(10), 0, dp(4));
        root.addView(logTitle);

        svLog = new ScrollView(this);
        svLog.setBackground(roundBg(Color.parseColor("#0B0E14"), 6, Color.parseColor("#263042")));
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(130));
        svLog.setLayoutParams(llp);
        tvLog = new TextView(this);
        tvLog.setTypeface(Typeface.MONOSPACE);
        tvLog.setTextSize(10.5f);
        tvLog.setTextColor(Color.parseColor("#94A3B8"));
        tvLog.setPadding(dp(8), dp(6), dp(8), dp(6));
        svLog.addView(tvLog);
        root.addView(svLog);

        setContentView(rootScroll);

        // Listeners
        spBand.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                Channels.Band band = Channels.BANDS.get(pos);
                List<Channels.Channel> chs = Channels.forBand(band.code);
                spChannel.setAdapter(makeDarkAdapter(chs));
                if (band.code.equals("R") && chs.size() >= 5) {
                    spChannel.setSelection(4); // R5 = 5806 MHz
                }
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });

        spChannel.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            boolean first = true;
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                Channels.Channel ch = (Channels.Channel) spChannel.getSelectedItem();
                if (ch == null) return;
                if (first) { first = false; return; }
                etFreq.setText(String.valueOf(ch.mhz));
                applyFrequency(ch.mhz);
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });

        btnTune.setOnClickListener(v -> {
            try {
                double mhz = Double.parseDouble(etFreq.getText().toString().trim());
                if (mhz < 1.0 || mhz > 6000.0) {
                    toast("Frequency must be 1–6000 MHz");
                    return;
                }
                applyFrequency(mhz);
            } catch (NumberFormatException e) {
                toast("Enter a valid number (MHz)");
            }
        });

        spRate.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            boolean first = true;
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (first) { first = false; return; }
                sampleRateHz = SAMPLE_RATES[pos];
                cachedOffsetHz = null;
                log("Sample rate set to " + (sampleRateHz / 1_000_000) + " MSPS");
                if ("hackrf".equals(mode) && hackRf.isOpen()) {
                    new Thread(() -> {
                        try {
                            hackRf.setSampleRate(sampleRateHz);
                        } catch (Exception e) {
                            log("Error setting sample rate: " + e.getMessage());
                        }
                    }).start();
                } else if ("sim".equals(mode)) {
                    simSource = new SimSource(sampleRateHz);
                }
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });

        spStd.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                stdSetting = STD_LABELS[pos];
                stdResolved = "Auto".equals(stdSetting) ? null : stdSetting;
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });

        cbColour.setOnCheckedChangeListener((b, checked) -> colourEnabled = checked);
        cbComb.setOnCheckedChangeListener((b, checked) -> {
            combEnabled = checked;
            KepyurNative k = kepyurEngine;
            if (k != null) {
                log("Comb filter change applies on next start (kepyur pre-allocates line separator).");
            }
        });
        cbSmooth.setOnCheckedChangeListener((b, checked) -> {
            smoothLinesEnabled = checked;
            KepyurNative k = kepyurEngine;
            if (k != null) {
                k.setPictureOpts(combEnabled, smoothLinesEnabled, true);
            }
        });
        cbAutoGain.setOnCheckedChangeListener((b, checked) -> autoGain = checked);
        cbAmp.setOnCheckedChangeListener((b, checked) -> {
            ampEnabled = checked;
            if ("hackrf".equals(mode) && hackRf.isOpen()) {
                new Thread(() -> {
                    try {
                        hackRf.setAmpEnable(checked);
                        log("RF Amp: " + (checked ? "ON" : "OFF"));
                    } catch (Exception e) {
                        log("Amp toggle error: " + e.getMessage());
                    }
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
                    lnaGain = val;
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
                    vgaGain = val;
                    pushGainToHackRf();
                }
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });

        btnStartRf.setOnClickListener(v -> onStartHackRfClicked());
        btnStartSim.setOnClickListener(v -> startSim());
        btnStop.setOnClickListener(v -> stopAll());
        btnSnapshot.setOnClickListener(v -> saveSnapshot());
    }

    // --------------------------------------------------------- Control actions
    private void onStartHackRfClicked() {
        stopAll();
        UsbDevice dev = hackRf.findDevice();
        if (dev == null) {
            log("No HackRF One found via USB OTG. Check cable/adapter/power.");
            toast("No HackRF detected");
            updateDeviceBanner();
            return;
        }
        if (!hackRf.hasPermission(dev)) {
            log("Requesting Android USB permission for HackRF...");
            hackRf.requestPermission(this, dev);
            return;
        }
        startHackRfInternal(dev);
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
        if (k != null) {
            k.close();
        }
    }

    private void startHackRfInternal(UsbDevice dev) {
        mode = "hackrf";
        setRunningUi(true);
        resetDecoderState();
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
                log("Opening " + dev.getDeviceName() + " (VID=" + dev.getVendorId() + " PID=" + dev.getProductId() + ")...");
                hackRf.open(dev);
                log("Connected: " + hackRf.boardName + " | FW: " + hackRf.firmwareVersion);
                if (!hackRf.serialNumber.isEmpty()) {
                    log("Serial: " + hackRf.serialNumber);
                }
                long fHz = Math.round(freqMhz * 1_000_000.0);
                hackRf.setSampleRate(sr);
                hackRf.setFrequency(fHz);
                hackRf.setLnaGain(lnaGain);
                hackRf.setVgaGain(vgaGain);
                hackRf.setAmpEnable(ampEnabled);
                log(String.format(Locale.US, "Tuned %.1f MHz @ %d MSPS (LNA %d, VGA %d). Streaming RX (%s)...",
                        freqMhz, sr / 1_000_000, lnaGain, vgaGain, useNative ? "kepyur C++" : "Java"));

                ui.post(this::updateDeviceBanner);

                // Accumulate ~42 ms (~2.1 PAL fields) per decode window (Java fallback)
                final int windowBytes = Math.max(HackRfUsb.BULK_CHUNK_BYTES,
                        ((int) (sr * 0.042)) * 2);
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
                            if (k != null) {
                                k.feedIq(iqBytes, length);
                            }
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
                                    // Zero-copy swap with readyWindow (drop unread old frame so USB never blocks)
                                    byte[] tmp = readyWindow;
                                    if (tmp == null || tmp.length != windowBytes) {
                                        tmp = new byte[windowBytes];
                                    }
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
                            toast(message);
                            stopAll();
                        });
                    }
                });
            } catch (Exception e) {
                log("HackRF start failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                ui.post(() -> {
                    toast("HackRF error: " + e.getMessage());
                    stopAll();
                });
            }
        }, "hackrf-init").start();
    }

    private void startSim() {
        stopAll();
        mode = "sim";
        setRunningUi(true);
        resetDecoderState();
        final boolean useNative = KepyurNative.AVAILABLE;
        final int sr = sampleRateHz;
        simSource = new SimSource(sr, 4.0e6, useNative ? 1.0e6 : 0.0);
        log("Starting REAL DSP simulator (" + (sr / 1_000_000) + " MSPS PAL colour bars, "
                + (useNative ? "kepyur C++" : "Java") + ")...");
        if (useNative) {
            startNativeEngine(sr);
            startNativePollWorker();
        } else {
            startDecodeWorker();
        }

        final Thread simThread = new Thread(() -> {
            if (useNative) {
                int chunkSamples = 32768; // ~1.6 ms chunk at 20 MSPS
                byte[] buf = new byte[chunkSamples * 2];
                long startNs = System.nanoTime();
                long pushedSamples = 0;
                while ("sim".equals(mode) && workerRunning.get()) {
                    SimSource s = simSource;
                    KepyurNative k = kepyurEngine;
                    if (s == null || k == null) break;
                    s.capture(buf, chunkSamples, 3.0);
                    k.feedIq(buf, buf.length);
                    pushedSamples += chunkSamples;
                    double targetS = (double) pushedSamples / sr;
                    double elapsedS = (System.nanoTime() - startNs) * 1e-9;
                    long sleepMs = Math.round((targetS - elapsedS) * 1000.0);
                    if (sleepMs > 0) {
                        try { Thread.sleep(Math.min(sleepMs, 5)); } catch (InterruptedException e) { break; }
                    }
                }
                return;
            }
            int nSamples = (int) (sr * 0.042); // 42 ms = 2.1 PAL fields
            byte[] bufA = new byte[nSamples * 2];
            long startNs = System.nanoTime();
            long pushed = 0;
            while ("sim".equals(mode) && workerRunning.get()) {
                SimSource s = simSource;
                if (s == null) break;
                s.capture(bufA, nSamples, 3.0);
                synchronized (windowLock) {
                    byte[] tmp = readyWindow;
                    if (tmp == null || tmp.length != bufA.length) {
                        tmp = new byte[bufA.length];
                    }
                    readyWindow = bufA;
                    bufA = tmp;
                    readyWindowLen = readyWindow.length;
                    readyWindowFs = sr;
                    readyWindowSeq = ++windowSeq;
                    windowLock.notify();
                }
                pushed += nSamples;
                // Pace gently to ~25 fps max so simulator doesn't starve decoder CPU
                double targetS = (double) pushed / sr;
                double elapsedS = (System.nanoTime() - startNs) * 1e-9;
                long sleepMs = Math.round((targetS - elapsedS) * 1000.0);
                if (sleepMs > 2) {
                    try {
                        Thread.sleep(Math.min(sleepMs, 15));
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
        }, "sim-source");
        simThread.start();
    }

    private void stopAll() {
        mode = "idle";
        workerRunning.set(false);
        synchronized (windowLock) {
            windowLock.notifyAll();
        }
        for (Thread t : workerThreads) {
            if (t != null) {
                try {
                    t.join(1000);
                } catch (InterruptedException ignored) {}
            }
        }
        workerThreads = new Thread[0];
        stopNativeEngine();
        new Thread(() -> {
            hackRf.close();
            ui.post(this::updateDeviceBanner);
        }, "hackrf-close").start();
        setRunningUi(false);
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
        fpsWinStartMs = System.currentTimeMillis();
        fpsFrames = 0;
        currentFps = 0.0;
    }

    private void applyFrequency(double mhz) {
        freqMhz = mhz;
        cachedOffsetHz = null;
        Channels.Channel ch = Channels.nearest(mhz, 1.0);
        log("Tuning to " + String.format(Locale.US, "%.1f MHz", mhz)
                + (ch != null ? " (" + ch.name + ")" : ""));
        if ("hackrf".equals(mode) && hackRf.isOpen()) {
            final long fHz = Math.round(mhz * 1_000_000.0);
            KepyurNative k = kepyurEngine;
            if (k != null) {
                k.setShift(0.0, true);
            }
            new Thread(() -> {
                try {
                    hackRf.setFrequency(fHz);
                } catch (Exception e) {
                    log("Tune failed: " + e.getMessage());
                }
            }).start();
        }
    }

    private void pushGainToHackRf() {
        if ("hackrf".equals(mode) && hackRf.isOpen()) {
            final int lna = lnaGain;
            final int vga = vgaGain;
            new Thread(() -> {
                try {
                    hackRf.setLnaGain(lna);
                    hackRf.setVgaGain(vga);
                } catch (Exception e) {
                    log("Gain error: " + e.getMessage());
                }
            }).start();
        }
    }

    private void stepAutoGain(double rms, double clipFrac) {
        int oldLna = lnaGain, oldVga = vgaGain;
        if (clipFrac > CLIP_LIMIT || rms > TARGET_RMS_MAX) {
            if (vgaGain > 6) vgaGain -= 6;
            else if (lnaGain > 0) { lnaGain -= 8; vgaGain = 24; }
        } else if (rms < TARGET_RMS_MIN) {
            if (vgaGain < 46) vgaGain += 6;
            else if (lnaGain < 40) { lnaGain += 8; vgaGain = 30; }
        }
        if (lnaGain != oldLna || vgaGain != oldVga) {
            final int nl = lnaGain, nv = vgaGain;
            pushGainToHackRf();
            ui.post(() -> {
                sbLna.setProgress(nl / 8);
                sbVga.setProgress(nv / 2);
            });
        }
    }

    // --------------------------------------------------------- Native kepyur poller
    private void startNativePollWorker() {
        workerRunning.set(true);
        Thread t = new Thread(() -> {
            java.nio.ByteBuffer rgbaBuf = java.nio.ByteBuffer.allocateDirect(720 * 576 * 4);
            int[] meta = new int[12];
            int lastFrameSeq = -1;
            long lastGainStepMs = 0;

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

                    if (fSeq != lastFrameSeq) {
                        lastFrameSeq = fSeq;
                        fpsFrames++;
                    }
                    long nowMs = System.currentTimeMillis();
                    if (nowMs - fpsWinStartMs >= 1000) {
                        currentFps = fpsFrames * 1000.0 / Math.max(1, nowMs - fpsWinStartMs);
                        fpsFrames = 0;
                        fpsWinStartMs = nowMs;
                    }
                    if ("hackrf".equals(mode) && autoGain && nowMs - lastGainStepMs > 250) {
                        lastGainStepMs = nowMs;
                        stepAutoGain(rms, clipFrac);
                    }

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
                    }

                    final boolean updateHud = (nowMs - lastHudUpdateMs >= 200);
                    if (updateHud) lastHudUpdateMs = nowMs;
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
                        if (updateHud) {
                            setBadge(badgeLock, locked ? "LOCK" : "ACQ", locked, !locked);
                            setBadge(badgeVsync, String.format(Locale.US, "%.0f%%", lockPct), locked && lockPct > 60, !locked);
                            setBadge(badgeColour, colourOk ? "COLOUR" : "GREY", colourOk, !colourOk && locked);
                            setBadge(badgeStd, stdName, locked, false);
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
                            try {
                                windowLock.wait(250);
                            } catch (InterruptedException e) {
                                return;
                            }
                        }
                        if (!workerRunning.get() || readyWindowLen == 0) continue;
                        // Zero-copy swap of buffer reference!
                        byte[] grabbed = readyWindow;
                        readyWindow = (localBuf != null && localBuf.length == grabbed.length) ? localBuf : new byte[grabbed.length];
                        localBuf = grabbed;
                        len = readyWindowLen;
                        fs = readyWindowFs;
                        mySeq = readyWindowSeq;
                        readyWindowLen = 0;
                    }

                    int cyc;
                    boolean remeasure;
                    Double useOff;
                    Double sLo, sHi;
                    String useStd;
                    synchronized (windowLock) {
                        cyc = frameCycles++;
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
                        if (remeasure && res.locked) {
                            cachedOffsetHz = res.offsetHz;
                        }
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
                    if ("hackrf".equals(mode) && autoGain) {
                        stepAutoGain(res.rms, res.clipFraction);
                    }

                    Bitmap bmp;
                    boolean updateHud;
                    long nowMs;
                    double fFps;
                    synchronized (bmpLock) {
                        if (mySeq <= lastPublishedSeq) {
                            continue; // drop out-of-order older frame
                        }
                        lastPublishedSeq = mySeq;
                        if (lastBitmap == null || lastBmpW != res.width || lastBmpH != res.height) {
                            lastBitmap = Bitmap.createBitmap(res.width, res.height, Bitmap.Config.ARGB_8888);
                            lastBmpW = res.width;
                            lastBmpH = res.height;
                        }
                        lastBitmap.setPixels(res.argb, 0, res.width, 0, 0, res.width, res.height);
                        bmp = lastBitmap;
                        fpsFrames++;
                        nowMs = System.currentTimeMillis();
                        if (nowMs - fpsWinStartMs >= 1000) {
                            currentFps = fpsFrames * 1000.0 / Math.max(1, nowMs - fpsWinStartMs);
                            fpsFrames = 0;
                            fpsWinStartMs = nowMs;
                        }
                        fFps = currentFps;
                        updateHud = (nowMs - lastHudUpdateMs >= 200);
                        if (updateHud) lastHudUpdateMs = nowMs;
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
                        if (updateHud) {
                            setBadge(badgeLock, fRes.locked ? "LOCK" : "NO LOCK", fRes.locked, false);
                            setBadge(badgeVsync, fRes.vsyncFound ? "VSYNC" : "ROLL", fRes.vsyncFound, false);
                            setBadge(badgeColour, fRes.colourOk ? "COLOUR" : "GREY", fRes.colourOk, !fRes.colourOk && fRes.locked);
                            setBadge(badgeStd, fRes.standard, fRes.locked, false);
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
    }

    private void updateDeviceBanner() {
        if (hackRf.isOpen()) {
            tvDeviceStatus.setText("Connected: " + hackRf.boardName
                    + (hackRf.firmwareVersion.isEmpty() ? "" : " (FW " + hackRf.firmwareVersion + ")"));
            tvDeviceStatus.setTextColor(Color.parseColor("#34D399"));
            return;
        }
        UsbDevice dev = hackRf.findDevice();
        if (dev != null) {
            boolean perm = hackRf.hasPermission(dev);
            tvDeviceStatus.setText("Detected HackRF One" + (perm ? " (permission OK)" : " (tap Start to grant USB permission)"));
            tvDeviceStatus.setTextColor(Color.parseColor("#FBBF24"));
        } else {
            tvDeviceStatus.setText("No HackRF detected via USB OTG");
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
            copy = lastBitmap.copy(Bitmap.Config.ARGB_8888, false);
        }
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String name = String.format(Locale.US, "fpv_%s_%.0fMHz.png", stamp, freqMhz);
        try {
            if (Build.VERSION.SDK_INT >= 29) {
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
                log("Saved snapshot to Pictures/FPVViewer/" + name);
            } else {
                File dir = new File(getExternalFilesDir(Environment.DIRECTORY_PICTURES), "FPVViewer");
                dir.mkdirs();
                File f = new File(dir, name);
                try (FileOutputStream fos = new FileOutputStream(f)) {
                    copy.compress(Bitmap.CompressFormat.PNG, 100, fos);
                }
                log("Saved snapshot: " + f.getAbsolutePath());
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
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        String line = "[" + ts + "] " + msg + "\n";
        ui.post(() -> {
            logBuf.append(line);
            if (logBuf.length() > 6000) {
                logBuf.delete(0, logBuf.length() - 4000);
            }
            tvLog.setText(logBuf.toString());
            svLog.post(() -> svLog.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void toast(String msg) {
        ui.post(() -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show());
    }
}
