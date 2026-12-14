package org.iriscot.lightmeter;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.SubMenu;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.HorizontalScrollView;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Xiaomi TCS3408 light meter. Android SensorManager supplies filtered ALS/CCT and
 * channel counts; optional Magisk-authorized SEE helpers provide Flicker RAW and
 * ALS/IR diagnostics. RGB scope coordinates are relative opponent-space, not CIE xy.
 */
public class MainActivity extends Activity implements SensorEventListener {

    private static final int EXPORT_REQUEST = 4107;
    private static final int RAW_EXPORT_REQUEST = 4108;
    private static final int ALS_IR_EXPORT_REQUEST = 4109;
    private static final int STREAM_PERIOD_US = 100_000; // request 10 Hz; Android treats this as a hint
    private static final int AMBIENT_PERIOD_US = 250_000;
    private static final int HISTORY_LIMIT = 300; // 30 s at the observed ~10 Hz ALS rate
    private static final int CSV_LIMIT = 2000;

    // Quiet, high-contrast palette: content first, decoration second.
    private static final int BG = 0xFFF3F5F4;
    private static final int CARD = 0xFFFFFFFF;
    private static final int CARD_ALT = 0xFFE7EEEC;
    private static final int TEXT = 0xFF172326;
    private static final int MUTED = 0xFF58686B;
    private static final int CYAN = 0xFF006B73;
    private static final int GREEN = 0xFF176B4B;
    private static final int AMBER = 0xFF8A5700;
    private static final int RED = 0xFFB3261E;
    private static final float FLICKER_REPEATED_CODE = 7.812f; // diagnostics only; never shown as a confirmed frequency
    private static final int METER_TAB = 0;
    private static final int RGB_TAB = 1;
    private static final int FLICKER_TAB = 2;
    private static final int IR_TAB = 3;
    private static final int CLEAR_CHANNEL = 2;
    private static final String[] CHANNEL_NAMES = {"CLEAR", "RED", "GREEN", "BLUE", "WIDEBAND"};
    private static final int[] CHANNEL_COLORS = {MUTED, 0xFFB63D3D, 0xFF27804D, 0xFF315FA8, 0xFF82529E};
    private static final float[] FREQUENCY_REFERENCES = {50f, 60f, 100f, 120f, 240f};

    private SensorManager sensorManager;
    private Sensor cctSensor;
    private Sensor streamSensor;
    private Sensor flickerSensor;
    private Sensor ambientSensor;

    private boolean monitoring = false;
    private boolean sensorsAvailable;
    private boolean keepScreenOn = true;
    private int totalEvents = 0;
    private int cctEvents = 0;
    private int streamEvents = 0;
    private int flickerEvents = 0;

    // Raw values are retained for diagnostics/export; the main UI uses filtered values.
    private float rawLux = Float.NaN;
    private float rawCct = Float.NaN;
    private float rawFlickerMetric = Float.NaN;
    private float lux = Float.NaN;
    private float cct = Float.NaN;
    private float flickerMetric = Float.NaN;
    private float[] streamValues = new float[0];
    private float[] filteredStreamValues = new float[0];

    private final SignalFilters.Median3Ema luxFilter = new SignalFilters.Median3Ema(0.45f);
    private final SignalFilters.Median3Ema cctFilter = new SignalFilters.Median3Ema(0.70f);
    private final SignalFilters.Median3Ema[] channelFilters = {
            new SignalFilters.Median3Ema(0.35f),
            new SignalFilters.Median3Ema(0.35f),
            new SignalFilters.Median3Ema(0.35f),
            new SignalFilters.Median3Ema(0.35f),
            new SignalFilters.Median3Ema(0.35f)
    };
    // Flicker is quantized/event-like. Median-of-three rejects isolated spikes
    // without inventing intermediate values between vendor codes.
    private final SignalFilters.Median3 flickerFilter = new SignalFilters.Median3();
    private float[] cctValues = new float[0];
    private float[] flickerValues = new float[0];
    private int lastAccuracy = 0;
    private long lastLuxNs = 0L;
    private long lastCctNs = 0L;
    private long lastFlickerNs = 0L;
    private long lastStreamNs = 0L;

    private final ArrayDeque<Float> luxHistory = new ArrayDeque<>();
    private final ArrayDeque<Float> cctHistory = new ArrayDeque<>();
    private final ArrayDeque<Float> rawFrequencyHistory = new ArrayDeque<>();
    private final ArrayDeque<Float> frozenRawFrequencyHistory = new ArrayDeque<>();
    private final ArrayDeque<Float> irProxyHistory = new ArrayDeque<>();
    private final ArrayDeque<ScopePoint> scopePoints = new ArrayDeque<>();
    private final List<ArrayDeque<Float>> channelRatioHistory = new ArrayList<>();
    private List<ScopePoint> frozenScopePoints = new ArrayList<>();
    private boolean scopeDensityMode = true;
    private boolean scopeFrozen = false;
    private boolean flickerFrozen = false;
    private FlickerAnalyzer.Result frozenFlickerAnalysis;
    private final ArrayDeque<Long> flickerEventTimes = new ArrayDeque<>();
    private final ArrayDeque<String> csvRows = new ArrayDeque<>();
    private final ArrayDeque<String> rawCsvRows = new ArrayDeque<>();
    private final ArrayDeque<String> alsCsvRows = new ArrayDeque<>();

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private boolean refreshScheduled = false;
    private boolean resumed;
    private boolean monitoringEnabled = true;
    private boolean autoStartCapture;
    private boolean stoppingCapture;
    private Thread rootRequest;
    private String rootFailure;
    private boolean flickerCaptureError;
    private boolean irCaptureError;
    private boolean receivedFlickerSamples;
    // Reset before starting the stdout worker, which reports the first sample once per run.
    private boolean receivedFlickerSamplesOnWorker;
    private boolean receivedIrSamples;
    private String flickerDiagnostic = "Capture stopped";
    private String alsDiagnostic = "Capture stopped";

    private ScrollView pageScroll;
    private final int[] tabScrollPositions = new int[4];
    private Dialog diagnosticsDialog;
    private TextView statusText;
    private TextView flickerDiagnosticStatus;
    private TextView irCaptureStatus;
    private Button irCaptureButton;
    private Button trailModeButton;
    private Button densityModeButton;
    private final TextView[] channelCounts = new TextView[CHANNEL_NAMES.length];
    private final TextView[] channelRatios = new TextView[CHANNEL_NAMES.length];
    private static final int WHITE_SAMPLES = 10;
    private static final String[] GAIN_KEYS = {"red", "green", "blue"};
    private final float[] rgbGains = {1f, 1f, 1f};
    private final ArrayDeque<float[]> whiteSamples = new ArrayDeque<>();
    private SharedPreferences whiteBalance;
    private float[] displayChannels = new float[0];
    private Button setWhiteButton;
    private Button resetWhiteButton;
    private TextView whiteStatus;
    private float[] frozenScopeChannels = new float[0];
    private final List<ArrayDeque<Float>> frozenChannelRatioHistory = new ArrayList<>();
    private TextView luxValue;
    private TextView luxDescription;
    private TextView cctValue;
    private TextView cctDescription;
    private TextView eventRateText;
    private TextView accuracyText;
    private TextView rawText;
    private TextView sensorInfoText;
    private TrendView cctTrendView;
    private TrendView rawTrendView;
    private TrendView irTrendView;
    private ChannelParadeView channelParadeView;
    private VectorscopeView vectorscopeView;
    private TextView frequencyFamilyValue;
    private TextView irValue;
    private TextView widebandRatioValue;
    private TextView exposureDetails;
    private TextView vendorFlickerDebugText;
    private Button scopeFreezeButton;
    private Button flickerFreezeButton;
    private LinearLayout rootLayout;
    private LinearLayout navBar;
    private final List<LinearLayout> tabPages = new ArrayList<>();
    private final List<TextView> tabButtons = new ArrayList<>();
    private int activeTab = METER_TAB;
    private long lastAlsDiagnosticNs = 0L;
    private Button monitorButton;
    private LinearLayout advancedDetails;
    private LuxChart chart;
    private SeeFlickerCapture seeCapture;
    private SeeAlsCapture seeAlsCapture;
    private SeeAlsCapture.Diagnostics latestCctDiagnostics;
    private TextView rawCaptureStatus;
    private TextView rawFrequencyValue;
    private TextView rawConfidenceValue;
    private TextView pwmValue;
    private TextView dutyValue;
    private SignalBars signalBars;
    private TextView rawModulationValue;
    private TextView dspFrequencyText;
    private TextView alsCaptureStatus;
    private WaveformView waveformView;
    private Button rawCaptureButton;
    private SpectrumView spectrumView;
    private HorizontalScrollView peakStrip;
    private final TextView[] peakLabels = new TextView[FlickerAnalyzer.MAX_PEAKS];
    private FlickerAnalyzer.Result latestFlickerAnalysis;
    private double dspFrequencyHz = Double.NaN;
    private int dspFrequencyStatus = -1;
    private float filteredIrProxy = Float.NaN;
    private float filteredWidebandRatio = Float.NaN;
    private final SignalFilters.Median5Ema irProxyFilter = new SignalFilters.Median5Ema(0.45f);
    private final SignalFilters.Median5Ema widebandRatioFilter = new SignalFilters.Median5Ema(0.45f);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window window = getWindow();
        window.setStatusBarColor(BG);
        window.setNavigationBarColor(BG);
        window.getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        autoStartCapture = savedInstanceState == null
                ? getSharedPreferences("capture", MODE_PRIVATE).getBoolean("automatic", true)
                : savedInstanceState.getBoolean("captureWanted");
        keepScreenOn = savedInstanceState == null || savedInstanceState.getBoolean("keepScreenOn");
        monitoringEnabled = savedInstanceState == null || savedInstanceState.getBoolean("monitoringEnabled");
        if (keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        sensorManager = (SensorManager) getSystemService(SENSOR_SERVICE);
        for (int i = 1; i < CHANNEL_NAMES.length; i++) channelRatioHistory.add(new ArrayDeque<>());
        seeCapture = new SeeFlickerCapture(this, new SeeFlickerCapture.Listener() {
            @Override public void onStatus(String message, boolean running, boolean error) {
                runOnUiThread(() -> {
                    flickerDiagnostic = message;
                    if (error || !running) flickerCaptureError = error;
                    updateCaptureControls();
                    scheduleRefresh();
                });
            }
            @Override public void onRawRecord(String csvLine) {
                synchronized (rawCsvRows) {
                    rawCsvRows.addLast(csvLine);
                    while (rawCsvRows.size() > 1200) rawCsvRows.removeFirst();
                }
                if (!receivedFlickerSamplesOnWorker) {
                    receivedFlickerSamplesOnWorker = true;
                    uiHandler.post(() -> {
                        receivedFlickerSamples = true;
                        scheduleRefresh();
                    });
                }
            }
            @Override public void onAnalysis(FlickerAnalyzer.Result result) {
                runOnUiThread(() -> {
                    latestFlickerAnalysis = result;
                    pushHistory(rawFrequencyHistory, result.hasPeak ? (float) result.frequencyHz : Float.NaN);
                    scheduleRefresh();
                });
            }
            @Override public void onDspFrequency(double frequencyHz, int status) {
                runOnUiThread(() -> {
                    dspFrequencyHz = frequencyHz;
                    dspFrequencyStatus = status;
                    scheduleRefresh();
                });
            }
        });
        seeAlsCapture = new SeeAlsCapture(this, new SeeAlsCapture.Listener() {
            @Override public void onStatus(String message, boolean running, boolean error) {
                runOnUiThread(() -> {
                    alsDiagnostic = message;
                    if (error || !running) irCaptureError = error;
                    updateCaptureControls();
                    scheduleRefresh();
                });
            }
            @Override public void onDiagnostics(SeeAlsCapture.Diagnostics diagnostics) {
                runOnUiThread(() -> {
                    latestCctDiagnostics = diagnostics;
                    receivedIrSamples = true;
                    long ts = SystemClock.elapsedRealtimeNanos();
                    lastAlsDiagnosticNs = ts;
                    if (diagnostics != null && Double.isFinite(diagnostics.irProxy)) {
                        filteredIrProxy = irProxyFilter.update((float) diagnostics.irProxy, ts);
                        pushHistory(irProxyHistory, filteredIrProxy);
                    }
                    if (diagnostics != null && Double.isFinite(diagnostics.wideband) &&
                            Double.isFinite(diagnostics.clear) && diagnostics.clear > 0) {
                        filteredWidebandRatio = widebandRatioFilter.update(
                                (float) (diagnostics.wideband / diagnostics.clear), ts);
                    }
                    scheduleRefresh();
                });
            }
            @Override public void onRawRecord(String csvLine) {
                synchronized (alsCsvRows) {
                    alsCsvRows.addLast(csvLine);
                    while (alsCsvRows.size() > 4000) alsCsvRows.removeFirst();
                }
            }
        });
        whiteBalance = getSharedPreferences("rgb_white", MODE_PRIVATE);
        for (int i = 0; i < rgbGains.length; i++) {
            rgbGains[i] = whiteBalance.getFloat(GAIN_KEYS[i], 1f);
        }
        buildInterface();
        discoverSensors();
        if (savedInstanceState != null) showTab(savedInstanceState.getInt("activeTab"));
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (monitoringEnabled) startMonitoring();
        if (autoStartCapture) {
            autoStartCapture = false;
            requestCapture();
        }
        refreshUi();
    }

    @Override
    protected void onPause() {
        resumed = false;
        stopMonitoring();
        // Keep capture alive while Magisk or the document picker is in front.
        super.onPause();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("captureWanted", !stoppingCapture && (rootRequest != null || isCapturing()));
        state.putBoolean("keepScreenOn", keepScreenOn);
        state.putBoolean("monitoringEnabled", monitoringEnabled);
        state.putInt("activeTab", activeTab);
    }

    @Override
    protected void onDestroy() {
        if (rootRequest != null) rootRequest.interrupt();
        rootRequest = null;
        seeCapture.stop();
        seeAlsCapture.stop();
        if (diagnosticsDialog != null) diagnosticsDialog.dismiss();
        uiHandler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void buildInterface() {
        rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        rootLayout.setBackgroundColor(BG);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(18), dp(12), dp(18), dp(8));
        header.setBackgroundColor(BG);
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("Lightmeter", 24, TEXT, true);
        titleRow.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));
        Button menu = actionButton("Menu", CARD_ALT);
        menu.setOnClickListener(v -> showMenu(menu));
        titleRow.addView(menu, new LinearLayout.LayoutParams(-2, dp(48)));
        header.addView(titleRow);
        statusText = text("Starting sensors…", 11, MUTED, false);
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(-1, -2);
        statusLp.topMargin = dp(4);
        header.addView(statusText, statusLp);
        rootLayout.addView(header);

        pageScroll = new ScrollView(this);
        pageScroll.setFillViewport(true);
        pageScroll.setClipToPadding(false);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(-1, 0, 1f);
        rootLayout.addView(pageScroll, scrollLp);
        LinearLayout pageHost = new LinearLayout(this);
        pageHost.setOrientation(LinearLayout.VERTICAL);
        pageHost.setPadding(dp(16), dp(8), dp(16), dp(20));
        pageScroll.addView(pageHost, new ScrollView.LayoutParams(-1, -2));

        // 01 — METER
        LinearLayout meterPage = newPage();
        LinearLayout luxCard = card();
        addSectionTitle(luxCard, "Illuminance");
        LinearLayout luxLine = new LinearLayout(this);
        luxLine.setGravity(Gravity.BOTTOM | Gravity.CENTER_VERTICAL);
        luxValue = text("—", 48, TEXT, true);
        luxLine.addView(luxValue);
        TextView luxUnit = text("lx", 16, CYAN, true);
        luxUnit.setPadding(dp(7), 0, 0, dp(8));
        luxLine.addView(luxUnit);
        luxCard.addView(luxLine);
        luxDescription = text("Waiting for a measurement", 12, MUTED, false);
        addGap(luxCard, 2);
        luxCard.addView(luxDescription);
        addGap(luxCard, 14);
        chart = new LuxChart(this);
        luxCard.addView(chart, new LinearLayout.LayoutParams(-1, dp(112)));
        meterPage.addView(luxCard);
        addGap(meterPage, 10);

        LinearLayout cctCard = card();
        addSectionTitle(cctCard, "Colour temperature");
        cctValue = text("—", 34, TEXT, true);
        cctCard.addView(cctValue);
        cctDescription = text("Waiting for a colour-temperature measurement", 12, MUTED, false);
        addGap(cctCard, 2);
        cctCard.addView(cctDescription);
        addGap(cctCard, 10);
        cctTrendView = new TrendView(this, CYAN, "Waiting for temperature history", " K");
        cctCard.addView(cctTrendView, new LinearLayout.LayoutParams(-1, dp(66)));
        meterPage.addView(cctCard);
        pageHost.addView(meterPage);
        tabPages.add(meterPage);

        LinearLayout rgbPage = newPage();
        LinearLayout scopeCard = card();
        addSectionTitle(scopeCard, "RGB vectorscope");
        vectorscopeView = new VectorscopeView(this);
        scopeCard.addView(vectorscopeView, new LinearLayout.LayoutParams(-1, dp(292)));
        scopeCard.addView(text("Relative RGB gamut", 11, MUTED, false));
        addGap(scopeCard, 8);
        LinearLayout scopeModes = new LinearLayout(this);
        trailModeButton = actionButton("Trail", CARD_ALT);
        densityModeButton = actionButton("Density", CARD_ALT);
        trailModeButton.setOnClickListener(v -> setScopeMode(false));
        densityModeButton.setOnClickListener(v -> setScopeMode(true));
        scopeModes.addView(trailModeButton, new LinearLayout.LayoutParams(0, dp(48), 1f));
        addPairedButton(scopeModes, densityModeButton);
        scopeCard.addView(scopeModes);
        addGap(scopeCard, 6);
        LinearLayout scopeControls = new LinearLayout(this);
        scopeFreezeButton = actionButton("Freeze", CARD_ALT);
        scopeFreezeButton.setOnClickListener(v -> toggleScopeFreeze());
        scopeControls.addView(scopeFreezeButton, new LinearLayout.LayoutParams(0, dp(48), 1f));
        Button scopeClear = actionButton("Clear trace", CARD_ALT);
        scopeClear.setOnClickListener(v -> {
            scopePoints.clear();
            frozenScopePoints.clear();
            refreshRgb();
        });
        addPairedButton(scopeControls, scopeClear);
        scopeCard.addView(scopeControls);
        rgbPage.addView(scopeCard);
        addGap(rgbPage, 10);

        LinearLayout balanceCard = card();
        addSectionTitle(balanceCard, "Channel balance");
        whiteStatus = text("", 12, MUTED, false);
        balanceCard.addView(whiteStatus);
        addGap(balanceCard, 6);
        LinearLayout whiteControls = new LinearLayout(this);
        setWhiteButton = actionButton("Set white", CARD_ALT);
        setWhiteButton.setOnClickListener(v -> changeWhiteBalance(false));
        whiteControls.addView(setWhiteButton, new LinearLayout.LayoutParams(0, dp(48), 1f));
        resetWhiteButton = actionButton("Reset white", CARD_ALT);
        resetWhiteButton.setOnClickListener(v -> changeWhiteBalance(true));
        addPairedButton(whiteControls, resetWhiteButton);
        balanceCard.addView(whiteControls);
        addGap(balanceCard, 8);
        balanceCard.addView(channelRow(text("Channel", 11, MUTED, true),
                text("Counts", 11, MUTED, true), text("% of CLEAR", 11, MUTED, true)));
        for (int i = 0; i < CHANNEL_NAMES.length; i++) {
            channelCounts[i] = text("—", 13, TEXT, false);
            channelRatios[i] = text("—", 13, TEXT, false);
            balanceCard.addView(channelRow(text(CHANNEL_NAMES[i], 11, CHANNEL_COLORS[i], true),
                    channelCounts[i], channelRatios[i]));
        }
        rgbPage.addView(balanceCard);
        addGap(rgbPage, 10);

        LinearLayout historyCard = card();
        channelParadeView = new ChannelParadeView(this);
        channelParadeView.setVisibility(View.GONE);
        Button historyButton = actionButton("Show channel history", CARD_ALT);
        historyButton.setOnClickListener(v -> {
            boolean show = channelParadeView.getVisibility() != View.VISIBLE;
            channelParadeView.setVisibility(show ? View.VISIBLE : View.GONE);
            historyButton.setText(show ? "Hide channel history" : "Show channel history");
            if (show) refreshRgb();
        });
        historyCard.addView(historyButton, new LinearLayout.LayoutParams(-1, dp(48)));
        historyCard.addView(channelParadeView, new LinearLayout.LayoutParams(-1, dp(218)));
        rgbPage.addView(historyCard);
        pageHost.addView(rgbPage);
        tabPages.add(rgbPage);
        setScopeMode(scopeDensityMode);

        // 04 — FLICKER
        LinearLayout flickerPage = newPage();
        LinearLayout frequencyCard = card();
        addSectionTitle(frequencyCard, "Flicker frequency");
        rawFrequencyValue = text("—", 44, TEXT, true);
        frequencyCard.addView(rawFrequencyValue);
        frequencyFamilyValue = text("", 12, CYAN, true);
        frequencyFamilyValue.setVisibility(View.GONE);
        frequencyCard.addView(frequencyFamilyValue);
        rawCaptureStatus = text("Capture stopped", 12, MUTED, false);
        frequencyCard.addView(rawCaptureStatus);
        rawCaptureButton = addCaptureButton(frequencyCard);
        addGap(frequencyCard, 12);
        rawModulationValue = addMetric(frequencyCard, "Modulation depth");
        pwmValue = addMetric(frequencyCard, "PWM");
        dutyValue = addMetric(frequencyCard, "Duty cycle");
        LinearLayout signalRow = new LinearLayout(this);
        signalRow.setGravity(Gravity.CENTER_VERTICAL);
        signalRow.addView(text("Peak prominence", 12, MUTED, false),
                new LinearLayout.LayoutParams(0, -2, 1f));
        rawConfidenceValue = text("—", 13, TEXT, true);
        signalRow.addView(rawConfidenceValue);
        signalBars = new SignalBars(this);
        signalRow.addView(signalBars, new LinearLayout.LayoutParams(dp(42), dp(20)));
        frequencyCard.addView(signalRow);
        addGap(frequencyCard, 10);
        flickerFreezeButton = actionButton("Freeze display", CARD_ALT);
        flickerFreezeButton.setTextColor(TEXT);
        flickerFreezeButton.setOnClickListener(v -> toggleFlickerFreeze());
        frequencyCard.addView(flickerFreezeButton, new LinearLayout.LayoutParams(-1, dp(48)));
        flickerPage.addView(frequencyCard);
        addGap(flickerPage, 10);

        LinearLayout waveformCard = card();
        addSectionTitle(waveformCard, "Waveform");
        waveformView = new WaveformView(this);
        waveformCard.addView(waveformView, new LinearLayout.LayoutParams(-1, dp(112)));
        flickerPage.addView(waveformCard);
        addGap(flickerPage, 10);

        LinearLayout spectrumCard = card();
        addSectionTitle(spectrumCard, "Spectrum");
        peakStrip = new HorizontalScrollView(this);
        LinearLayout peaks = new LinearLayout(this);
        for (int i = 0; i < peakLabels.length; i++) {
            TextView label = text("", 14, TEXT, true);
            label.setPadding(0, 0, dp(14), dp(10));
            peaks.addView(label);
            peakLabels[i] = label;
        }
        peakStrip.addView(peaks);
        peakStrip.setVisibility(View.GONE);
        spectrumCard.addView(peakStrip, new LinearLayout.LayoutParams(-1, -2));
        spectrumView = new SpectrumView(this);
        spectrumCard.addView(spectrumView, new LinearLayout.LayoutParams(-1, dp(142)));
        flickerPage.addView(spectrumCard);
        addGap(flickerPage, 10);

        LinearLayout trendCard = card();
        addSectionTitle(trendCard, "Frequency history");
        rawTrendView = new TrendView(this, AMBER, "Waiting for frequency history", " Hz");
        trendCard.addView(rawTrendView, new LinearLayout.LayoutParams(-1, dp(72)));
        flickerPage.addView(trendCard);
        addGap(flickerPage, 10);

        pageHost.addView(flickerPage);
        tabPages.add(flickerPage);

        LinearLayout irPage = newPage();
        LinearLayout irCard = card();
        addSectionTitle(irCard, "Relative IR index");
        irValue = text("—", 44, TEXT, true);
        irCard.addView(irValue);
        irCard.addView(text("Unitless firmware estimate. Use it to compare light sources. It does not measure infrared power.", 12, MUTED, false));
        addGap(irCard, 8);
        irCaptureStatus = text("Capture stopped", 12, MUTED, false);
        irCard.addView(irCaptureStatus);
        irCaptureButton = addCaptureButton(irCard);
        addGap(irCard, 12);
        addSectionTitle(irCard, "IR index history");
        irTrendView = new TrendView(this, 0xFF82529E, "Waiting for IR history", "");
        irCard.addView(irTrendView, new LinearLayout.LayoutParams(-1, dp(108)));
        irPage.addView(irCard);
        pageHost.addView(irPage);
        tabPages.add(irPage);

        buildDiagnostics();

        // Fixed bottom navigation; one destination per task.
        navBar = new LinearLayout(this);
        navBar.setOrientation(LinearLayout.HORIZONTAL);
        navBar.setPadding(dp(8), dp(6), dp(8), dp(8));
        navBar.setBackgroundColor(CARD);
        String[] labels = {"Meter", "RGB", "Flicker", "IR"};
        for (int i = 0; i < labels.length; i++) {
            final int index = i;
            TextView item = text(labels[i], 14, MUTED, true);
            item.setMinHeight(dp(48));
            item.setGravity(Gravity.CENTER);
            item.setPadding(dp(2), dp(10), dp(2), dp(10));
            LinearLayout.LayoutParams itemLp = new LinearLayout.LayoutParams(0, -2, 1f);
            if (i > 0) itemLp.leftMargin = dp(3);
            navBar.addView(item, itemLp);
            tabButtons.add(item);
            item.setOnClickListener(v -> showTab(index));
        }
        rootLayout.addView(navBar);
        setContentView(rootLayout);
        showTab(METER_TAB);
    }

    private LinearLayout newPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setVisibility(View.GONE);
        return page;
    }

    private void showTab(int index) {
        if (index < 0 || index >= tabPages.size()) return;
        tabScrollPositions[activeTab] = pageScroll.getScrollY();
        activeTab = index;
        for (int i = 0; i < tabPages.size(); i++) {
            boolean selected = i == index;
            tabPages.get(i).setVisibility(selected ? View.VISIBLE : View.GONE);
            TextView button = tabButtons.get(i);
            button.setSelected(selected);
            button.setTextColor(selected ? Color.WHITE : MUTED);
            button.setBackground(roundRect(selected ? CYAN : BG, 9));
        }
        refreshUi();
        pageScroll.post(() -> {
            if (activeTab == index) pageScroll.scrollTo(0, tabScrollPositions[index]);
        });
    }

    private void addPairedButton(LinearLayout row, Button button) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        lp.leftMargin = dp(7);
        row.addView(button, lp);
    }

    private void setScopeMode(boolean density) {
        scopeDensityMode = density;
        styleScopeMode(trailModeButton, !density);
        styleScopeMode(densityModeButton, density);
        vectorscopeView.setDensityMode(density);
    }

    private void styleScopeMode(Button button, boolean selected) {
        button.setSelected(selected);
        button.setBackground(roundRect(selected ? CYAN : CARD_ALT, 10));
        button.setTextColor(selected ? Color.WHITE : TEXT);
    }

    private void toggleScopeFreeze() {
        scopeFrozen = !scopeFrozen;
        if (scopeFrozen) {
            frozenScopePoints = new ArrayList<>(scopePoints);
            frozenScopeChannels = displayChannels;
            frozenChannelRatioHistory.clear();
            for (ArrayDeque<Float> history : channelRatioHistory) {
                frozenChannelRatioHistory.add(new ArrayDeque<>(history));
            }
        }
        scopeFreezeButton.setText(scopeFrozen ? "Resume" : "Freeze");
        refreshRgb();
    }

    private void toggleFlickerFreeze() {
        flickerFrozen = !flickerFrozen;
        if (flickerFrozen) {
            frozenFlickerAnalysis = latestFlickerAnalysis;
            frozenRawFrequencyHistory.clear();
            frozenRawFrequencyHistory.addAll(rawFrequencyHistory);
        } else {
            frozenFlickerAnalysis = null;
            frozenRawFrequencyHistory.clear();
        }
        flickerFreezeButton.setText(flickerFrozen ? "Resume display" : "Freeze display");
        refreshUi();
    }

    private void changeWhiteBalance(boolean reset) {
        if (scopeFrozen) return;
        float[] gains = {1f, 1f, 1f};
        if (!reset) {
            if (!monitoring || whiteSamples.size() < WHITE_SAMPLES
                    || SystemClock.elapsedRealtimeNanos() - lastStreamNs > 1_000_000_000L) {
                Toast.makeText(this, "Hold the sensor under steady white light and try again.",
                        Toast.LENGTH_SHORT).show();
                return;
            }
            for (int i = 0; i < gains.length; i++) {
                float sum = 0;
                float min = Float.MAX_VALUE;
                float max = 0;
                for (float[] sample : whiteSamples) {
                    float fraction = sample[i + 3] / (sample[3] + sample[4] + sample[5]);
                    sum += fraction;
                    min = Math.min(min, fraction);
                    max = Math.max(max, fraction);
                }
                if (max > min * 1.1f) {
                    Toast.makeText(this, "Light is changing. Hold steady and try again.",
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                // Match each channel to the mean response of the neutral reference.
                gains[i] = WHITE_SAMPLES / (3f * sum);
            }
        }
        SharedPreferences.Editor editor = whiteBalance.edit().clear();
        for (int i = 0; i < gains.length; i++) {
            rgbGains[i] = gains[i];
            if (!reset) editor.putFloat(GAIN_KEYS[i], gains[i]);
        }
        editor.apply();
        scopePoints.clear();
        for (ArrayDeque<Float> history : channelRatioHistory) history.clear();
        updateDisplayChannels();
        refreshRgb();
    }

    private void recordChannelSample() {
        boolean valid = streamValues.length >= CLEAR_CHANNEL + CHANNEL_NAMES.length;
        for (int i = 2; valid && i <= 5; i++) {
            valid = streamValues[i] > 0 && streamValues[i] < 65535;
        }
        if (valid) {
            whiteSamples.addLast(streamValues);
            if (whiteSamples.size() > WHITE_SAMPLES) whiteSamples.removeFirst();
        } else {
            whiteSamples.clear();
        }
        updateDisplayChannels();
    }

    private void updateDisplayChannels() {
        displayChannels = filteredStreamValues.clone();
        if (displayChannels.length < CLEAR_CHANNEL + CHANNEL_NAMES.length) return;
        for (int i = 0; i < rgbGains.length; i++) displayChannels[i + 3] *= rgbGains[i];
        for (int i = 1; i < CHANNEL_NAMES.length; i++) {
            pushHistory(channelRatioHistory.get(i - 1), channelRatio(displayChannels, i));
        }
        float r = displayChannels[3];
        float g = displayChannels[4];
        float b = displayChannels[5];
        float sum = r + g + b;
        if (!isFiniteNonNegative(r) || !isFiniteNonNegative(g) || !isFiniteNonNegative(b)
                || !Float.isFinite(sum) || sum <= 0f) return;
        float x = (2f * (r / sum) - g / sum - b / sum) * 0.5f;
        float y = (float) (Math.sqrt(3.0) * ((g - b) / sum) * 0.5);
        float max = Math.max(r, Math.max(g, b));
        int cr = Math.round(r / max * 255f);
        int cg = Math.round(g / max * 255f);
        int cb = Math.round(b / max * 255f);
        scopePoints.addLast(new ScopePoint(x, y, Color.rgb(cr, cg, cb)));
        while (scopePoints.size() > 360) scopePoints.removeFirst();
    }

    private float channelRatio(float[] values, int index) {
        float clear = values[CLEAR_CHANNEL];
        float count = values[CLEAR_CHANNEL + index];
        if (!isFiniteNonNegative(count) || !Float.isFinite(clear) || clear <= 0) return Float.NaN;
        return count / clear * 100f;
    }

    private Button addCaptureButton(LinearLayout card) {
        addGap(card, 6);
        Button button = actionButton("Start capture", CYAN);
        button.setOnClickListener(v -> toggleSeeCapture());
        card.addView(button, new LinearLayout.LayoutParams(-1, dp(48)));
        return button;
    }

    private boolean isCapturing() {
        return seeCapture.isRunning() || seeAlsCapture.isRunning();
    }

    private void toggleSeeCapture() {
        if (stoppingCapture) return;
        if (rootRequest != null) {
            rootRequest.interrupt();
            rootRequest = null;
            refreshUi();
        } else if (isCapturing()) {
            stoppingCapture = true;
            seeCapture.stop();
            seeAlsCapture.stop();
            refreshUi();
        } else {
            requestCapture();
        }
    }

    private void requestCapture() {
        if (rootRequest != null || isCapturing()) return;
        rootFailure = null;
        rootRequest = new Thread(() -> {
            Thread request = Thread.currentThread();
            Process process = null;
            String failure;
            try {
                process = new ProcessBuilder("su", "-c", "test \"$(id -u)\" = 0").start();
                failure = process.waitFor() == 0 ? null : "Allow Lightmeter in your root manager, then retry.";
            } catch (IOException e) {
                failure = "Root unavailable. Meter and RGB can still use Android sensors.";
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } finally {
                if (process != null) process.destroy();
            }
            String result = failure;
            uiHandler.post(() -> {
                if (rootRequest != request) return;
                rootRequest = null;
                rootFailure = result;
                if (rootFailure == null) startSeeCapture();
                refreshUi();
            });
        }, "lightmeter-root-request");
        rootRequest.start();
        refreshUi();
    }

    private void startSeeCapture() {
        flickerCaptureError = false;
        irCaptureError = false;
        receivedFlickerSamples = false;
        receivedFlickerSamplesOnWorker = false;
        receivedIrSamples = false;
        latestFlickerAnalysis = null;
        rawFrequencyHistory.clear();
        filteredIrProxy = Float.NaN;
        filteredWidebandRatio = Float.NaN;
        lastAlsDiagnosticNs = 0;
        latestCctDiagnostics = null;
        irProxyFilter.reset();
        widebandRatioFilter.reset();
        irProxyHistory.clear();
        seeCapture.start();
        seeAlsCapture.start();
    }

    private void updateCaptureControls() {
        if (stoppingCapture && !isCapturing()) stoppingCapture = false;
        if (!resumed) return;
        String action = rootRequest != null ? "Cancel request" : isCapturing() ? "Stop capture" : "Start capture";
        Button button = activeTab == FLICKER_TAB ? rawCaptureButton : activeTab == IR_TAB ? irCaptureButton : null;
        if (button != null) {
            button.setText(action);
            button.setEnabled(!stoppingCapture);
        }
    }

    private String captureStatus(boolean running, boolean error, String activeMessage) {
        if (rootRequest != null) return "Waiting for root approval…";
        if (stoppingCapture) return "Stopping capture…";
        if (rootFailure != null) return rootFailure;
        if (error) return "Capture failed. See Diagnostics.";
        return running ? activeMessage : "Capture stopped";
    }

    private void showMenu(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add("Diagnostics").setOnMenuItemClickListener(item -> {
            diagnosticsDialog.show();
            refreshDiagnostics();
            return true;
        });
        SubMenu export = menu.getMenu().addSubMenu("Export");
        export.add("Export measurements").setOnMenuItemClickListener(item -> {
            exportCsv();
            return true;
        });
        export.add("Export raw flicker").setOnMenuItemClickListener(item -> {
            exportRawCsv();
            return true;
        });
        export.add("Export ALS / IR diagnostics").setOnMenuItemClickListener(item -> {
            exportAlsCsv();
            return true;
        });
        menu.getMenu().add("Help & about").setOnMenuItemClickListener(item -> {
            new AlertDialog.Builder(this)
                    .setTitle("Lightmeter 1.5.0")
                    .setMessage("Meter and RGB use Android sensors. Available readings vary by phone. "
                            + "For RGB, hold the sensor under steady neutral light for two seconds, then tap Set white."
                            + "\n\nFlicker and IR use optional root access on supported Xiaomi phones. "
                            + "Stop capture ends both streams. Freeze holds the display while sampling continues."
                            + "\n\nAmber marks the strongest peak. Other peaks can be harmonics. "
                            + "The bars show how far the peak rises above nearby noise. "
                            + "If the sensor clips, move away from the light."
                            + "\n\nReadings stay on this device. Use Menu → Export to save CSV files."
                            + "\n\nMIT License · © 2026 iriscot and Lightmeter contributors"
                            + "\ngithub.com/iriscot/lightmeter")
                    .setPositiveButton("Close", null).show();
            return true;
        });
        menu.show();
    }

    private void buildDiagnostics() {
        diagnosticsDialog = new Dialog(this);
        diagnosticsDialog.setTitle("Diagnostics");
        ScrollView scroll = new ScrollView(this);
        LinearLayout content = newPage();
        content.setVisibility(View.VISIBLE);
        content.setPadding(dp(16), dp(12), dp(16), dp(12));
        scroll.addView(content);
        diagnosticsDialog.setContentView(scroll);

        LinearLayout capture = card();
        addSectionTitle(capture, "Capture status");
        flickerDiagnosticStatus = text("", 12, TEXT, false);
        alsCaptureStatus = text("", 12, TEXT, false);
        exposureDetails = text("", 12, TEXT, false);
        widebandRatioValue = text("", 12, TEXT, false);
        eventRateText = text("", 11, MUTED, false);
        accuracyText = text("", 11, MUTED, false);
        dspFrequencyText = text("", 11, MUTED, false);
        vendorFlickerDebugText = text("", 11, MUTED, false);
        for (TextView row : new TextView[] {flickerDiagnosticStatus, alsCaptureStatus,
                widebandRatioValue, exposureDetails, eventRateText, accuracyText, dspFrequencyText, vendorFlickerDebugText}) {
            capture.addView(row);
            addGap(capture, 6);
        }
        capture.addView(text("Nominal flicker sample rate: 2 kHz", 11, MUTED, false));
        content.addView(capture);
        addGap(content, 8);

        LinearLayout controls = card();
        monitorButton = actionButton(monitoringEnabled ? "Pause sensors" : "Resume sensors", CARD_ALT);
        monitorButton.setOnClickListener(v -> {
            monitoringEnabled = !monitoringEnabled;
            if (monitoringEnabled) startMonitoring(); else stopMonitoring();
            refreshUi();
        });
        controls.addView(monitorButton, new LinearLayout.LayoutParams(-1, dp(48)));
        Switch screen = new Switch(this);
        screen.setText("Keep screen on");
        screen.setMinHeight(dp(48));
        screen.setChecked(keepScreenOn);
        screen.setOnCheckedChangeListener((button, checked) -> {
            keepScreenOn = checked;
            if (checked) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        });
        controls.addView(screen);
        SharedPreferences captureSettings = getSharedPreferences("capture", MODE_PRIVATE);
        Switch automatic = new Switch(this);
        automatic.setText("Start root capture on launch");
        automatic.setMinHeight(dp(48));
        automatic.setChecked(captureSettings.getBoolean("automatic", true));
        automatic.setOnCheckedChangeListener((button, checked) ->
                captureSettings.edit().putBoolean("automatic", checked).apply());
        controls.addView(automatic);
        content.addView(controls);
        addGap(content, 8);

        advancedDetails = newPage();
        advancedDetails.setVisibility(View.GONE);
        Button details = actionButton("Show sensor details", CARD_ALT);
        details.setOnClickListener(v -> {
            boolean show = advancedDetails.getVisibility() != View.VISIBLE;
            advancedDetails.setVisibility(show ? View.VISIBLE : View.GONE);
            details.setText(show ? "Hide sensor details" : "Show sensor details");
            if (show) refreshDiagnostics();
        });
        content.addView(details, new LinearLayout.LayoutParams(-1, dp(48)));
        LinearLayout inventory = card();
        addSectionTitle(inventory, "Sensor inventory");
        sensorInfoText = text("", 11, MUTED, false);
        inventory.addView(sensorInfoText);
        advancedDetails.addView(inventory);
        LinearLayout raw = card();
        addSectionTitle(raw, "Raw payloads");
        rawText = text("", 10, MUTED, false);
        rawText.setTypeface(Typeface.MONOSPACE);
        raw.addView(rawText);
        advancedDetails.addView(raw);
        content.addView(advancedDetails);
    }

    private void discoverSensors() {
        List<Sensor> all = sensorManager.getSensorList(Sensor.TYPE_ALL);
        cctSensor = findSensor(all, "xiaomi.sensor.back_cct", false);
        streamSensor = findSensor(all, "xiaomi.sensor.back_cct_strm", false);
        flickerSensor = findSensor(all, "xiaomi.sensor.flicker", false);

        // Prefer the TCS3408 rear ambient sensor. Fall back to Android's default light sensor.
        for (Sensor sensor : all) {
            String name = safeLower(sensor.getName());
            String stringType = safeLower(sensor.getStringType());
            if (!sensor.isWakeUpSensor() &&
                    (name.contains("tcs3408") && name.contains("ambient") ||
                     stringType.contains("back_ambient"))) {
                ambientSensor = sensor;
                break;
            }
        }
        if (ambientSensor == null) {
            Sensor fallback = sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT);
            if (fallback != null && !fallback.isWakeUpSensor()) ambientSensor = fallback;
        }

        sensorInfoText.setText(buildSensorInventory(all));
    }

    private Sensor findSensor(List<Sensor> all, String stringType, boolean wakeUp) {
        for (Sensor sensor : all) {
            if (stringType.equals(sensor.getStringType()) && sensor.isWakeUpSensor() == wakeUp) {
                return sensor;
            }
        }
        return null;
    }

    private String buildSensorInventory(List<Sensor> all) {
        StringBuilder out = new StringBuilder();
        int found = 0;
        for (Sensor sensor : all) {
            String st = safeLower(sensor.getStringType());
            if (st.contains("xiaomi.sensor.back_cct") || st.contains("xiaomi.sensor.flicker") ||
                    safeLower(sensor.getName()).contains("tcs3408")) {
                found++;
                out.append(sensor.getName()).append('\n')
                   .append("  ").append(sensor.getStringType())
                   .append(" · ").append(reportingMode(sensor.getReportingMode()))
                   .append(sensor.isWakeUpSensor() ? " · wake-up" : " · non-wakeup")
                   .append("\n  min/max: ").append(sensor.getMinDelay())
                   .append(" / ").append(sensor.getMaxDelay()).append(" µs\n\n");
            }
        }
        if (found == 0) out.append("No Xiaomi TCS3408 sensor endpoints found.\n");
        out.append("\nSelected listeners:\n")
           .append("CCT: ").append(cctSensor != null ? "available" : "not found").append('\n')
           .append("CCT stream: ").append(streamSensor != null ? "available" : "not found").append('\n')
           .append("Flicker: ").append(flickerSensor != null ? "available" : "not found").append('\n')
           .append("Ambient: ").append(ambientSensor != null ? ambientSensor.getName() : "not found");
        return out.toString();
    }

    private String reportingMode(int mode) {
        if (mode == Sensor.REPORTING_MODE_CONTINUOUS) return "continuous";
        if (mode == Sensor.REPORTING_MODE_ON_CHANGE) return "on-change";
        if (mode == Sensor.REPORTING_MODE_ONE_SHOT) return "one-shot";
        return "special";
    }

    private void startMonitoring() {
        if (monitoring || sensorManager == null) return;
        monitoring = true;
        int registered = 0;
        if (cctSensor != null && sensorManager.registerListener(this, cctSensor, SensorManager.SENSOR_DELAY_NORMAL)) registered++;
        if (streamSensor != null && sensorManager.registerListener(this, streamSensor, STREAM_PERIOD_US)) registered++;
        if (flickerSensor != null && sensorManager.registerListener(this, flickerSensor, SensorManager.SENSOR_DELAY_NORMAL)) registered++;
        if (ambientSensor != null && ambientSensor != cctSensor && ambientSensor != streamSensor && ambientSensor != flickerSensor) {
            if (sensorManager.registerListener(this, ambientSensor, AMBIENT_PERIOD_US)) registered++;
        }
        sensorsAvailable = registered > 0;
        if (monitorButton != null) monitorButton.setText("Pause sensors");
        refreshUi();
    }

    private void stopMonitoring() {
        if (!monitoring) return;
        monitoring = false;
        whiteSamples.clear();
        if (sensorManager != null) sensorManager.unregisterListener(this);
        if (monitorButton != null) monitorButton.setText("Resume sensors");
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event == null || event.sensor == null || event.values == null) return;
        String type = event.sensor.getStringType();
        String name = safeLower(event.sensor.getName());
        float[] v = event.values.clone();
        long nowNs = event.timestamp;
        lastAccuracy = event.accuracy;
        totalEvents++;

        if ("xiaomi.sensor.back_cct_strm".equals(type)) {
            streamValues = v;
            filteredStreamValues = v.clone();
            streamEvents++;
            if (nowNs <= lastStreamNs || nowNs - lastStreamNs > 500_000_000L) whiteSamples.clear();
            lastStreamNs = nowNs;
            // Observed Xiaomi payload: [lux, CCT, CLEAR, RED, GREEN, BLUE, WIDEBAND, ...].
            // Filter only fields whose meaning is established; leave unknown tail fields raw.
            if (v.length >= 2) {
                if (isFiniteNonNegative(v[0])) {
                    rawLux = v[0];
                    lux = luxFilter.update(v[0], nowNs);
                    lastLuxNs = nowNs;
                    pushHistory(luxHistory, lux);
                }
                rawCct = v[1];
                if (isValidCct(v[1], v[0])) {
                    cct = cctFilter.update(v[1], nowNs);
                    pushHistory(cctHistory, cct);
                } else {
                    cct = Float.NaN;
                    cctFilter.reset();
                }
                lastCctNs = nowNs;
            }
            for (int i = 0; i < channelFilters.length && v.length > i + 2; i++) {
                if (isFiniteNonNegative(v[i + 2])) {
                    filteredStreamValues[i + 2] = channelFilters[i].update(v[i + 2], nowNs);
                }
            }
            recordChannelSample();
            recordCsv(nowNs);
        } else if ("xiaomi.sensor.back_cct".equals(type)) {
            cctValues = v;
            cctEvents++;
            // Fallback only: the stream is the higher-rate source and must not be double-counted.
            if ((lastStreamNs == 0L || nowNs - lastStreamNs > 1_500_000_000L) && v.length >= 2) {
                rawCct = v[0];
                if (isValidCct(v[0], v[1])) {
                    cct = cctFilter.update(v[0], nowNs);
                    pushHistory(cctHistory, cct);
                } else {
                    cct = Float.NaN;
                    cctFilter.reset();
                }
                lastCctNs = nowNs;
                if (isFiniteNonNegative(v[1])) {
                    rawLux = v[1];
                    lux = luxFilter.update(v[1], nowNs);
                    lastLuxNs = nowNs;
                    pushHistory(luxHistory, lux);
                }
            }
            recordCsv(nowNs);
        } else if ("xiaomi.sensor.flicker".equals(type) || name.contains("flicker")) {
            flickerValues = v;
            flickerEvents++;
            lastFlickerNs = nowNs;
            if (v.length > 0 && isFiniteNonNegative(v[0])) {
                rawFlickerMetric = v[0];
                flickerMetric = flickerFilter.update(v[0], nowNs);
            }
            flickerEventTimes.addLast(nowNs);
            while (flickerEventTimes.size() > 1 && nowNs - flickerEventTimes.peekFirst() > 5_000_000_000L) {
                flickerEventTimes.removeFirst();
            }
            recordCsv(nowNs);
        } else if (event.sensor.getType() == Sensor.TYPE_LIGHT || name.contains("ambient")) {
            if ((lastStreamNs == 0L || nowNs - lastStreamNs > 1_500_000_000L)
                    && v.length > 0 && isFiniteNonNegative(v[0])) {
                rawLux = v[0];
                lux = luxFilter.update(v[0], nowNs);
                lastLuxNs = nowNs;
                pushHistory(luxHistory, lux);
                recordCsv(nowNs);
            }
        }
        scheduleRefresh();
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
        lastAccuracy = accuracy;
        scheduleRefresh();
    }

    private void pushHistory(ArrayDeque<Float> list, float value) {
        list.addLast(value);
        while (list.size() > HISTORY_LIMIT) list.removeFirst();
    }

    private void recordCsv(long timestampNs) {
        String row = String.format(Locale.US,
                "%d,%.4f,%.4f,%.2f,%.2f,%.4f,%.4f,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%d",
                timestampNs,
                finiteOrNaN(lux), finiteOrNaN(rawLux),
                finiteOrNaN(cct), finiteOrNaN(rawCct),
                finiteOrNaN(flickerMetric), finiteOrNaN(rawFlickerMetric),
                filteredChannelAt(0), filteredChannelAt(1), filteredChannelAt(2),
                filteredChannelAt(3), filteredChannelAt(4),
                rawChannelAt(0), rawChannelAt(1), rawChannelAt(2),
                rawChannelAt(3), rawChannelAt(4), lastAccuracy);
        csvRows.addLast(row);
        while (csvRows.size() > CSV_LIMIT) csvRows.removeFirst();
    }

    private String filteredChannelAt(int index) {
        if (filteredStreamValues.length <= index + 2) return "";
        return String.format(Locale.US, "%.3f", filteredStreamValues[index + 2]);
    }

    private String rawChannelAt(int index) {
        if (streamValues.length <= index + 2) return "";
        return String.format(Locale.US, "%.3f", streamValues[index + 2]);
    }

    private float finiteOrNaN(float value) {
        return Float.isFinite(value) ? value : Float.NaN;
    }

    private void scheduleRefresh() {
        if (!resumed || refreshScheduled) return;
        refreshScheduled = true;
        uiHandler.postDelayed(() -> {
            refreshScheduled = false;
            refreshUi();
        }, 200);
    }

    private void refreshUi() {
        if (!resumed) return;

        statusText.setVisibility(monitoring ? View.GONE : View.VISIBLE);
        if (!monitoring) {
            statusText.setText("Sensors paused");
            statusText.setTextColor(AMBER);
        }
        updateCaptureControls();
        switch (activeTab) {
            case METER_TAB: refreshMeter(); break;
            case RGB_TAB: refreshRgb(); break;
            case FLICKER_TAB: refreshFlicker(); break;
            case IR_TAB: refreshIr(); break;
            default: break;
        }
        if (diagnosticsDialog.isShowing()) refreshDiagnostics();
    }

    private void refreshMeter() {
        if (Float.isFinite(lux) && lux >= 0f) {
            luxValue.setText(String.format(Locale.US, "%.0f", lux));
            luxDescription.setText(luxDescription(lux));
            luxDescription.setTextColor(lux < 10 ? AMBER : GREEN);
        } else {
            luxValue.setText("—");
            luxDescription.setText(monitoring && !sensorsAvailable
                    ? "Light sensor unavailable" : "Waiting for a measurement");
        }

        if (Float.isFinite(cct) && cct >= 1000f && cct <= 25000f && lux >= 1f) {
            cctValue.setText(String.format(Locale.US, "%.0f K", Math.round(cct / 100f) * 100f));
            cctDescription.setText(cctDescription(cct) + " · vendor estimate");
            cctDescription.setTextColor(CYAN);
        } else if (Float.isFinite(lux) && lux < 1f) {
            cctValue.setText("—");
            cctDescription.setText("Too dark for a reliable reading");
            cctDescription.setTextColor(AMBER);
        } else {
            cctValue.setText("—");
            cctDescription.setText(cctSensor == null && streamSensor == null
                    ? "This phone does not expose colour temperature." : "Waiting for colour temperature");
        }

        cctTrendView.setData(cctHistory);
        chart.invalidate();
    }

    private void refreshFlicker() {
        FlickerAnalyzer.Result shown = flickerFrozen ? frozenFlickerAnalysis : latestFlickerAnalysis;
        float shownFrequency = shown == null ? Float.NaN : (float) shown.frequencyHz;
        float shownModulation = shown == null ? Float.NaN : (float) shown.modulationPercent;
        float shownProminence = shown == null ? Float.NaN : (float) shown.prominenceDb;
        boolean hasFrequency = shown != null && shown.hasPeak && Float.isFinite(shownFrequency);
        boolean hasDisplay = flickerFrozen || !stoppingCapture && seeCapture.isRunning();
        if (!hasDisplay) hasFrequency = false;
        rawFrequencyValue.setText(hasFrequency ? String.format(Locale.US, "%.0f Hz", shownFrequency) : "—");
        rawFrequencyValue.setTextColor(hasFrequency ? TEXT : MUTED);
        float family = hasFrequency && shownProminence >= 10f ? nearestFrequencyFamily(shownFrequency) : Float.NaN;
        frequencyFamilyValue.setVisibility(Float.isFinite(family) ? View.VISIBLE : View.GONE);
        if (Float.isFinite(family)) frequencyFamilyValue.setText(String.format(Locale.US, "Near %.0f Hz", family));

        String liveStatus = shown != null && !shown.hasPeak ? "No stable flicker detected"
                : receivedFlickerSamples ? "Collecting samples…" : "Waiting for flicker samples…";
        boolean clipped = shown != null && "CLIPPED".equals(shown.quality);
        if (clipped) liveStatus = "Signal clipped. Move farther from the bulb.";
        else if (shown != null && "GAIN".equals(shown.quality)) liveStatus = "Adjusting gain. Hold steady.";
        else if (shown != null && "CHECKING".equals(shown.quality)) liveStatus = "Checking frequency…";
        String status = captureStatus(seeCapture.isRunning(), flickerCaptureError, liveStatus);
        boolean liveReading = hasFrequency && !clipped && seeCapture.isRunning() && !flickerCaptureError && !stoppingCapture;
        rawCaptureStatus.setVisibility(liveReading && !flickerFrozen ? View.GONE : View.VISIBLE);
        rawCaptureStatus.setText(flickerFrozen ? "Display frozen · " + (liveReading ? "Capturing" : status) : status);
        rawModulationValue.setText(hasFrequency ? formatDouble(shownModulation, "≈ %.1f%%") : "—");
        boolean pulseTrain = hasFrequency && Double.isFinite(shown.dutyPercent);
        String pwm = "—";
        if (pulseTrain) pwm = String.format(Locale.US, "Likely · %.0f Hz", shownFrequency);
        else if (hasFrequency && !clipped) pwm = shownFrequency > FlickerAnalyzer.NOMINAL_SAMPLE_RATE_HZ / FlickerAnalyzer.MIN_PWM_SAMPLES
                ? "Unresolved" : "Unconfirmed";
        pwmValue.setText(pwm);
        dutyValue.setText(pulseTrain ? formatDouble(shown.dutyPercent, "≈ %.0f%%") : "—");
        rawConfidenceValue.setText(hasFrequency ? formatDouble(shownProminence, "%.1f dB") : "—");
        signalBars.setProminence(hasFrequency ? shownProminence : Float.NaN);
        updateSpectrum(hasDisplay ? shown : null);
        waveformView.setWaveform(hasDisplay && shown != null ? shown.waveform : null);
        rawTrendView.setData(flickerFrozen ? frozenRawFrequencyHistory : rawFrequencyHistory);
    }

    private void updateSpectrum(FlickerAnalyzer.Result result) {
        spectrumView.setSpectrum(result);
        if (result == null || result.peaksHz.length < 2) {
            peakStrip.setVisibility(View.GONE);
            peakStrip.scrollTo(0, 0);
            return;
        }
        peakStrip.setVisibility(View.VISIBLE);
        for (int i = 0; i < peakLabels.length; i++) {
            TextView label = peakLabels[i];
            if (i >= result.peaksHz.length) {
                label.setVisibility(View.GONE);
                continue;
            }
            double hz = result.peaksHz[i];
            String value = Math.round(hz) + " Hz";
            boolean primary = hz == result.frequencyHz;
            label.setVisibility(View.VISIBLE);
            label.setText(value);
            label.setTextColor(primary ? AMBER : CYAN);
            label.setContentDescription(primary ? value + ", strongest peak" : value);
        }
    }

    private void refreshIr() {
        boolean hasReading = seeAlsCapture.isRunning() && !stoppingCapture && Float.isFinite(filteredIrProxy);
        irValue.setText(hasReading ? String.format(Locale.US, "%.4f", filteredIrProxy) : "—");
        irCaptureStatus.setVisibility(hasReading && !irCaptureError ? View.GONE : View.VISIBLE);
        irCaptureStatus.setText(captureStatus(seeAlsCapture.isRunning(), irCaptureError,
                receivedIrSamples ? "Waiting for a valid IR reading…" : "Waiting for IR samples…"));
        irTrendView.setData(irProxyHistory);
    }

    private void refreshDiagnostics() {
        flickerDiagnosticStatus.setText("Flicker · " + (rootFailure == null ? flickerDiagnostic : rootFailure));
        String alsFreshness = seeAlsCapture.isRunning() && lastAlsDiagnosticNs > 0
                ? " · " + freshness(SystemClock.elapsedRealtimeNanos(), lastAlsDiagnosticNs) : "";
        alsCaptureStatus.setText("ALS / IR · " + (rootFailure == null ? alsDiagnostic + alsFreshness : rootFailure));
        widebandRatioValue.setText("WIDEBAND / CLEAR   " + formatDouble(filteredWidebandRatio, "%.3f"));
        SeeAlsCapture.Diagnostics sample = latestCctDiagnostics;
        exposureDetails.setText(sample == null ? "Waiting for ALS data" :
                "IR index (raw) " + formatDouble(sample.irProxy, "%.4f")
                + " · CLEAR " + formatDouble(sample.clear, "%.0f")
                + "\nGain " + formatDouble(sample.gain, "%.2f")
                + " · Exposure " + formatDouble(sample.exposureUs, "%.0f") + " µs");
        double flickerRate = 0.0;
        if (flickerEventTimes.size() >= 2) {
            long span = flickerEventTimes.peekLast() - flickerEventTimes.peekFirst();
            if (span > 0) flickerRate = (flickerEventTimes.size() - 1) * 1_000_000_000.0 / span;
        }
        eventRateText.setText(String.format(Locale.US,
                "%d sensor events · vendor flicker %.1f/s", totalEvents, flickerRate));
        accuracyText.setText("Sensor accuracy: " + accuracyName(lastAccuracy));
        updateVendorDiagnostics();
        if (advancedDetails.getVisibility() == View.VISIBLE) updateRawPayloads();
    }

    private float nearestFrequencyFamily(float frequency) {
        if (!Float.isFinite(frequency)) return Float.NaN;
        float nearest = Float.NaN;
        float best = Float.POSITIVE_INFINITY;
        for (float reference : FREQUENCY_REFERENCES) {
            float delta = Math.abs(frequency - reference);
            if (delta < best) { best = delta; nearest = reference; }
        }
        if (best <= Math.max(2.0f, nearest * 0.02f)) return nearest;
        return Float.NaN;
    }

    private void updateVendorDiagnostics() {
        if (vendorFlickerDebugText != null) {
            if (Float.isFinite(rawFlickerMetric)) {
                if (Math.abs(rawFlickerMetric - FLICKER_REPEATED_CODE) < 0.01f) {
                    vendorFlickerDebugText.setText("Vendor DSP code 7.812 · bin 1 · unconfirmed");
                } else {
                    vendorFlickerDebugText.setText(String.format(Locale.US,
                            "Vendor DSP raw code %.3f · confidence not exposed", rawFlickerMetric));
                }
            } else vendorFlickerDebugText.setText("Vendor DSP code —");
        }
        if (dspFrequencyText != null) {
            if (Double.isFinite(dspFrequencyHz)) {
                if (Math.abs(dspFrequencyHz - FLICKER_REPEATED_CODE) < 0.02) {
                    dspFrequencyText.setText("DSP 7.812 Hz · bin 1 · unconfirmed");
                } else {
                    dspFrequencyText.setText(String.format(Locale.US,
                            "DSP raw %.3f Hz · status %d · no confidence field", dspFrequencyHz, dspFrequencyStatus));
                }
            } else dspFrequencyText.setText("DSP frequency event not received");
        }
    }

    private String freshness(long now, long then) {
        if (then <= 0) return "no events yet";
        double age = (now - then) / 1_000_000_000.0;
        if (age < 2) return "live";
        if (age < 10) return String.format(Locale.US, "last event %.1f s ago", age);
        return "stale";
    }

    private String accuracyName(int accuracy) {
        switch (accuracy) {
            case SensorManager.SENSOR_STATUS_ACCURACY_HIGH: return "High";
            case SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM: return "Medium";
            case SensorManager.SENSOR_STATUS_ACCURACY_LOW: return "Low";
            case SensorManager.SENSOR_STATUS_UNRELIABLE: return "Unreliable";
            default: return "—";
        }
    }

    private String luxDescription(float value) {
        if (value < 1) return "Very dark · below 1 lux";
        if (value < 10) return "Dim environment";
        if (value < 50) return "Low indoor light";
        if (value < 200) return "Typical indoor lighting";
        if (value < 500) return "Bright indoor lighting";
        if (value < 1000) return "Very bright environment";
        if (value < 10000) return "Daylight / bright area";
        return "Direct or very strong daylight";
    }

    private String cctDescription(float value) {
        if (value < 3300) return "Warm white";
        if (value < 5300) return "Neutral white";
        return "Cool / daylight white";
    }

    private void refreshRgb() {
        vectorscopeView.setPoints(scopeFrozen ? frozenScopePoints : scopePoints);
        boolean balanced = whiteBalance.contains(GAIN_KEYS[0]);
        whiteStatus.setText(balanced ? "White balance applied to RGB counts and ratios."
                : "Sensor counts. Use steady neutral light to set white.");
        if (streamSensor == null && displayChannels.length == 0) {
            whiteStatus.setText("This phone does not expose the Xiaomi RGB stream.");
        }
        setWhiteButton.setEnabled(!scopeFrozen && monitoring && whiteSamples.size() == WHITE_SAMPLES);
        resetWhiteButton.setEnabled(!scopeFrozen && balanced);
        float[] values = scopeFrozen ? frozenScopeChannels : displayChannels;
        for (int i = 0; i < CHANNEL_NAMES.length; i++) {
            boolean available = values.length >= CLEAR_CHANNEL + CHANNEL_NAMES.length;
            float count = available ? values[CLEAR_CHANNEL + i] : Float.NaN;
            float ratio = available ? channelRatio(values, i) : Float.NaN;
            channelCounts[i].setText(isFiniteNonNegative(count) ? String.format(Locale.US, "%.0f", count) : "—");
            channelRatios[i].setText(Float.isFinite(ratio) ? String.format(Locale.US, "%.1f%%", ratio) : "—");
        }
        if (channelParadeView.getVisibility() == View.VISIBLE) {
            channelParadeView.setHistories(scopeFrozen ? frozenChannelRatioHistory : channelRatioHistory);
        }
    }

    private View channelRow(TextView name, TextView count, TextView ratio) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(5), 0, dp(5));
        count.setGravity(Gravity.END);
        ratio.setGravity(Gravity.END);
        row.addView(name, new LinearLayout.LayoutParams(0, -2, 1f));
        row.addView(count, new LinearLayout.LayoutParams(0, -2, 1f));
        row.addView(ratio, new LinearLayout.LayoutParams(0, -2, 1f));
        return row;
    }

    private void updateRawPayloads() {
        if (rawText == null) return;
        StringBuilder out = new StringBuilder();
        out.append("FILTERS\n")
           .append("Lux: median-3 + EMA (tau 0.45 s)\n")
           .append("CCT: median-3 + EMA (tau 0.70 s)\n")
           .append("Channels: median-3 + EMA (tau 0.35 s)\n")
           .append("RAW frequency: local peak confirmed across two FFT windows\n")
           .append("Vendor DSP flicker code: median-3, diagnostics only\n\n")
           .append("CCT STREAM RAW  [").append(streamValues.length).append(" values]\n")
           .append(formatArray(streamValues)).append("\n\n")
           .append("CCT STREAM DISPLAY VALUES  [").append(filteredStreamValues.length).append(" values]\n")
           .append(formatArray(filteredStreamValues)).append("\n\n")
           .append("CCT EVENT RAW  [").append(cctValues.length).append(" values]\n")
           .append(formatArray(cctValues)).append("\n\n")
           .append("VENDOR FLICKER RAW  [").append(flickerValues.length).append(" values]\n")
           .append(formatArray(flickerValues)).append("\n")
           .append("Vendor flicker raw first value: ").append(formatFloat(rawFlickerMetric)).append("\n")
           .append("Vendor flicker median-3: ").append(formatFloat(flickerMetric)).append("\n\n")
           .append("SEE EVENT 882\n");
        if (latestCctDiagnostics != null) {
            SeeAlsCapture.Diagnostics d = latestCctDiagnostics;
            out.append("CCT=").append(formatDouble(d.cct, "%.1f"))
               .append(" R=").append(formatDouble(d.red, "%.0f"))
               .append(" G=").append(formatDouble(d.green, "%.0f"))
               .append(" B=").append(formatDouble(d.blue, "%.0f"))
               .append(" CLEAR=").append(formatDouble(d.clear, "%.0f"))
               .append(" WIDEBAND=").append(formatDouble(d.wideband, "%.0f"))
               .append(" IR_PROXY=").append(formatDouble(d.irProxy, "%.5f"))
               .append(" EXT8=").append(formatDouble(d.extension8, "%.5f"))
               .append(" EXT9=").append(formatDouble(d.extension9, "%.5f"))
               .append(" LUX=").append(formatDouble(d.lux, "%.1f"))
               .append(" GAIN=").append(formatDouble(d.gain, "%.0f"))
               .append(" EXPOSURE_US=").append(formatDouble(d.exposureUs, "%.1f"));
        } else out.append("No event 882 decoded yet.");
        rawText.setText(out.toString());
    }

    private String formatArray(float[] values) {
        if (values == null || values.length == 0) return "No data";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < values.length; i++) {
            if (i > 0) out.append(", ");
            out.append(String.format(Locale.US, "%.3f", values[i]));
        }
        return out.toString();
    }

    private void exportCsv() {
        if (csvRows.isEmpty()) {
            Toast.makeText(this, "No measurements to export.", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("text/csv");
        intent.putExtra(Intent.EXTRA_TITLE,
                "lightmeter-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".csv");
        startActivityForResult(intent, EXPORT_REQUEST);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode == RESULT_OK && data != null && data.getData() != null) {
            if (requestCode == EXPORT_REQUEST) writeCsv(data.getData());
            else if (requestCode == RAW_EXPORT_REQUEST) writeRawCsv(data.getData());
            else if (requestCode == ALS_IR_EXPORT_REQUEST) writeAlsCsv(data.getData());
        }
    }

    private void exportRawCsv() {
        synchronized (rawCsvRows) {
            if (rawCsvRows.isEmpty()) {
                Toast.makeText(this, "No raw flicker samples to export.", Toast.LENGTH_SHORT).show();
                return;
            }
        }
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("text/csv");
        intent.putExtra(Intent.EXTRA_TITLE,
                "lightmeter-flicker-raw-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".csv");
        startActivityForResult(intent, RAW_EXPORT_REQUEST);
    }

    private void exportAlsCsv() {
        synchronized (alsCsvRows) {
            if (alsCsvRows.isEmpty()) {
                Toast.makeText(this, "No ALS / IR diagnostics to export.", Toast.LENGTH_SHORT).show();
                return;
            }
        }
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("text/csv");
        intent.putExtra(Intent.EXTRA_TITLE,
                "lightmeter-als-ir-diagnostics-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".csv");
        startActivityForResult(intent, ALS_IR_EXPORT_REQUEST);
    }

    private void writeRawCsv(Uri uri) {
        try (OutputStream stream = getContentResolver().openOutputStream(uri);
             OutputStreamWriter writer = new OutputStreamWriter(stream, StandardCharsets.UTF_8)) {
            writer.write("event_id,see_ticks,atime,gain,field3,count");
            for (int i = 0; i < 120; i++) writer.write(",sample_" + i);
            writer.write('\n');
            synchronized (rawCsvRows) {
                for (String row : rawCsvRows) { writer.write(row); writer.write('\n'); }
            }
            writer.flush();
            Toast.makeText(this, "RAW capture exported · " + rawCsvRows.size() + " events", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "RAW export failed: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void writeAlsCsv(Uri uri) {
        try (OutputStream stream = getContentResolver().openOutputStream(uri);
             OutputStreamWriter writer = new OutputStreamWriter(stream, StandardCharsets.UTF_8)) {
            writer.write("sensor_type,event_id,see_ticks,field_tag,occurrence,wire_type,value\n");
            synchronized (alsCsvRows) {
                for (String row : alsCsvRows) { writer.write(row); writer.write('\n'); }
            }
            writer.flush();
            Toast.makeText(this, "ALS / IR diagnostics exported · " + alsCsvRows.size() + " fields", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "ALS / IR export failed: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void writeCsv(Uri uri) {
        String header = "sensor_timestamp_ns,lux_filtered_lx,lux_raw_lx,cct_filtered_kelvin,cct_raw_kelvin,flicker_median_code,flicker_raw_code,clear_filtered,red_filtered,green_filtered,blue_filtered,wideband_filtered,clear_raw,red_raw,green_raw,blue_raw,wideband_raw,accuracy\n";
        try (OutputStream stream = getContentResolver().openOutputStream(uri);
             OutputStreamWriter writer = new OutputStreamWriter(stream, StandardCharsets.UTF_8)) {
            writer.write(header);
            for (String row : csvRows) {
                writer.write(row);
                writer.write('\n');
            }
            writer.flush();
            Toast.makeText(this, "CSV exported · " + csvRows.size() + " rows", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "CSV export failed: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private boolean isFinite(float value) {
        return !Float.isNaN(value) && !Float.isInfinite(value);
    }

    private boolean isFiniteNonNegative(float value) {
        return isFinite(value) && value >= 0f;
    }

    private boolean isValidCct(float value, float illuminance) {
        return isFinite(value) && value >= 1000f && value <= 25000f
                && isFiniteNonNegative(illuminance) && illuminance >= 1f;
    }

    private String formatFloat(float value) {
        return isFinite(value) ? String.format(Locale.US, "%.4f", value) : "n/a";
    }

    private String formatDouble(double value, String pattern) {
        return Double.isFinite(value) ? String.format(Locale.US, pattern, value) : "—";
    }

    private String safeLower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }

    private String safe(String value) {
        return value == null ? "" : value;
    }

    private LinearLayout card() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(16), dp(14), dp(16), dp(14));
        layout.setBackground(roundRect(CARD, 12));
        return layout;
    }

    private TextView addMetric(LinearLayout card, String label) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(text(label, 12, MUTED, false), new LinearLayout.LayoutParams(0, -2, 1f));
        TextView value = text("—", 13, TEXT, true);
        row.addView(value);
        card.addView(row);
        addGap(card, 6);
        return value;
    }

    private class SignalBars extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int level;

        SignalBars(Activity context) { super(context); }

        void setProminence(float db) {
            // One bar at the detector threshold, then one per additional 5 dB.
            int next = db >= FlickerAnalyzer.MIN_LOCAL_DB
                    ? Math.min(5, 1 + (int) ((db - FlickerAnalyzer.MIN_LOCAL_DB) / 5)) : 0;
            if (level != next) {
                level = next;
                invalidate();
            }
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float step = getWidth() / 6f;
            float bottom = getHeight() - dp(1);
            for (int i = 0; i < 5; i++) {
                float left = (i + 1) * step;
                float top = bottom - (getHeight() - dp(2)) * (i + 1) / 5f;
                paint.setColor(i < level ? CYAN : 0xFFD8E1DE);
                canvas.drawRoundRect(left, top, left + step * 0.7f, bottom, dp(1), dp(1), paint);
            }
        }
    }

    private void addSectionTitle(LinearLayout parent, String title) {
        parent.addView(text(title, 15, TEXT, true));
        addGap(parent, 10);
    }

    private TextView text(String value, int sp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(Math.max(12, sp));
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return view;
    }

    private Button actionButton(String title, int background) {
        Button button = new Button(this);
        button.setText(title);
        button.setTextSize(14);
        button.setTextColor(background == CYAN ? 0xFFFFFFFF : TEXT);
        button.setAllCaps(false);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setPadding(dp(10), 0, dp(10), 0);
        button.setMinHeight(dp(48));
        button.setBackground(roundRect(background, 10));
        return button;
    }

    private void addGap(LinearLayout parent, int heightDp) {
        View gap = new View(this);
        parent.addView(gap, new LinearLayout.LayoutParams(1, dp(heightDp)));
    }

    private GradientDrawable roundRect(int color, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radiusDp));
        return drawable;
    }

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }



    private class TrendView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int color;
        private final String emptyLabel;
        private final String unit;
        private float[] data = new float[0];

        TrendView(Activity context, int color, String emptyLabel, String unit) {
            super(context);
            this.color = color;
            this.emptyLabel = emptyLabel;
            this.unit = unit;
        }

        void setData(ArrayDeque<Float> source) {
            data = new float[source.size()];
            int i = 0;
            for (float value : source) data[i++] = value;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float width = getWidth(), height = getHeight();
            if (width <= 0 || height <= dp(39)) return;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(MUTED);
            paint.setTextSize(dp(10));
            paint.setTextAlign(Paint.Align.LEFT);
            double min = Double.POSITIVE_INFINITY;
            double max = Double.NEGATIVE_INFINITY;
            for (float value : data) {
                if (!Float.isFinite(value)) continue;
                min = Math.min(min, value);
                max = Math.max(max, value);
            }
            if (data.length < 2 || !Double.isFinite(min)) {
                canvas.drawText(emptyLabel, 0, height * 0.55f, paint);
                return;
            }

            // Give constant signals some plot space and keep their line centered.
            double minimumSpan = unit.isEmpty() ? 0.0001 : " K".equals(unit) ? 100 : 1;
            double span = Math.max(max - min, minimumSpan);
            double lower = min - (span - (max - min)) / 2;
            double upper = lower + span;
            float top = dp(15), bottom = height - dp(18);
            if (!unit.isEmpty()) {
                lower = Math.floor(min / minimumSpan) * minimumSpan;
                upper = Math.max(lower + minimumSpan, Math.ceil(max / minimumSpan) * minimumSpan);
                span = upper - lower;
            }
            String format = unit.isEmpty() ? "%.4f" : "%.0f";
            canvas.drawText(formatDouble(lower, format) + unit, 0, height - dp(4), paint);
            canvas.drawText(formatDouble(upper, format) + unit, 0, dp(10), paint);
            paint.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText("Latest", width - dp(3), height - dp(4), paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1));
            paint.setColor(0xFFE2E9E7);
            canvas.drawLine(0, top, width, top, paint);
            canvas.drawLine(0, bottom, width, bottom, paint);

            Path path = new Path();
            boolean connected = false;
            for (int i = 0; i < data.length; i++) {
                if (!Float.isFinite(data[i])) {
                    connected = false;
                    continue;
                }
                float x = dp(2) + (width - dp(4)) * i / (data.length - 1);
                float y = bottom - (float) ((data[i] - lower) / span) * (bottom - top);
                if (connected) path.lineTo(x, y); else path.moveTo(x, y);
                connected = true;
            }
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(dp(2));
            paint.setColor(color);
            canvas.drawPath(path, paint);
        }
    }

    private class WaveformView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private double[] waveform = new double[0];
        WaveformView(Activity context) { super(context); }
        void setWaveform(double[] values) { waveform = values == null ? new double[0] : values.clone(); invalidate(); }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1));
            paint.setColor(0xFFE2E9E7);
            canvas.drawLine(0, h / 2f, w, h / 2f, paint);
            if (waveform.length < 8) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(MUTED);
                paint.setTextSize(dp(10));
                canvas.drawText("Waiting for waveform", 0, h * 0.58f, paint);
                return;
            }
            double peak = 1e-9;
            for (double v : waveform) peak = Math.max(peak, Math.abs(v));
            Path path = new Path();
            for (int i = 0; i < waveform.length; i++) {
                float x = w * i / Math.max(1f, waveform.length - 1f);
                float y = h / 2f - (float) (waveform[i] / peak) * (h * 0.38f);
                if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
            }
            paint.setColor(0x33006B73);
            paint.setStyle(Paint.Style.FILL);
            Path fill = new Path(path);
            fill.lineTo(w, h / 2f);
            fill.lineTo(0, h / 2f);
            fill.close();
            canvas.drawPath(fill, paint);
            paint.setColor(CYAN);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2));
            canvas.drawPath(path, paint);
        }
    }

    private static final class ScopePoint {
        final float x;
        final float y;
        final int color;
        ScopePoint(float x, float y, int color) { this.x = x; this.y = y; this.color = color; }
    }

    /** RGB opponent-space scope derived from normalized TCS3408 R/G/B channel counts. */
    private class VectorscopeView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private List<ScopePoint> points = new ArrayList<>();
        private boolean densityMode = true;
        VectorscopeView(Activity context) { super(context); }
        void setPoints(Collection<ScopePoint> values) {
            points = new ArrayList<>(values);
            invalidate();
        }
        void setDensityMode(boolean density) { densityMode = density; invalidate(); }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xFFF6F8F7);
            canvas.drawRoundRect(0, 0, w, h, dp(14), dp(14), paint);

            float cx = w * 0.5f;
            float cy = h * 0.49f;
            float radius = Math.min(w * 0.345f, h * 0.365f);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1));
            paint.setColor(0xFFD8E1DE);
            for (int i = 1; i <= 4; i++) {
                canvas.drawCircle(cx, cy, radius * i / 4f, paint);
            }
            canvas.drawLine(cx - radius, cy, cx + radius, cy, paint);
            canvas.drawLine(cx, cy - radius, cx, cy + radius, paint);
            // Diagonal opponent axes.
            for (int angle = 60; angle < 360; angle += 60) {
                double a = Math.toRadians(angle);
                float ex = cx + (float) Math.cos(a) * radius;
                float ey = cy - (float) Math.sin(a) * radius;
                canvas.drawLine(cx, cy, ex, ey, paint);
            }

            // Reference hue labels around the scope.
            String[] labels = {"R", "Y", "G", "C", "B", "M"};
            int[] labelColors = {0xFFB63D3D, 0xFF9A741C, 0xFF27804D, 0xFF258783, 0xFF315FA8, 0xFF82529E};
            paint.setStyle(Paint.Style.FILL);
            paint.setTextSize(dp(11));
            paint.setTypeface(Typeface.DEFAULT_BOLD);
            paint.setTextAlign(Paint.Align.CENTER);
            for (int i = 0; i < 6; i++) {
                double a = Math.toRadians(i * 60.0);
                float lx = cx + (float) Math.cos(a) * (radius + dp(14));
                float ly = cy - (float) Math.sin(a) * (radius + dp(14)) + dp(4);
                paint.setColor(labelColors[i]);
                canvas.drawText(labels[i], lx, ly, paint);
            }

            Path gamut = new Path();
            gamut.moveTo(cx + radius, cy);
            gamut.lineTo(cx - radius * 0.5f, cy - radius * (float) (Math.sqrt(3) / 2));
            gamut.lineTo(cx - radius * 0.5f, cy + radius * (float) (Math.sqrt(3) / 2));
            gamut.close();
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1.5f));
            paint.setColor(0xFF87979E);
            canvas.drawPath(gamut, paint);

            if (points.isEmpty()) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(MUTED);
                paint.setTextSize(dp(11));
                paint.setTypeface(Typeface.DEFAULT);
                canvas.drawText("Waiting for RGB samples", cx, cy + dp(5), paint);
                return;
            }

            if (densityMode) {
                for (int i = 0; i < points.size(); i++) {
                    ScopePoint p = points.get(i);
                    float px = cx + p.x * radius;
                    float py = cy - p.y * radius;
                    if (Math.abs(p.x) > 1.02f || Math.abs(p.y) > 1.02f) continue;
                    int ageAlpha = 38 + (int) (170f * (i + 1) / points.size());
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(Color.argb(ageAlpha, Color.red(p.color), Color.green(p.color), Color.blue(p.color)));
                    canvas.drawCircle(px, py, dp(2.3f), paint);
                }
            } else {
                Path trail = new Path();
                for (int i = 0; i < points.size(); i++) {
                    ScopePoint p = points.get(i);
                    float px = cx + p.x * radius;
                    float py = cy - p.y * radius;
                    if (i == 0) trail.moveTo(px, py); else trail.lineTo(px, py);
                }
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dp(2.2f));
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setColor(0xAA176B73);
                canvas.drawPath(trail, paint);
                for (int i = 0; i < points.size(); i += Math.max(1, points.size() / 30)) {
                    ScopePoint p = points.get(i);
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(p.color);
                    canvas.drawCircle(cx + p.x * radius, cy - p.y * radius, dp(2.2f), paint);
                }
            }

            ScopePoint latest = points.get(points.size() - 1);
            float mx = cx + latest.x * radius;
            float my = cy - latest.y * radius;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(latest.color);
            canvas.drawCircle(mx, my, dp(6), paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2));
            paint.setColor(Color.WHITE);
            canvas.drawCircle(mx, my, dp(6), paint);
        }
    }

    /** Synchronized channel ratios on the same percent-of-CLEAR scale. */
    private class ChannelParadeView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final List<float[]> histories = new ArrayList<>();
        private double scaleMax = 150;
        private boolean hasData;

        ChannelParadeView(Activity context) { super(context); }

        void setHistories(List<ArrayDeque<Float>> source) {
            histories.clear();
            scaleMax = 150;
            hasData = false;
            for (ArrayDeque<Float> values : source) {
                float[] copy = new float[values.size()];
                int i = 0;
                for (float value : values) {
                    copy[i++] = value;
                    if (Float.isFinite(value)) {
                        hasData = true;
                        scaleMax = Math.max(scaleMax, value);
                    }
                }
                histories.add(copy);
            }
            // Round upwards to keep the shared maximum above every plotted value.
            double step = Math.pow(10, Math.floor(Math.log10(scaleMax)) - 1);
            scaleMax = Math.ceil(scaleMax / step) * step;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float left = dp(28), right = getWidth() - dp(4);
            if (right <= left) return;

            paint.setStyle(Paint.Style.FILL);
            paint.setTypeface(Typeface.DEFAULT);
            paint.setTextSize(dp(10));
            paint.setTextAlign(Paint.Align.LEFT);
            paint.setColor(MUTED);
            if (!hasData) {
                canvas.drawText("Waiting for channel samples", dp(2), dp(28), paint);
                return;
            }

            String scaleLabel = scaleMax < 10000
                    ? String.format(Locale.US, "0–%.0f%%", scaleMax)
                    : String.format(Locale.US, "0–%.3g%%", scaleMax);
            canvas.drawText(scaleLabel, left, dp(15), paint);
            paint.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText("100% CLEAR", right, dp(15), paint);

            float gap = dp(7), top = dp(23);
            float laneHeight = (getHeight() - top - dp(20) - gap * (histories.size() - 1)) / histories.size();
            if (laneHeight <= 0) return;
            String[] labels = {"R", "G", "B", "WB"};
            for (int lane = 0; lane < histories.size(); lane++) {
                float yTop = top + lane * (laneHeight + gap);
                float yBottom = yTop + laneHeight;
                float referenceY = yBottom - (float) (100 / scaleMax) * laneHeight;

                paint.setStyle(Paint.Style.FILL);
                paint.setTextAlign(Paint.Align.LEFT);
                paint.setColor(CHANNEL_COLORS[lane + 1]);
                canvas.drawText(labels[lane], dp(2), (yTop + yBottom) * 0.5f + dp(3), paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dp(1));
                paint.setColor(0xFFDDE5E2);
                canvas.drawLine(left, yTop, right, yTop, paint);
                canvas.drawLine(left, yBottom, right, yBottom, paint);
                paint.setColor(0xFF87979E);
                canvas.drawLine(left, referenceY, right, referenceY, paint);

                float[] values = histories.get(lane);
                Path path = new Path();
                boolean connected = false;
                for (int i = 0; i < values.length; i++) {
                    if (!Float.isFinite(values[i])) {
                        connected = false;
                        continue;
                    }
                    float x = values.length == 1 ? right : left + (right - left) * i / (values.length - 1);
                    float y = yBottom - (float) (values[i] / scaleMax) * laneHeight;
                    if (connected) path.lineTo(x, y); else path.moveTo(x, y);
                    connected = true;
                }
                paint.setStrokeWidth(dp(2));
                paint.setColor(CHANNEL_COLORS[lane + 1]);
                canvas.drawPath(path, paint);
                if (values.length > 0 && Float.isFinite(values[values.length - 1])) {
                    float y = yBottom - (float) (values[values.length - 1] / scaleMax) * laneHeight;
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(right, y, dp(2), paint);
                }
            }

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(MUTED);
            canvas.drawText("Earlier", left, getHeight() - dp(4), paint);
            paint.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText("Latest", right, getHeight() - dp(4), paint);
        }
    }

    private class SpectrumView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private double[] spectrum = new double[0];
        private FlickerAnalyzer.Result result;
        SpectrumView(Activity context) { super(context); }
        void setSpectrum(FlickerAnalyzer.Result next) {
            if (result == next) return;
            result = next;
            spectrum = next == null ? new double[0] : next.spectrum;
            invalidate();
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1));
            paint.setColor(0xFFDDE5E2);
            for (int i = 1; i <= 3; i++) canvas.drawLine(0, h * i / 4f, w, h * i / 4f, paint);
            if (spectrum.length < 16) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(MUTED);
                paint.setTextSize(dp(10));
                canvas.drawText("Waiting for spectrum", 0, h / 2f, paint);
                return;
            }
            double max = 1e-12;
            for (int i = 5; i < spectrum.length; i++) max = Math.max(max, spectrum[i]);
            Path path = new Path();
            int plotted = spectrum.length - 5;
            for (int i = 0; i < plotted; i++) {
                int bin = i + 5;
                double normalized = Math.log1p(spectrum[bin]) / Math.log1p(max);
                float x = w * i / Math.max(1f, plotted - 1f);
                float y = h - dp(5) - (float) normalized * (h - dp(12));
                if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
            }
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2));
            paint.setColor(CYAN);
            canvas.drawPath(path, paint);
            for (double hz : result.peaksHz) {
                double bin = hz * FlickerAnalyzer.FFT_SIZE / FlickerAnalyzer.NOMINAL_SAMPLE_RATE_HZ;
                float peakX = w * (float) ((bin - 5.0) / (plotted - 1));
                boolean primary = hz == result.frequencyHz;
                paint.setColor(primary ? AMBER : CYAN);
                paint.setStrokeWidth(dp(primary ? 1.5f : 1f));
                canvas.drawLine(peakX, dp(2), peakX, h - dp(14), paint);
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(MUTED);
            paint.setTextSize(dp(9));
            canvas.drawText("5 Hz", 0, h - dp(1), paint);
            canvas.drawText("500 Hz", w * 0.49f, h - dp(1), paint);
            canvas.drawText("1 kHz", w - dp(34), h - dp(1), paint);
        }
    }

    private class LuxChart extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        LuxChart(Activity context) { super(context); }
        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            if (w <= 0 || h <= 0) return;
            paint.setStrokeWidth(dp(1));
            paint.setColor(0xFFDDE5E2);
            for (int i = 1; i <= 3; i++) {
                float y = h * i / 4f;
                canvas.drawLine(0, y, w, y, paint);
            }
            if (luxHistory.size() < 2) {
                paint.setColor(MUTED);
                paint.setTextSize(dp(10));
                canvas.drawText("Waiting for enough measurements to show a trend", 0, h / 2f, paint);
                return;
            }
            List<Float> points = new ArrayList<>(luxHistory);
            float min = Float.MAX_VALUE;
            float max = -Float.MAX_VALUE;
            for (float value : points) {
                float plotted = (float) Math.log10(1.0 + Math.max(0, value));
                min = Math.min(min, plotted);
                max = Math.max(max, plotted);
            }
            if (Math.abs(max - min) < 0.001f) max = min + 1f;
            Path path = new Path();
            for (int i = 0; i < points.size(); i++) {
                float x = (w - dp(4)) * i / (points.size() - 1f) + dp(2);
                float val = (float) Math.log10(1.0 + Math.max(0, points.get(i)));
                float y = h - dp(5) - ((val - min) / (max - min)) * (h - dp(12));
                if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
            }
            paint.setColor(CYAN);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2));
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            canvas.drawPath(path, paint);
            paint.setStyle(Paint.Style.FILL);
        }
    }
}
