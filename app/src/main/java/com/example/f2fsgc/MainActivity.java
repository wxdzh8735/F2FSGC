package com.example.f2fsgc;

import android.animation.*;
import android.content.SharedPreferences;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.graphics.Typeface;
import android.os.*;
import android.text.*;
import android.util.*;
import android.view.*;
import android.view.animation.*;
import android.widget.*;
import android.app.Activity;
import java.io.*;
import java.util.*;
import java.util.regex.*;

/**
 * F2FSGC v8.0 - Modern Dark Dashboard UI (Full Chinese)
 *
 * v8.0 changes:
 *   - Pie chart: bigger, left-pie + right-legend-with-values, realtime refresh
 *   - Bar chart: unit GB, scale 150GB, refresh once on app open
 *   - Line chart: dynamic Y-axis (max from data), corrected 100->0 top-to-bottom, refreshes after GC
 *   - Log parse: hide items with no data (empty value)
 *   - Status info: add disk fragment display
 */
public class MainActivity extends Activity {

    private static final String TAG = "F2FSGC";
    private static final String PREFS_NAME = "f2fsgc_prefs";
    private static final String KEY_HISTORY = "history_v6";
    private static final String KEY_WRITE_HISTORY = "write_history_v1";
    private static final String KEY_WRITE_HISTORY_DATES = "write_history_dates_v1";
    private static final int MAX_HISTORY = 10;
    private static final int MAX_WRITE_HISTORY = 5;

    // UI controls
    private TextView tvStatus, tvInfo1, tvInfo2, tvInfo3, tvInfo4, tvInfo5;
    private View dotFs, cardGcProgress, cardLogParse;
    private Button btnFullGc, btnReadLog, btnMonitor;
    private ProgressBar progressGC;
    private TextView tvGcStep, tvGcPercent, tvChartHint, tvLogSource;
    private TextView tvHeaderBadge;
    private TextView tvMetricsTitle;
    private GridLayout gridStats;
    private LinearLayout layoutLogItems;
    private View dotStep1, dotStep2, dotStep3;
    private ChartView chartViewHBar;
    private Button btnCollapseLog;
    private TextView tvF2fsBadge;
    private boolean isLogCollapsed = false;
    private boolean mAutoLoadLog = false;

    // Score display
    private TextView tvScoreValue, tvScoreGrade;
    private TextView tvScore1m, tvScore5m, tvScore15m;

    // UFS I/O history for bar chart (in MB, display as GB)
    private List<Long>   historyUfsWrite = new ArrayList<>();
    private List<Long>   historyUfsRead  = new ArrayList<>();
    private List<String> historyWriteDates = new ArrayList<>();
    private boolean mWriteRecorded = false;
    private String mTodayDate = "";

    // charts
    private ChartView chartView;
    private ChartView chartViewWrite;
    private ChartView chartViewBlock;

    // GC block animation
    private GcBlockGridView gcBlockGrid;

    // GC report panel
    private LinearLayout layoutGcReport;
    private TextView tvGcReportContent;
    private Button btnGcReportOk;

    // state
    private boolean isF2fs = false;
    private boolean isRoot = false;
    private volatile boolean isGcRunning = false;
    private Runnable mGcWatchdog;
    private Runnable mGcRestorePoller;
    private android.animation.ObjectAnimator mProgressAnimator;
    private int lastGcProgress = 0;

    // Monitor start time (for computing monitor duration)
    private long monitorStartTimeMs = 0;

    // Write rate tracking (computed from actual monitor callback intervals)
    private long mLastMonitorBytes = -1;
    private long mLastMonitorTimeMs = 0;
    private volatile double mCurrentWriteRateMBps = 0.0;

    // charts history
    private List<Long>   historyDurations = new ArrayList<>();
    private List<Boolean>historySuccess   = new ArrayList<>();
    private List<Long>   historyTrimBytes = new ArrayList<>();
    private List<Long>   historySyncMs    = new ArrayList<>();
    private List<Long>   historyGcMs      = new ArrayList<>();
    private List<Long>   historyTrimMs    = new ArrayList<>();
    private List<Integer>historyDirtySegs = new ArrayList<>();

    // current GC data
    private long currentSyncMs = 0, currentGcMs = 0, currentTrimMs = 0;
    private long currentTrimBytes = 0;
    private boolean currentSuccess = false;
    private String rawLogOutput = "";
    private int currentDirtySegs = 0;
    private F2fsHelper.F2fsStats mGcReportStats;

    // Score history: timestamp -> score
    private static final int SCORE_HISTORY_SIZE = 180; // 15 min * 12 samples/min (5s interval)
    private List<Integer> scoreHistory = new ArrayList<>();
    private List<Long> scoreTimestamps = new ArrayList<>();

    private volatile boolean isLogLoading = false;

    // step dot drawables cache
    private GradientDrawable[] stepActiveDrawables;
    private GradientDrawable stepOffDrawable;

    // Periodic pie chart refresh handler
    private Handler pieRefreshHandler = new Handler(Looper.getMainLooper());
    private static final int PIE_REFRESH_INTERVAL_MS = 5000; // refresh every 5s

    // GC-flow handler to cancel delayed callbacks if Activity is destroyed mid-GC
    private final Handler gcHandler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        initStepDrawables();
        bindViews();
        mTodayDate = new java.text.SimpleDateFormat("MMdd", java.util.Locale.US).format(new java.util.Date());
        checkDevice();
        animateStatsIn();
    }

    @Override
    protected void onResume() {
        super.onResume();
        startPieRefresh();
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopPieRefresh();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopPieRefresh();
        gcHandler.removeCallbacksAndMessages(null);
        if (mGcWatchdog != null) gcHandler.removeCallbacks(mGcWatchdog);
        if (mProgressAnimator != null) {
            mProgressAnimator.cancel();
            mProgressAnimator = null;
        }
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        F2fsHelper.get().stopMonitor();
        F2fsHelper.shutdownExecutor();
    }

    // ==================== Pie realtime refresh ====================
    private void startPieRefresh() {
        stopPieRefresh();
        pieRefreshHandler.postDelayed(pieRefreshRunnable, PIE_REFRESH_INTERVAL_MS);
    }

    private void stopPieRefresh() {
        pieRefreshHandler.removeCallbacks(pieRefreshRunnable);
    }

    private final Runnable pieRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || isDestroyed()) return;
            updateBlockPie();
            updateHBar();
            pieRefreshHandler.postDelayed(this, PIE_REFRESH_INTERVAL_MS);
        }
    };

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean("isF2fs", isF2fs);
        outState.putBoolean("isRoot", isRoot);
        outState.putLongArray("historyDurations", toLongArray(historyDurations));
        outState.putBooleanArray("historySuccess", toBoolArray(historySuccess));
        outState.putLongArray("historyTrimBytes", toLongArray(historyTrimBytes));
        outState.putLongArray("historySyncMs", toLongArray(historySyncMs));
        outState.putLongArray("historyGcMs", toLongArray(historyGcMs));
        outState.putLongArray("historyTrimMs", toLongArray(historyTrimMs));
        outState.putIntArray("historyDirtySegs", toIntArray(historyDirtySegs));
        outState.putLongArray("historyUfsWrite", toLongArray(historyUfsWrite));
        outState.putStringArrayList("historyWriteDates", new ArrayList<>(historyWriteDates));
        outState.putIntegerArrayList("scoreHistory", new ArrayList<>(scoreHistory));
        outState.putLongArray("scoreTimestamps", toLongArray(scoreTimestamps));
    }

    @Override
    protected void onRestoreInstanceState(Bundle savedInstanceState) {
        super.onRestoreInstanceState(savedInstanceState);
        isF2fs = savedInstanceState.getBoolean("isF2fs", false);
        isRoot = savedInstanceState.getBoolean("isRoot", false);
        // If Activity was recreated while GC may still be running in kernel,
        // probe gc_urgent asynchronously and lock UI if active.
        isGcRunning = false;
        // Defensive: disable GC button during probe to prevent race-condition re-trigger
        if (btnFullGc != null) {
            btnFullGc.setEnabled(false);
            btnFullGc.setText(getString(R.string.btn_executing));
            btnFullGc.setBackgroundColor(Color.parseColor("#FF6E7681"));
        }
        if (!BuildConfig.IS_DEMO) {
            F2fsHelper.runSu("cat " + F2fsHelper.get().getDevicePath() + "/gc_urgent", r -> runOnUiThread(() -> {
                if (isFinishing() || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed())) return;
                boolean gcActive = false;
                if (r != null && !r.startsWith("ERR:")) {
                    try {
                        int gv = Integer.parseInt(r.trim());
                        if (gv != 0) {
                            gcActive = true;
                            isGcRunning = true;
                            if (btnFullGc != null) {
                                btnFullGc.setEnabled(false);
                                btnFullGc.setText(getString(R.string.btn_executing));
                                btnFullGc.setBackgroundColor(Color.parseColor("#FF6E7681"));
                            }
                            // Restore progress panel since Activity was recreated during GC
                            if (cardGcProgress != null) {
                                cardGcProgress.setVisibility(View.VISIBLE);
                                lastGcProgress = 0;
                                if (progressGC != null) progressGC.setProgress(0);
                                if (tvGcPercent != null) tvGcPercent.setText("--");
                                if (tvGcStep != null) {
                                    tvGcStep.setText(getString(R.string.step_gc) + ": GC running (reconstructed)...");
                                }
                                if (layoutGcReport != null) layoutGcReport.setVisibility(View.GONE);
                            }
                            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                            // Start poller to track background GC progress
                            startGcRestorePoller();
                            // Re-arm watchdog for reconstructed GC state (15 min max)
                            if (mGcWatchdog != null) gcHandler.removeCallbacks(mGcWatchdog);
                            mGcWatchdog = () -> {
                                if (isGcRunning) {
                                    Log.w(TAG, "GC watchdog triggered after Activity restore");
                                    isGcRunning = false;
                                    if (btnFullGc != null && !isFinishing()) {
                                        btnFullGc.setEnabled(true);
                                        btnFullGc.setText(getString(R.string.btn_exec));
                                        btnFullGc.setBackgroundColor(Color.parseColor("#FF238636"));
                                    }
                                    if (cardGcProgress != null && !isFinishing()) cardGcProgress.setVisibility(View.GONE);
                                    if (mGcRestorePoller != null) gcHandler.removeCallbacks(mGcRestorePoller);
                                    showToast("GC timeout after restore - please retry");
                                }
                            };
                            gcHandler.postDelayed(mGcWatchdog, 15 * 60 * 1000);
                            showToast(getString(R.string.err_busy));
                        }
                    } catch (NumberFormatException ignored) {}
                }
                // If no GC active, re-enable button
                if (!gcActive && btnFullGc != null && !isFinishing()) {
                    btnFullGc.setEnabled(true);
                    btnFullGc.setText(getString(R.string.btn_exec));
                    btnFullGc.setBackgroundColor(Color.parseColor("#FF238636"));
                }
            }));
        } else {
            // Demo mode: just re-enable button
            if (btnFullGc != null) {
                btnFullGc.setEnabled(true);
                btnFullGc.setText(getString(R.string.btn_exec));
                btnFullGc.setBackgroundColor(Color.parseColor("#FF238636"));
            }
        }
        historyDurations = fromLongArray(savedInstanceState.getLongArray("historyDurations"));
        historySuccess = fromBoolArray(savedInstanceState.getBooleanArray("historySuccess"));
        historyTrimBytes = fromLongArray(savedInstanceState.getLongArray("historyTrimBytes"));
        historySyncMs = fromLongArray(savedInstanceState.getLongArray("historySyncMs"));
        historyGcMs = fromLongArray(savedInstanceState.getLongArray("historyGcMs"));
        historyTrimMs = fromLongArray(savedInstanceState.getLongArray("historyTrimMs"));
        historyDirtySegs = fromIntArray(savedInstanceState.getIntArray("historyDirtySegs"));
        historyUfsWrite = fromLongArray(savedInstanceState.getLongArray("historyUfsWrite"));
        ArrayList<String> whd = savedInstanceState.getStringArrayList("historyWriteDates");
        if (whd != null) historyWriteDates = new ArrayList<>(whd);
        ArrayList<Integer> sh = savedInstanceState.getIntegerArrayList("scoreHistory");
        if (sh != null) scoreHistory = new ArrayList<>(sh);
        scoreTimestamps = fromLongArray(savedInstanceState.getLongArray("scoreTimestamps"));
        updateStatusUI();
        updateLineChart();
        if (historyUfsWrite.size() > 0) updateWriteChart();
        updateBlockPie();
        fillStatsGrid();
    }

    private void initStepDrawables() {
        stepActiveDrawables = new GradientDrawable[3];
        int[] stepColors = {0xFF58A6FF, 0xFFFFA657, 0xFF238636};
        for (int i = 0; i < 3; i++) {
            GradientDrawable gd = new GradientDrawable();
            gd.setShape(GradientDrawable.OVAL);
            gd.setColor(stepColors[i]);
            stepActiveDrawables[i] = gd;
        }
        stepOffDrawable = new GradientDrawable();
        stepOffDrawable.setShape(GradientDrawable.OVAL);
        stepOffDrawable.setColor(0xFF21262D);
    }

    private void bindViews() {
        tvStatus       = findViewById(R.id.tv_gc_status);
        dotFs          = findViewById(R.id.dot_fs);
        tvInfo1        = findViewById(R.id.tv_info_1);
        tvInfo2        = findViewById(R.id.tv_info_2);
        tvInfo3        = findViewById(R.id.tv_info_3);
        tvInfo4        = findViewById(R.id.tv_info_4);
        tvInfo5        = findViewById(R.id.tv_info_5);
        btnFullGc      = findViewById(R.id.btn_full_gc);
        btnReadLog     = findViewById(R.id.btn_read_log);
        btnMonitor     = findViewById(R.id.btn_monitor);
        progressGC     = findViewById(R.id.progress_gc);
        cardGcProgress = findViewById(R.id.card_gc_progress);
        tvGcStep       = findViewById(R.id.tv_gc_step);
        tvGcPercent    = findViewById(R.id.tv_gc_percent);
        gridStats      = findViewById(R.id.grid_stats);
        chartView      = findViewById(R.id.chart_view);
        chartViewWrite = findViewById(R.id.chart_view_write);
        chartViewBlock = findViewById(R.id.chart_view_block);
        tvChartHint    = findViewById(R.id.tv_chart_hint);
        cardLogParse   = findViewById(R.id.card_log_parse);
        layoutLogItems = findViewById(R.id.layout_log_items);
        tvLogSource    = findViewById(R.id.tv_log_source);
        tvHeaderBadge  = findViewById(R.id.tv_header_badge);
        tvMetricsTitle = findViewById(R.id.tv_metrics_title);
        gcBlockGrid    = findViewById(R.id.gc_block_grid);
        chartViewHBar  = findViewById(R.id.chart_view_hbar);
        btnCollapseLog = findViewById(R.id.btn_collapse_log);
        tvF2fsBadge    = findViewById(R.id.tv_f2fs_badge);

        // GC report panel bindings
        layoutGcReport = findViewById(R.id.layout_gc_report);
        tvGcReportContent = findViewById(R.id.tv_gc_report_content);
        btnGcReportOk  = findViewById(R.id.btn_gc_report_ok);
        if (btnGcReportOk != null) {
            btnGcReportOk.setOnClickListener(v -> {
                if (layoutGcReport != null) layoutGcReport.setVisibility(View.GONE);
            });
        }

        // Score display bindings
        tvScoreValue = findViewById(R.id.tv_score_value);
        tvScoreGrade = findViewById(R.id.tv_score_grade);
        tvScore1m    = findViewById(R.id.tv_score_1m);
        tvScore5m    = findViewById(R.id.tv_score_5m);
        tvScore15m   = findViewById(R.id.tv_score_15m);

        dotStep1 = findViewById(R.id.dot_step1);
        dotStep2 = findViewById(R.id.dot_step2);
        dotStep3 = findViewById(R.id.dot_step3);

        btnFullGc.setOnClickListener(v -> { animateClick(v); runFullGC(); });
        btnReadLog.setOnClickListener(v -> { animateClick(v); readAndParseLog(); });
        btnMonitor.setOnClickListener(v -> { animateClick(v); toggleMonitor(); });
        btnCollapseLog.setOnClickListener(v -> { toggleLogCollapse(); });
    }

    // ==================== Device detection ====================
    private void checkDevice() {
        updateInfoText("", "", "--", "", null);
        if (tvHeaderBadge != null) tvHeaderBadge.setText(getString(R.string.header_badge_scanning));
        F2fsHelper.hasF2fsRoot(result -> runOnUiThread(() -> {
            isF2fs = result.contains("HAS_F2FS");
            isRoot = result.contains("HAS_ROOT");
            updateStatusUI();
            if (isF2fs) {
                updateInfoText("", "",
                               "--",
                               getString(R.string.val_awaiting),
                               null);
                // Read initial stats for cold/warm/hot and cp status + score
                F2fsHelper.get().getStatsAsync(stats -> runOnUiThread(() -> {
                    if (isFinishing() || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed())) return;
                    updateStatusWithStats(stats);
                    updateScoreDisplay(stats);
                }));
                loadHistoryFromPrefs();
                updateLineChart();
                recordWriteOnce();
                updateHBar();
                mAutoLoadLog = true;
                readAndParseLog();
            } else {
                String fsType = result.contains("ext4") ? getString(R.string.fs_ext4) : getString(R.string.fs_unknown);
                updateInfoText("FS: " + fsType, "", getString(R.string.val_na),
                               getString(R.string.val_na), null);
                // Show 0 score when no F2FS
                if (tvScoreValue != null) {
                    tvScoreValue.setText("0");
                    tvScoreGrade.setText(getString(R.string.score_critical));
                    tvScoreGrade.setTextColor(scoreToColor(0));
                }
            }
        }));
    }

    /** Update info area with temperature data, hit ratio, and CP status badge */
    private void updateStatusWithStats(F2fsHelper.F2fsStats stats) {
        // tvInfo1: cold/warm/hot data
        String tempStr = "Hot:" + stats.hotBlocks + " Warm:" + stats.warmBlocks + " Cold:" + stats.coldBlocks;
        // tvInfo2: hit ratio (file cache hit percentage)
        String hitStr = stats.hitRatio > 0 ? "Hit:" + String.format(Locale.US, "%.0f", stats.hitRatio) + "%" : "";
        // tvF2fsBadge: CP status - green "good" or red "bad"
        if (tvF2fsBadge != null) {
            if (stats.cpStatus != null && !stats.cpStatus.isEmpty()) {
                boolean isGood = stats.cpStatus.equalsIgnoreCase("good");
                tvF2fsBadge.setText(isGood ? "\u826f\u597d" : "\u6b20\u4f73");
                tvF2fsBadge.setTextColor(isGood ? Color.parseColor("#FF238636") : Color.parseColor("#FFF85149"));
                tvF2fsBadge.setBackgroundColor(isGood ? Color.parseColor("#FF0D1117") : Color.parseColor("#FF0D1117"));
            } else {
                tvF2fsBadge.setText("--");
                tvF2fsBadge.setTextColor(Color.parseColor("#FF58A6FF"));
            }
        }
        String info3 = (tvInfo3 != null && tvInfo3.getText() != null) ? tvInfo3.getText().toString() : "";
        String info4 = (tvInfo4 != null && tvInfo4.getText() != null) ? tvInfo4.getText().toString() : "";
        String info5 = null;
        if (tvInfo5 != null && tvInfo5.getVisibility() == View.VISIBLE && tvInfo5.getText() != null) {
            info5 = tvInfo5.getText().toString();
        }
        updateInfoText(tempStr, hitStr, info3, info4, info5);

        // Update score display
        updateScoreDisplay(stats);
    }

    /** Manually refresh write (bar) chart with current stats, keep max 5 entries */
    private void recordWriteOnce() {
        if (mWriteRecorded) return;
        F2fsHelper.get().getStatsAsync(new F2fsHelper.StatsCallback() {
            @Override
            public void onStats(F2fsHelper.F2fsStats stats) {
                runOnUiThread(() -> {
                    if (isFinishing() || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed())) return;
                    if (mWriteRecorded) return;
                    long mbVal = stats.ufsWriteBytes / (1024L * 1024L);
                    if (mbVal > 0) {
                        historyUfsWrite.add(mbVal);
                        historyWriteDates.add(mTodayDate);
                        while (historyUfsWrite.size() > MAX_WRITE_HISTORY) {
                            historyUfsWrite.remove(0);
                            historyWriteDates.remove(0);
                        }
                        mWriteRecorded = true;
                        saveHistoryToPrefs();
                    }
                    updateWriteChart();
                });
            }
        });
    }

    private void updateStatusUI() {
        if (BuildConfig.IS_DEMO) {
            tvStatus.setText(getString(R.string.demo_status));
            setDotColor(dotFs, "#FF238636");
            if (tvHeaderBadge != null) {
                tvHeaderBadge.setText(getString(R.string.header_badge_demo));
                tvHeaderBadge.setTextColor(Color.parseColor("#FFFFA657"));
            }
            recordWriteOnce();
            // Demo mode: compute score from demo stats
            F2fsHelper.get().getStatsAsync(stats -> runOnUiThread(() -> updateScoreDisplay(stats)));
        } else if (isF2fs) {
            tvStatus.setText("F2FS | Root=" + (isRoot ? getString(R.string.root_yes) : getString(R.string.root_no)));
            setDotColor(dotFs, "#FF238636");
            if (tvHeaderBadge != null) {
                tvHeaderBadge.setText(getString(R.string.header_badge_online));
                tvHeaderBadge.setTextColor(Color.parseColor("#FF238636"));
            }
        } else {
            tvStatus.setText(getString(R.string.status_no_f2fs));
            setDotColor(dotFs, "#FFF85149");
            if (tvHeaderBadge != null) {
                tvHeaderBadge.setText(getString(R.string.header_badge_offline));
                tvHeaderBadge.setTextColor(Color.parseColor("#FF8B949E"));
            }
        }
        fillStatsGrid();
    }

    private void setDotColor(View dot, String colorHex) {
        if (dot == null) return;
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(Color.parseColor(colorHex));
        dot.setBackground(gd);
    }

    private void updateInfoText(String s1, String s2, String s3, String s4, String s5) {
        if (tvInfo1 != null) tvInfo1.setText(s1 != null ? s1 : "");
        if (tvInfo2 != null) tvInfo2.setText(s2 != null ? s2 : "");
        if (tvInfo3 != null) tvInfo3.setText(s3 != null ? s3 : "");
        if (tvInfo4 != null) tvInfo4.setText(s4 != null ? s4 : "");
        if (tvInfo5 != null) {
            if (s5 != null) {
                tvInfo5.setVisibility(View.VISIBLE);
                tvInfo5.setText(s5);
            } else {
                tvInfo5.setVisibility(View.GONE);
            }
        }
    }

    // ==================== One-click 3-step GC ====================
    private void runFullGC() {
        if (!isF2fs && !BuildConfig.IS_DEMO) { showToast(getString(R.string.err_no_f2fs)); return; }
        if (!isRoot && !BuildConfig.IS_DEMO)  { showToast(getString(R.string.err_no_root)); return; }
        if (isGcRunning) { showToast(getString(R.string.err_busy)); return; }

        // Guard critical UI controls
        if (cardGcProgress == null || progressGC == null || tvGcPercent == null
            || tvGcStep == null || btnFullGc == null) {
            showToast("UI not ready");
            return;
        }

        isGcRunning = true;
        lastGcProgress = 0;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        cardGcProgress.setVisibility(View.VISIBLE);
        if (layoutGcReport != null) layoutGcReport.setVisibility(View.GONE);
        progressGC.setProgress(0);
        tvGcPercent.setText("0%");
        setStepActive(0, false);
        setStepActive(1, false);
        setStepActive(2, false);

        // Disable GC button during execution
        btnFullGc.setEnabled(false);
        btnFullGc.setText(getString(R.string.btn_executing));
        btnFullGc.setBackgroundColor(Color.parseColor("#FF6E7681"));

        // Watchdog: if the GC pipeline gets stuck (e.g. executor task dropped), force-reset after 15 min
        mGcWatchdog = () -> {
            if (isGcRunning) {
                Log.w("F2FSGC", "GC watchdog triggered: forcing reset after 15min timeout");
                isGcRunning = false;
                if (btnFullGc != null && !isFinishing()) {
                    btnFullGc.setEnabled(true);
                    btnFullGc.setText(getString(R.string.btn_exec));
                    btnFullGc.setBackgroundColor(Color.parseColor("#FF238636"));
                }
                if (cardGcProgress != null && !isFinishing()) cardGcProgress.setVisibility(View.GONE);
                showToast("GC timeout - please retry");
            }
        };
        gcHandler.postDelayed(mGcWatchdog, 15 * 60 * 1000);

        // Step 1: Sync
        setStepActive(0, true);
        tvGcStep.setText(getString(R.string.step_sync) + ": Syncing FS...");
        updateInfoText("",
                       "",
                       getString(R.string.fmt_step_executing).replace("%d", "1"),
                       getString(R.string.val_awaiting),
                       null);

        long t0 = System.currentTimeMillis();
        F2fsHelper.runSu("sync", r1 -> runOnUiThread(() -> {
            if (isFinishing() || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed())) return;
            currentSyncMs = System.currentTimeMillis() - t0;
            tvGcStep.setText(String.format(getString(R.string.fmt_sync_done), currentSyncMs));
            animateProgress(progressGC, 0, 10, 300);
            tvGcPercent.setText("10%");
            setStepActive(0, true);

            // Hold sync UI for 2s before proceeding to GC
            gcHandler.postDelayed(() -> {
                if (isFinishing() || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed())) return;

                // Step 2: Continuous GC - echo 1, monitor dirty until < 400
                setStepActive(1, true);
                tvGcStep.setText(getString(R.string.step_gc) + ": GC running...");
                updateInfoText("",
                               "",
                               getString(R.string.fmt_step_executing).replace("%d", "2"),
                               getString(R.string.val_awaiting),
                               null);

                // Reset block grid for data-driven updates (no time-based animation)
                if (gcBlockGrid != null) {
                    gcBlockGrid.resetGrid(0.35f);
                    // Do NOT startGcAnimation - grid is updated by onDirtyUpdate data
                }

                long tGc = System.currentTimeMillis();
            F2fsHelper.startGCAndMonitor(new F2fsHelper.GcProgressCallback() {
                private int gcInitialDirty = 0;

                @Override
                public void onGcStart(int initialDirty) {
                    gcInitialDirty = initialDirty;
                }

                @Override
                public void onDirtyUpdate(int dirtySegs, long elapsedMs) {
                    if (isFinishing() || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed())) return;
                    currentDirtySegs = dirtySegs;
                    // Progress: map dirty ratio directly to 11%-94%
                    int pct;
                    int stopThresh = F2fsHelper.DIRTY_STOP_THRESHOLD;
                    if (gcInitialDirty > stopThresh && dirtySegs > 0) {
                        // pct = 11 + 83 * (1 - dirtySegs / gcInitialDirty)
                        // When dirtySegs == gcInitialDirty -> pct = 11 (just started)
                        // When dirtySegs == stopThresh     -> pct = 94 (about to finish)
                        float remainingRatio = (dirtySegs - stopThresh) / (float)(gcInitialDirty - stopThresh);
                        remainingRatio = Math.max(0f, Math.min(1f, remainingRatio));
                        pct = 11 + (int)(83 * (1f - remainingRatio));
                    } else if (gcInitialDirty > 0) {
                        // Already close to target, use time-based progress
                        pct = 11 + (int)(83 * Math.min(elapsedMs, 15000) / 15000f);
                    } else {
                        // Unknown initial dirty, linear time-based
                        pct = 11 + (int)(83 * Math.min(elapsedMs, 30000) / 30000f);
                    }
                    if (pct > 94) pct = 94;
                    if (pct < lastGcProgress) pct = lastGcProgress;
                    else lastGcProgress = pct;
                    String gcInfo = "Dirty: " + dirtySegs + " / " + formatTime(elapsedMs);
                    tvGcStep.setText(gcInfo);
                    tvGcPercent.setText(pct + "%");
                    progressGC.setProgress(pct);

                    // Update block grid with actual F2FS stats for accurate proportions
                    if (gcBlockGrid != null) {
                        F2fsHelper.get().getStatsAsync(stats -> runOnUiThread(() -> {
                            if (gcBlockGrid != null && !isFinishing()) {
                                gcBlockGrid.updateByActualStats(
                                    stats.dirtySegments,
                                    stats.prefreeSegments,
                                    stats.freeSegments,
                                    stats.totalSegments
                                );
                            }
                        }));
                    }
                }

                @Override
                public void onDone(String result, int finalDirty, long totalMs) {
                    if (isFinishing() || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed())) return;
                    currentGcMs = System.currentTimeMillis() - tGc;

                    // Stop GC animation
                    if (gcBlockGrid != null) {
                        gcBlockGrid.stopAnimation();
                    }

                    tvGcStep.setText(String.format(getString(R.string.fmt_gc_done), currentGcMs)
                        + " | dirty=" + finalDirty);
                    animateProgress(progressGC, 94, 95, 200);
                    tvGcPercent.setText("95%");

                // Step 3: fstrim
                setStepActive(2, true);
                tvGcStep.setText(getString(R.string.step_trim) + ": " + getString(R.string.fmt_trim_executing));
                updateInfoText("",
                               "",
                               getString(R.string.fmt_step_executing).replace("%d", "3"),
                               getString(R.string.fmt_step_computing),
                               null);

                long tTrim = System.currentTimeMillis();
                F2fsHelper.runSmFstrim(r3 -> runOnUiThread(() -> {
                    if (isFinishing() || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed())) return;
                    currentTrimMs = System.currentTimeMillis() - tTrim;
                    rawLogOutput = r3;
                    currentTrimBytes = parseTrimBytes(r3);
                    currentSuccess = true;

                    tvGcStep.setText(String.format(getString(R.string.fmt_all_complete),
                            (currentSyncMs + currentGcMs + currentTrimMs)));
                    animateProgress(progressGC, 95, 100, 500);
                    tvGcPercent.setText("100%");
                    setStepActive(2, true);

                    // Fetch stats async to avoid blocking main thread with su commands
                    F2fsHelper.get().getStatsAsync(doneStats -> runOnUiThread(() -> {
                        if (isFinishing() || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed())) return;
                        mGcReportStats = doneStats;
                        String cpDoneStr = doneStats.cpCount > 0
                            ? "CP:" + doneStats.cpCount + "(" + doneStats.bgCpCount + ")"
                            : "--";
                        updateInfoText("",
                                       "",
                                       cpDoneStr,
                                       "",
                                       null);
                    }));

                    gcHandler.postDelayed(() -> {
                        if (isFinishing()) return;
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed()) return;
                        gcHandler.removeCallbacks(mGcWatchdog);
                        if (mGcRestorePoller != null) gcHandler.removeCallbacks(mGcRestorePoller);
                        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                        cardGcProgress.setVisibility(View.GONE);
                        isGcRunning = false;
                        // Restore GC button
                        btnFullGc.setEnabled(true);
                        btnFullGc.setText(getString(R.string.btn_exec));
                        btnFullGc.setBackgroundColor(Color.parseColor("#FF238636"));
                        saveCurrentToHistory();
                        updateLineChart();
                        fillStatsGrid();
                        updateHBar();
                        // Refresh temperature data and CP status after GC
                        F2fsHelper.get().getStatsAsync(stats -> runOnUiThread(() -> {
                            if (!isFinishing()) updateStatusWithStats(stats);
                        }));
                        // Show GC completion report
                        showGcReport();
                        showToast(getString(R.string.ok_gc_complete));
                    }, 2000);
                }));                  // close inner runOnUiThread + runSmFstrim
            }});                       // close onDone + anonymous class + startGCAndMonitor
        }, 2000);                        // close postDelayed
    }));                                 // close outer runOnUiThread + runSu
    }

    private void setStepActive(int step, boolean active) {
        View[] dots = {dotStep1, dotStep2, dotStep3};
        if (step >= 0 && step < dots.length && dots[step] != null) {
            if (active) dots[step].setBackground(stepActiveDrawables[step]);
            else dots[step].setBackground(stepOffDrawable);
        }
    }

    /**
     * When Activity is recreated while GC is still running in the background
     * (e.g. screen rotation), start a poller to check gc_urgent and update
     * the progress panel until GC actually finishes.
     */
    private void startGcRestorePoller() {
        if (mGcRestorePoller != null) gcHandler.removeCallbacks(mGcRestorePoller);
        mGcRestorePoller = new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) return;
                if (!isGcRunning) return;
                // Check if kernel GC has stopped
                F2fsHelper.runSu("cat " + F2fsHelper.get().getDevicePath() + "/gc_urgent", r -> {
                    if (r != null && !r.startsWith("ERR:")) {
                        try {
                            int gv = Integer.parseInt(r.trim());
                            if (gv == 0) {
                                runOnUiThread(() -> {
                                    if (isFinishing() || isDestroyed()) return;
                                    isGcRunning = false;
                                    if (mGcRestorePoller != null) gcHandler.removeCallbacks(mGcRestorePoller);
                                    if (cardGcProgress != null) cardGcProgress.setVisibility(View.GONE);
                                    if (btnFullGc != null) {
                                        btnFullGc.setEnabled(true);
                                        btnFullGc.setText(getString(R.string.btn_exec));
                                        btnFullGc.setBackgroundColor(Color.parseColor("#FF238636"));
                                    }
                                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                                    showToast(getString(R.string.ok_gc_complete));
                                    fillStatsGrid();
                                    updateHBar();
                                });
                                return;
                            }
                        } catch (NumberFormatException ignored) {}
                    }
                    // GC still running: update dirty info (do NOT touch progress bar - no initial dirty known)
                    F2fsHelper.get().getStatsAsync(stats -> runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed() || !isGcRunning) return;
                        if (tvGcStep != null) {
                            tvGcStep.setText("Dirty: " + stats.dirtySegments + " (bg GC)");
                        }
                    }));
                    gcHandler.postDelayed(mGcRestorePoller, 2000);
                });
            }
        };
        gcHandler.postDelayed(mGcRestorePoller, 2000);
    }

    // ==================== Log parser ====================
    private void readAndParseLog() {
        if ((!isF2fs || !isRoot) && !BuildConfig.IS_DEMO) {
            showToast(getString(R.string.err_need_f2fs_root));
            return;
        }
        if (isLogLoading) return;
        isLogLoading = true;
        showToast(getString(R.string.log_reading));
        isLogCollapsed = false;
        F2fsHelper.getAllLogsAsync(logData -> runOnUiThread(() -> {
            isLogLoading = false;
            if (isFinishing() || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed())) return;
            if (cardLogParse == null || layoutLogItems == null || btnCollapseLog == null || tvLogSource == null) return;
            cardLogParse.setVisibility(View.VISIBLE);
            layoutLogItems.setVisibility(View.VISIBLE);
            btnCollapseLog.setVisibility(View.VISIBLE);
            btnCollapseLog.setText("\u25BD \u6298\u53e0");
            String timeStr = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(new java.util.Date());
            tvLogSource.setText(timeStr);
            layoutLogItems.removeAllViews();
            parseAndDisplayLogs(logData);
            animateView(cardLogParse);
            updateChartsFromLog(logData);
            updateHBar();
            if (mAutoLoadLog) {
                mAutoLoadLog = false;
                if (!isLogCollapsed) toggleLogCollapse();
            }
        }));
    }

    // ==================== Realtime monitor ====================
    private void toggleLogCollapse() {
        isLogCollapsed = !isLogCollapsed;
        if (isLogCollapsed) {
            layoutLogItems.setVisibility(View.GONE);
            btnCollapseLog.setText("\u25B2 \u5c55\u5f00");
        } else {
            layoutLogItems.setVisibility(View.VISIBLE);
            btnCollapseLog.setText("\u25BD \u6298\u53e0");
        }
    }

    // ==================== Realtime monitor (actual) ====================
    private void toggleMonitor() {
        F2fsHelper helper = F2fsHelper.get();
        if (helper.isMonitoring()) {
            helper.stopMonitor();
            if (tvMetricsTitle != null) tvMetricsTitle.setTextColor(Color.parseColor("#FF8B949E"));
            btnMonitor.setText(getString(R.string.btn_monitor_off));
            monitorStartTimeMs = 0;
            mLastMonitorBytes = -1;
            mCurrentWriteRateMBps = 0.0;
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            showToast(getString(R.string.monitor_stopped));
        } else {
            if ((!isF2fs || !isRoot) && !BuildConfig.IS_DEMO) {
                showToast(getString(R.string.err_need_f2fs_root));
                return;
            }
            monitorStartTimeMs = System.currentTimeMillis();
            mLastMonitorBytes = -1;
            mLastMonitorTimeMs = 0;
            mCurrentWriteRateMBps = 0.0;
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (tvMetricsTitle != null) tvMetricsTitle.setTextColor(Color.parseColor("#FF238636"));
            helper.startMonitor((rawData, stats) -> runOnUiThread(() -> {
                if (isFinishing() || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed())) return;
                // Defensive: if monitoring is running but flag was lost (e.g. after GC), re-add it
                if (monitorStartTimeMs > 0) {
                    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
                currentDirtySegs = stats.dirtySegments;

                // Compute write rate from F2fsHelper's writeDeltaBytes (delta since last read)
                // MONITOR_INTERVAL_MS = 2000, so rate = deltaBytes / 2s
                if (stats.writeDeltaBytes > 0) {
                    mCurrentWriteRateMBps = (stats.writeDeltaBytes / (1024.0 * 1024.0)) / 2.0;
                } else {
                    mCurrentWriteRateMBps = 0.0;
                }

                // Build disk fragment string (includes Trim: label from buildFragmentInfo)
                String fragStr = buildFragmentInfo(stats);

                String segInfo = stats.totalSegments > 0
                    ? String.format(Locale.US, "%d%% (%d/%d)", (int)stats.segmentUsePct, stats.usedSegments, stats.totalSegments)
                    : "--";
                String dirtyInfo = stats.totalSegments > 0
                    ? String.format(Locale.US, "Dirty: %d/%d (%d%%)", stats.dirtySegments, stats.totalSegments,
                        stats.dirtySegments * 100 / stats.totalSegments)
                    : "--";
                String writeStr = formatBytes(stats.ufsWriteBytes);
                long monitorElapsedMs = (monitorStartTimeMs > 0) ? (System.currentTimeMillis() - monitorStartTimeMs) : 0;
                String uptimeStr = formatUptime(monitorElapsedMs);
                // Use pre-computed write rate from actual monitor interval
                String writeRateStr = "--";
                if (mCurrentWriteRateMBps >= 0.001) {
                    writeRateStr = String.format(Locale.US, "%.2f MB/s", mCurrentWriteRateMBps);
                }
                // Temperature data and hit ratio
                String tempStr = "Hot:" + stats.hotBlocks + " Warm:" + stats.warmBlocks + " Cold:" + stats.coldBlocks;
                String hitStr = stats.hitRatio > 0 ? "Hit:" + String.format(Locale.US, "%.0f", stats.hitRatio) + "% Val:" + stats.validBlocks : "Val:" + stats.validBlocks;
                String prefreeInfo = stats.totalSegments > 0
                    ? "PreFree: " + stats.prefreeSegments
                    : "--";
                String cpStr = stats.cpCount > 0
                    ? "CP:" + stats.cpCount + "(" + stats.bgCpCount + ") GC:" + stats.gcCount + "(" + stats.bgGcCount + ")"
                    : "--";
                updateInfoText(tempStr,
                               hitStr,
                               cpStr,
                               dirtyInfo + " | " + prefreeInfo,
                               fragStr.isEmpty() ? null : fragStr);
                // Update CP badge
                if (tvF2fsBadge != null) {
                    if (stats.cpStatus != null && !stats.cpStatus.isEmpty()) {
                        boolean isGood = stats.cpStatus.equalsIgnoreCase("good");
                        tvF2fsBadge.setText(isGood ? "\u826f\u597d" : "\u6b20\u4f73");
                        tvF2fsBadge.setTextColor(isGood ? Color.parseColor("#FF238636") : Color.parseColor("#FFF85149"));
                    }
                }

                if (!isGcRunning) {
                    fillStatsGrid();
                    updateChartsFromLog(rawData);
                    updateHBar();
                    // Update score display during monitor
                    updateScoreDisplay(stats);
                }
            }));
            btnMonitor.setText(getString(R.string.btn_monitor_on));
            showToast(getString(R.string.monitor_started));
        }
    }

    /** Build disk fragment info string from stats */
    private String buildFragmentInfo(F2fsHelper.F2fsStats stats) {
        float trimCov = calcTrimCoveragePct(stats);
        String trimStr = trimCov > 0f ? " Trim:" + String.format(Locale.US, "%.2f%%", trimCov) : "";
        if (stats.bdf > 0) {
            String level;
            if (stats.bdf < 30) level = "\u4f4e";
            else if (stats.bdf < 60) level = "\u4e2d";
            else level = "\u9ad8";
            return "\u788e\u7247: BDF=" + stats.bdf + "(" + level + ") avg=" + stats.avgVblocks + trimStr;
        }
        if (stats.totalSegments > 0 && stats.dirtySegments > 0) {
            int fragPct = stats.dirtySegments * 100 / stats.totalSegments;
            String level = fragPct < 5 ? "\u4f4e" : fragPct < 15 ? "\u4e2d" : "\u9ad8";
            return "\u788e\u7247: " + fragPct + "% (" + level + ") dirty=" + stats.dirtySegments + trimStr;
        }
        return trimStr.isEmpty() ? "" : trimStr.trim();
    }

    // ==================== Log parsing & display ====================
    private void parseAndDisplayLogs(String rawLog) {
        if (layoutLogItems == null) return;
        layoutLogItems.removeAllViews();

        if (rawLog == null || rawLog.trim().isEmpty()) {
            addLogItemRow("[!]", "\u72b6\u6001", "\u65e0\u6570\u636e", "\u672a\u627e\u5230 F2FS \u7edf\u8ba1\u6570\u636e");
            return;
        }

        // Debugfs status format
        if (rawLog.contains("Utilization:") && rawLog.contains("Main area:")) {
            F2fsHelper.F2fsStats st = F2fsHelper.parseDebugfsStatus(rawLog);
            addIfNotEmpty("[\u5229\u7528\u7387]", "\u5229\u7528\u7387", st.utilizationPct > 0 ? st.utilizationPct + "%" : null, "\u6587\u4ef6\u7cfb\u7edf\u4f7f\u7528\u7387");
            addIfNotEmpty("[GC]", "GC\u6b21\u6570", st.gcCount > 0 ? String.valueOf(st.gcCount) : null, "\u603bGC\u6b21\u6570 | \u540e\u53f0:" + st.bgGcCount);
            addIfNotEmpty("[CP]", "\u68c0\u67e5\u70b9", st.cpCount > 0 ? String.valueOf(st.cpCount) : null, "\u603b\u68c0\u67e5\u70b9 | \u540e\u53f0:" + st.bgCpCount);
            addIfNotEmpty("[\u6709\u6548\u5757]", "\u6709\u6548\u6570\u636e", st.validBlocks > 0 ? String.valueOf(st.validBlocks) : null, "\u6709\u6548\u6570\u636e\u5757\u6570");
            if (st.totalSegments > 0) {
                addIfNotEmpty("[\u810f\u6bb5]", "\u810f\u6bb5", st.dirtySegments + " (" + String.format(Locale.US, "%.1f", st.dirtySegPct) + "%)", "\u810f\u6bb5\u5360\u6bd4");
            } else {
                addIfNotEmpty("[\u810f\u6bb5]", "\u810f\u6bb5", st.dirtySegments > 0 ? String.valueOf(st.dirtySegments) : null, "\u810f\u6bb5\u6570\u91cf");
            }
            addIfNotEmpty("[\u7a7a\u95f2\u6bb5]", "\u7a7a\u95f2\u6bb5", st.freeSegments > 0 ? String.valueOf(st.freeSegments) : null, "\u53ef\u7528\u7a7a\u95f2\u6bb5");
            addIfNotEmpty("[\u9884\u91ca\u653e\u6bb5]", "\u5f85\u91ca\u653e", st.prefreeSegments > 0 ? String.valueOf(st.prefreeSegments) : null, "\u7b49\u5f85\u91ca\u653e\u7684\u6bb5");
            addIfNotEmpty("[IPU]", "\u539f\u5730\u66f4\u65b0", st.ipuCount > 0 ? String.valueOf(st.ipuCount) : null, "\u539f\u5730\u66f4\u65b0\u5757\u6570");
            addIfNotEmpty("[SSR]", "SSR \u540c\u6b65\u56de\u6536", st.ssrBlocks + "/" + st.ssrSegments, "\u9759\u6001\u6bb5\u91cd\u5199\u5757\u6570/\u6bb5\u6570");
            addIfNotEmpty("[LFS]", "\u65e5\u5fd7\u5199\u5165", (st.lfsBlocks > 0 || st.lfsSegments > 0) ? st.lfsBlocks + "/" + st.lfsSegments : null, "\u65e5\u5fd7\u7ed3\u6784\u5316\u5199\u5165");
            addIfNotEmpty("[BDF]", "\u788e\u7247\u5ea6", st.bdf > 0 ? st.bdf + " / avg:" + st.avgVblocks : null, "\u6bb5\u5206\u6563\u5ea6/\u5e73\u5747\u6709\u6548\u5757");
            addIfNotEmpty("[\u5185\u5b58]", "\u5185\u5b58\u5360\u7528", st.memoryKb > 0 ? String.valueOf(st.memoryKb) : null, "F2FS \u5185\u5b58 KB");
            float trimCov = calcTrimCoveragePct(st);
            String trimCovStr = trimCov > 0f ? String.format(Locale.US, "%.1f%%", trimCov) : (trimCov == 0f && st.freeSegments > 0 ? "0.0%" : null);
            addIfNotEmpty("[TRIM]", "TRIM\u8986\u76d6\u7387", trimCovStr, "trim\u5df2\u5904\u7406\u7684\u767e\u5206\u6bd4");
            // Temperature data
            addIfNotEmpty("[HOT]", "\u70ed\u6570\u636e", st.hotBlocks > 0 ? String.valueOf(st.hotBlocks) : null, "\u70ed\u6570\u636e\u5757\u6570");
            addIfNotEmpty("[WARM]", "\u6e29\u6570\u636e", st.warmBlocks > 0 ? String.valueOf(st.warmBlocks) : null, "\u6e29\u6570\u636e\u5757\u6570");
            addIfNotEmpty("[COLD]", "\u51b7\u6570\u636e", st.coldBlocks > 0 ? String.valueOf(st.coldBlocks) : null, "\u51b7\u6570\u636e\u5757\u6570");
            addIfNotEmpty("[HIT]", "\u7f13\u5b58\u547d\u4e2d\u7387", st.hitRatio > 0 ? String.format(Locale.US, "%.0f", st.hitRatio) + "%" : null, "\u6587\u4ef6\u8fde\u7eed\u5757\u7f13\u5b58\u547d\u4e2d\u7387");
            addIfNotEmpty("[CP]", "CP\u72b6\u6001", st.cpStatus != null && !st.cpStatus.isEmpty() ? st.cpStatus : null, "\u68c0\u67e5\u70b9\u72b6\u6001");

            if (layoutLogItems.getChildCount() == 0) {
                addLogItemRow("[i]", "\u72b6\u6001", "\u5df2\u89e3\u6790", "debugfs \u6570\u636e\u5df2\u8bfb\u53d6\u4f46\u65e0\u6709\u6548\u6570\u503c");
            }
            return;
        }

        // Sysfs fallback: regex-based parsing, only add items with actual values
        boolean foundAny = false;

        Pattern gcCountP = Pattern.compile("(?:gc_count|cp_count|GC count).*?[:=]?\\s*(\\d+)", Pattern.CASE_INSENSITIVE);
        Matcher m = gcCountP.matcher(rawLog);
        if (m.find()) { addLogItemRow("[GC]", "GC\u6b21\u6570", m.group(1), "\u5783\u573e\u56de\u6536\u603b\u6b21\u6570"); foundAny = true; }

        Pattern vbP = Pattern.compile("(?:valid_blocks?|valid.*block).*?[:=]?\\s*(\\d+)", Pattern.CASE_INSENSITIVE);
        m = vbP.matcher(rawLog);
        if (m.find()) {
            long v = safeParseLong(m.group(1), 0);
            if (v > 0) { addLogItemRow("[\u6709\u6548\u5757]", "\u6709\u6548\u6570\u636e", String.valueOf(v), "\u6709\u6548\u6570\u636e\u5757\u6570\u91cf"); foundAny = true; }
        }

        Pattern discP = Pattern.compile("(?:discard_cmd|discard).*?[:=]?\\s*(\\d+)", Pattern.CASE_INSENSITIVE);
        m = discP.matcher(rawLog);
        if (m.find()) { addLogItemRow("[TRIM]", "TRIM\u6307\u4ee4", m.group(1), "Discard \u6307\u4ee4\u8ba1\u6570"); foundAny = true; }

        Pattern segP = Pattern.compile("(\\d+)\\s*/\\s*(\\d+)");
        m = segP.matcher(rawLog);
        boolean foundSeg = false;
        while (m.find() && !foundSeg) {
            try {
                int used = Integer.parseInt(m.group(1)), tot = Integer.parseInt(m.group(2));
                if (tot > 0 && tot <= 65536 && used <= tot) {
                    int pct = used * 100 / tot;
                    String health = pct < 80 ? "\u5065\u5eb7" : pct < 95 ? "\u8f7b\u5ea6\u788e\u7247" : "\u91cd\u5ea6\u788e\u7247";
                    addLogItemRow("[\u6bb5\u4f7f\u7528\u7387]", "\u6bb5\u4f7f\u7528\u7387", pct + "%", health);
                    foundAny = true; foundSeg = true;
                }
            } catch (NumberFormatException ignored) {}
        }

        Pattern freeP = Pattern.compile("(?:free_seg|prefree).*?[:=]?\\s*(\\d+)", Pattern.CASE_INSENSITIVE);
        m = freeP.matcher(rawLog);
        if (m.find()) { addLogItemRow("[\u7a7a\u95f2\u6bb5]", "\u7a7a\u95f2\u6bb5", m.group(1), "\u53ef\u7528\u7a7a\u95f2\u6bb5\u6570"); foundAny = true; }

        Pattern dirtyP = Pattern.compile("(?:dirty_seg|dirty).*?[:=]?\\s*(\\d+)", Pattern.CASE_INSENSITIVE);
        m = dirtyP.matcher(rawLog);
        if (m.find()) {
            int d = safeParseInt(m.group(1), 0);
            String hint = d == 0 ? "\u5e72\u51c0" : d < 10 ? "\u8f7b\u5ea6\u810f\u6bb5" : d < 50 ? "\u4e2d\u5ea6\u810f\u6bb5" : "\u4e25\u91cd\u810f\u6bb5";
            addLogItemRow("[\u810f\u6bb5]", "\u810f\u6bb5\u6570", String.valueOf(d), hint);
            foundAny = true;
        }

        Pattern cpP = Pattern.compile("(?:cp_count|checkpoint).*?[:=]\\s*(\\d+)", Pattern.CASE_INSENSITIVE);
        m = cpP.matcher(rawLog);
        if (m.find()) { addLogItemRow("[CP]", "\u68c0\u67e5\u70b9", m.group(1), "\u68c0\u67e5\u70b9\u8ba1\u6570"); foundAny = true; }

        Pattern nodeP = Pattern.compile("(?:node.*?(?:count|blkaddr)).*?[:=]\\s*(\\d+)", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
        m = nodeP.matcher(rawLog);
        if (m.find()) { addLogItemRow("[\u8282\u70b9]", "\u5143\u6570\u636e\u8282\u70b9", m.group(1), "\u5143\u6570\u636e\u8282\u70b9\u6761\u76ee\u6570"); foundAny = true; }

        if (rawLog.contains("gc_urgent")) {
            addLogItemRow("[\u7d27\u6025GC]", "\u7d27\u6025GC", "\u53ef\u7528", "\u652f\u6301\u7d27\u6025 GC \u89e6\u53d1");
            foundAny = true;
        }

        if (!foundAny) {
            addLogItemRow("[i]", "\u72b6\u6001", "\u65e0\u6570\u636e", "\u672a\u627e\u5230\u7ed3\u6784\u5316 sysfs \u7edf\u8ba1\u6570\u636e");
            addLogItemRow("[*]", "\u63d0\u793a", "\u8bf7\u5148\u6267\u884c GC", "\u7edf\u8ba1\u6570\u636e\u5728 GC \u6267\u884c\u540e\u751f\u6210");
        }
    }

    /** Add log item row only if value is non-null and non-empty */
    private void addIfNotEmpty(String icon, String title, String value, String hint) {
        if (value == null || value.trim().isEmpty() || value.equals("0") || value.equals("null")) return;
        addLogItemRow(icon, title, value, hint);
    }

    private void updateChartsFromLog(String rawLog) {
        if (rawLog == null) return;

        if (rawLog.contains("Utilization:") && rawLog.contains("Main area:")) {
            F2fsHelper.F2fsStats st = F2fsHelper.parseDebugfsStatus(rawLog);
            if (st.totalSegments > 0 && chartViewBlock != null) {
                chartViewBlock.setPieData(
                    new String[]{"\u6709\u6548\u6bb5", "\u810f\u6bb5", "\u5f85\u91ca\u653e", "\u7a7a\u95f2\u6bb5"},
                    new float[]{
                        Math.max(st.usedSegments, 0.5f),
                        Math.max(st.dirtySegments, 0.5f),
                        Math.max(st.prefreeSegments, 0.5f),
                        Math.max(st.freeSegments, 0.5f)
                    }
                );
            }
            tvChartHint.setText("\u6bb5\u5206\u5e03 & \u810f\u6bb5\u8d8b\u52bf");
            return;
        }

        Pattern segP = Pattern.compile("(\\d+)\\s*/\\s*(\\d+)");
        Matcher sm = segP.matcher(rawLog);
        if (sm.find()) {
            try {
                int used = Integer.parseInt(sm.group(1));
                int total = Integer.parseInt(sm.group(2));
                int free = total - used;
                if (total > 0 && total <= 65536) {
                    chartViewBlock.setPieData(
                            new String[]{"\u6709\u6548\u6bb5", "\u810f\u6bb5", "\u5f85\u91ca\u653e", "\u7a7a\u95f2\u6bb5"},
                            new float[]{Math.max(used, 0.5f), 0.5f, 0.5f, Math.max(free, 0.5f)}
                    );
                }
            } catch (Exception ignored) {}
        }

        tvChartHint.setText("\u6bb5\u5206\u5e03 & \u810f\u6bb5\u8d8b\u52bf");
    }

    private void addLogItemRow(String icon, String title, String value, String hint) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setBackgroundColor(Color.parseColor("#FF0D1117"));
        int dp8 = dp(8), dp12 = dp(12);
        row.setPadding(dp12, dp10(), dp12, dp10());
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp8;
        row.setLayoutParams(rlp);

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView iconTv = new TextView(this);
        iconTv.setText(icon);
        iconTv.setTextSize(15);
        iconTv.setTextColor(Color.parseColor("#FFE6EDF3"));
        iconTv.setMinEms(5);

        TextView titleTv = new TextView(this);
        titleTv.setText(title);
        titleTv.setTextSize(14);
        titleTv.setTypeface(null, Typeface.BOLD);
        titleTv.setTextColor(Color.parseColor("#FFE6EDF3"));
        titleTv.setSingleLine(true);

        TextView valTv = new TextView(this);
        valTv.setText(value);
        valTv.setTextSize(14);
        valTv.setTextColor(Color.parseColor("#FF58A6FF"));
        valTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        valTv.setSingleLine(true);
        valTv.setGravity(Gravity.END);

        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams valLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        iconLp.rightMargin = dp8;

        topRow.addView(iconTv, iconLp);
        topRow.addView(titleTv, titleLp);
        topRow.addView(valTv, valLp);

        TextView hintTv = new TextView(this);
        hintTv.setText(hint);
        hintTv.setTextSize(11);
        hintTv.setTextColor(Color.parseColor("#FF6E7681"));
        hintTv.setTypeface(Typeface.MONOSPACE);
        hintTv.setPadding(0, dp(4), 0, 0);

        row.addView(topRow);
        row.addView(hintTv);
        layoutLogItems.addView(row);
    }

    private int dp(int val) { return (int)(val * getResources().getDisplayMetrics().density); }
    private int dp10() { return (int)(10 * getResources().getDisplayMetrics().density); }

    static class LogItem {
        String icon, title, value, hint;
        LogItem(String i, String t, String v, String h) { icon=i; title=t; value=v; hint=h; }
    }

    // ==================== Utility ====================
    private long parseTrimBytes(String output) {
        if (output == null) return 0;
        try {
            Pattern p = Pattern.compile("(\\d+)\\s+bytes?");
            Matcher m = p.matcher(output);
            long total = 0;
            while (m.find()) {
                long parsed = Long.parseLong(m.group(1));
                if (total > Long.MAX_VALUE - parsed) { total = Long.MAX_VALUE; break; }
                total += parsed;
            }
            if (total == 0) {
                p = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*(MB|GB|KB)?", Pattern.CASE_INSENSITIVE);
                m = p.matcher(output);
                if (m.find()) {
                    double val = Double.parseDouble(m.group(1));
                    String unit = m.groupCount() >= 2 && m.group(2) != null ? m.group(2) : "";
                    if ("GB".equalsIgnoreCase(unit)) total = (long)(val * 1024 * 1024 * 1024);
                    else if ("MB".equalsIgnoreCase(unit)) total = (long)(val * 1024 * 1024);
                    else if ("KB".equalsIgnoreCase(unit)) total = (long)(val * 1024);
                    else total = (long)(val * 1024);
                }
            }
            return total;
        } catch (Exception ignored) {}
        return 0;
    }

    private String formatNumber(long n) {
        if (n >= 1000000000) return String.format(Locale.US, "%.1fB", n / 1e9);
        if (n >= 1000000) return String.format(Locale.US, "%.1fM", n / 1e6);
        if (n >= 10000) return String.format(Locale.US, "%.1fK", n / 1e3);
        return String.valueOf(n);
    }

    private int safeParseInt(String s, int fallback) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return fallback; }
    }

    private long safeParseLong(String s, long fallback) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return fallback; }
    }

    // ==================== Charts & History ====================
    private void saveCurrentToHistory() {
        long totalMs = currentSyncMs + currentGcMs + currentTrimMs;
        historyDurations.add(totalMs);
        historySuccess.add(currentSuccess);
        historyTrimBytes.add(currentTrimBytes);
        historySyncMs.add(currentSyncMs);
        historyGcMs.add(currentGcMs);
        historyTrimMs.add(currentTrimMs);
        historyDirtySegs.add(currentDirtySegs);
        while (historyDurations.size() > MAX_HISTORY) {
            historyDurations.remove(0); historySuccess.remove(0);
            historyTrimBytes.remove(0); historySyncMs.remove(0);
            historyGcMs.remove(0); historyTrimMs.remove(0);
            historyDirtySegs.remove(0);
        }
        saveHistoryToPrefs();
    }

    /** Line chart: refresh after GC */
    private void updateLineChart() {
        if (chartView == null) return;
        if (historyDirtySegs.size() > 0) {
            float[] vals = new float[historyDirtySegs.size()];
            String[] labels = new String[historyDirtySegs.size()];
            int n = vals.length;
            for (int i = 0; i < n; i++) {
                vals[i] = Math.max(0, historyDirtySegs.get(i));
                labels[i] = "#" + (n - i); // #N=oldest(left), #1=latest(right)
            }
            chartView.setLineData(vals, labels);
        } else {
            chartView.setLineData(new float[]{}, new String[]{});
        }
    }

    /** Bar chart: show UFS write history in MB (ChartView converts to GB display) */
    private void updateWriteChart() {
        if (chartViewWrite == null) return;
        int slots = MAX_WRITE_HISTORY;
        float[] vals = new float[slots];
        String[] labels = new String[slots];
        int dataSize = historyUfsWrite.size();
        for (int i = 0; i < slots; i++) {
            int dataIdx = i - (slots - dataSize);
            if (dataIdx >= 0 && dataIdx < dataSize) {
                vals[i] = historyUfsWrite.get(dataIdx);
                labels[i] = (dataIdx < historyWriteDates.size()) ? historyWriteDates.get(dataIdx) : "";
            } else {
                vals[i] = 0;
                labels[i] = "";
            }
        }
        chartViewWrite.setBarData(vals, labels);
    }

    /** Pie chart (block distribution): realtime, refreshed by timer */
    private void updateBlockPie() {
        if (chartViewBlock == null) return;
        F2fsHelper.get().getStatsAsync(rt -> {
            if (chartViewBlock == null || isFinishing()) return;
            int used = Math.max(rt.usedSegments, 0);
            int dirty = Math.max(rt.dirtySegments, 0);
            int prefree = Math.max(rt.prefreeSegments, 0);
            int free = Math.max(rt.freeSegments, 1);

            if (rt.totalSegments > 0) {
                chartViewBlock.setPieData(
                    new String[]{"\u6709\u6548\u6bb5", "\u810f\u6bb5", "\u5f85\u91ca\u653e", "\u7a7a\u95f2\u6bb5"},
                    new float[]{
                        Math.max(used, 0.5f),
                        Math.max(dirty, 0.5f),
                        Math.max(prefree, 0.5f),
                        Math.max(free, 0.5f)
                    }
                );
            } else if (gcBlockGrid != null) {
                chartViewBlock.setPieData(
                    new String[]{"\u6709\u6548\u6bb5", "\u810f\u6bb5", "\u5f85\u91ca\u653e", "\u7a7a\u95f2\u6bb5"},
                    new float[]{
                        Math.max(gcBlockGrid.getCleanCount(), 0.5f),
                        Math.max(gcBlockGrid.getDirtyCount(), 0.5f),
                        Math.max(gcBlockGrid.getPrefreeCount(), 0.5f),
                        Math.max(gcBlockGrid.getFreeCount(), 0.5f)
                    }
                );
            } else {
                chartViewBlock.setPieData(
                    new String[]{"\u6709\u6548\u6bb5", "\u810f\u6bb5", "\u5f85\u91ca\u653e", "\u7a7a\u95f2\u6bb5"},
                    new float[]{0.5f, 0.5f, 0.5f, 0.5f}
                );
            }
        });
    }

    /** Horizontal bar chart: dirty/prefree/free realtime (stacked) + write rate suffix */
    private void updateHBar() {
        if (chartViewHBar == null) return;
        F2fsHelper.get().getStatsAsync(rt -> {
            if (chartViewHBar == null || isFinishing()) return;
            float dirty = Math.max(rt.dirtySegments, 0);
            float prefree = Math.max(rt.prefreeSegments, 0);
            float free = Math.max(rt.freeSegments, 0);
            float valid = Math.max(rt.usedSegments, 0);
            chartViewHBar.setHBarData(
                new float[]{dirty, prefree, free, valid},
                new String[]{"Dirty", "Prefree", "Free", "Valid"},
                0 // 0 means stacked mode (total as denominator)
            );
            // Use pre-computed write rate from monitor callback
            String rateStr = "--";
            if (mCurrentWriteRateMBps >= 0.001) {
                rateStr = String.format(Locale.US, "%.2f MB/s", mCurrentWriteRateMBps);
            }
            chartViewHBar.setHBarSuffix(rateStr);
        });
    }

    // ==================== SharedPreferences persistence ====================
    private void saveHistoryToPrefs() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        SharedPreferences.Editor ed = prefs.edit();
        StringBuilder sb = new StringBuilder();
        int n = historyDurations.size();
        // Defensive: ensure all lists are the same length before serializing
        n = Math.min(n, historySuccess.size());
        n = Math.min(n, historyTrimBytes.size());
        n = Math.min(n, historySyncMs.size());
        n = Math.min(n, historyGcMs.size());
        n = Math.min(n, historyTrimMs.size());
        n = Math.min(n, historyDirtySegs.size());
        for (int i = 0; i < n; i++) {
            sb.append(historyDurations.get(i)).append(",")
              .append(historySuccess.get(i) ? "1" : "0").append(",")
              .append(historyTrimBytes.get(i)).append(",")
              .append(historySyncMs.get(i)).append(",")
              .append(historyGcMs.get(i)).append(",")
              .append(historyTrimMs.get(i)).append(",")
              .append(historyDirtySegs.get(i)).append(";");
        }
        ed.putString(KEY_HISTORY, sb.toString());
        // Write history
        while (historyUfsWrite.size() > MAX_WRITE_HISTORY) {
            historyUfsWrite.remove(0);
            historyWriteDates.remove(0);
        }
        StringBuilder wsb = new StringBuilder();
        StringBuilder dsb = new StringBuilder();
        int wn = historyUfsWrite.size();
        for (int i = 0; i < wn; i++) {
            wsb.append(historyUfsWrite.get(i)).append(",");
            dsb.append(historyWriteDates.get(i)).append(",");
        }
        ed.putString(KEY_WRITE_HISTORY, wsb.toString());
        ed.putString(KEY_WRITE_HISTORY_DATES, dsb.toString());
        ed.apply();
    }

    private void loadHistoryFromPrefs() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String data = prefs.getString(KEY_HISTORY, "");
        if (!data.isEmpty()) {
            historyDurations.clear(); historySuccess.clear(); historyTrimBytes.clear();
            historySyncMs.clear(); historyGcMs.clear(); historyTrimMs.clear(); historyDirtySegs.clear();
            for (String entry : data.split(";")) {
                if (entry.isEmpty()) continue;
                String[] parts = entry.split(",");
                if (parts.length < 7) continue;
                try {
                    historyDurations.add(Long.parseLong(parts[0]));
                    historySuccess.add("1".equals(parts[1]));
                    historyTrimBytes.add(Long.parseLong(parts[2]));
                    historySyncMs.add(Long.parseLong(parts[3]));
                    historyGcMs.add(Long.parseLong(parts[4]));
                    historyTrimMs.add(Long.parseLong(parts[5]));
                    historyDirtySegs.add(Integer.parseInt(parts[6]));
                } catch (NumberFormatException ignored) {}
            }
            // Defensive trim in case prefs were corrupted or tampered with
            while (historyDurations.size() > MAX_HISTORY) {
                historyDurations.remove(0); historySuccess.remove(0);
                historyTrimBytes.remove(0); historySyncMs.remove(0);
                historyGcMs.remove(0); historyTrimMs.remove(0);
                historyDirtySegs.remove(0);
            }
        }
        // Load write history
        historyUfsWrite.clear();
        historyWriteDates.clear();
        String wh = prefs.getString(KEY_WRITE_HISTORY, "");
        String whd = prefs.getString(KEY_WRITE_HISTORY_DATES, "");
        if (!wh.isEmpty()) {
            String[] wparts = wh.split(",");
            String[] dparts = whd.split(",");
            for (int i = 0; i < wparts.length && i < MAX_WRITE_HISTORY; i++) {
                if (wparts[i].isEmpty()) continue;
                try {
                    historyUfsWrite.add(Long.parseLong(wparts[i]));
                    historyWriteDates.add(i < dparts.length ? dparts[i] : "");
                } catch (NumberFormatException ignored) {}
            }
        }
        // Clean up legacy keys to prevent storage bloat across upgrades
        SharedPreferences.Editor ed = prefs.edit();
        ed.remove("history");
        ed.remove("history_v2");
        ed.remove("history_v3");
        ed.remove("history_v4");
        ed.remove("history_v5");
        ed.remove("write_history");
        ed.remove("write_history_dates");
        ed.apply();
    }

    // ==================== Stat cards ====================
    // Reusable stat card views to avoid repeated inflate
    private TextView[] statValueViews = new TextView[9];
    private TextView[] statLabelViews = new TextView[9];
    private boolean statCardsInflated = false;

    private void ensureStatCards() {
        if (statCardsInflated) return;
        gridStats.removeAllViews();
        gridStats.setRowCount(3);
        for (int i = 0; i < 9; i++) {
            View card = getLayoutInflater().inflate(R.layout.stat_item, gridStats, false);
            statValueViews[i] = card.findViewById(R.id.tv_stat_value);
            statLabelViews[i] = card.findViewById(R.id.tv_stat_label);
            gridStats.addView(card);
        }
        statCardsInflated = true;
    }

    private void fillStatsGrid() {
        if (gridStats == null) return;
        ensureStatCards();

        F2fsHelper.get().getStatsAsync(rt -> runOnUiThread(() -> {
            if (gridStats == null || isFinishing()) return;
            // 1. Utilization
            statValueViews[0].setText(rt.utilizationPct > 0 ? String.format(Locale.US, "%.2f%%", rt.utilizationPct) : "--");
            statLabelViews[0].setText(getString(R.string.stat_cycles));
            // 2. Dirty seg
            if (rt.totalSegments > 0) {
                float dirtyPct = rt.dirtySegments * 100f / rt.totalSegments;
                statValueViews[1].setText(String.format(Locale.US, "%.2f%%", dirtyPct));
            } else {
                statValueViews[1].setText(rt.dirtySegments > 0 ? String.format(Locale.US, "%.2f%%", rt.dirtySegPct) : "--");
            }
            statLabelViews[1].setText(getString(R.string.stat_dirty_pct));
            // 3. Free segments
            statValueViews[2].setText(String.valueOf(rt.freeSegments));
            statLabelViews[2].setText("\u7a7a\u95f2\u6bb5");
            // 4. Monitor duration
            String uptimeStr;
            if (monitorStartTimeMs > 0) {
                uptimeStr = formatUptime(System.currentTimeMillis() - monitorStartTimeMs);
            } else {
                uptimeStr = "--";
            }
            statValueViews[3].setText(uptimeStr);
            statLabelViews[3].setText(getString(R.string.stat_uptime));
            // 5. Memory (swapped with original #7)
            statValueViews[4].setText(rt.memoryKb > 0 ? (rt.memoryKb / 1024) + " MB" : "--");
            statLabelViews[4].setText("\u5185\u5b58\u5360\u7528");
            // 6. IPU
            statValueViews[5].setText(rt.ipuCount > 0 ? String.valueOf(rt.ipuCount) : "0");
            statLabelViews[5].setText("IPU \u539f\u5730\u66f4\u65b0");
            // 7. Cumulative write (swapped with original #5)
            statValueViews[6].setText(formatBytes(rt.ufsWriteBytes));
            statLabelViews[6].setText(getString(R.string.stat_write_mb));
            // 8. Log write
            statValueViews[7].setText((rt.lfsBlocks > 0 || rt.lfsSegments > 0)
                ? rt.lfsBlocks + "/" + rt.lfsSegments : "--");
            statLabelViews[7].setText("\u65e5\u5fd7\u5199\u5165");
            // 9. SSR
            statValueViews[8].setText(rt.ssrBlocks + "/" + rt.ssrSegments);
            statLabelViews[8].setText("SSR \u540c\u6b65\u56de\u6536");
        }));
    }

    // ==================== Animation ====================
    private void showToast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private void animateClick(View v) {
        ScaleAnimation s = new ScaleAnimation(1f, 0.95f, 1f, 0.95f,
                Animation.RELATIVE_TO_SELF, 0.5f, Animation.RELATIVE_TO_SELF, 0.5f);
        s.setDuration(120);
        s.setRepeatMode(Animation.REVERSE);
        s.setRepeatCount(1);
        v.startAnimation(s);
    }

    private void animateView(View v) {
        AlphaAnimation a = new AlphaAnimation(0f, 1f);
        a.setDuration(350);
        v.startAnimation(a);
    }

    private void animateProgress(ProgressBar pb, int from, int to, long dur) {
        if (mProgressAnimator != null) mProgressAnimator.cancel();
        mProgressAnimator = ObjectAnimator.ofInt(pb, "progress", from, to);
        mProgressAnimator.setDuration(dur);
        mProgressAnimator.setInterpolator(new DecelerateInterpolator());
        mProgressAnimator.start();
    }

    private void animateStatsIn() {
        if (gridStats == null) return;
        for (int i = 0; i < gridStats.getChildCount(); i++) {
            View child = gridStats.getChildAt(i);
            child.setAlpha(0f);
            child.animate().alpha(1f).setStartDelay(i * 80).setDuration(350).start();
        }
    }

    private String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024*1024) return (bytes/1024) + " KB";
        if (bytes < 1024L*1024*1024) return String.format(Locale.US,"%.1f MB", bytes/(1024.0*1024));
        return String.format(Locale.US,"%.1f GB", bytes/(1024.0*1024*1024));
    }

    private String formatTime(long ms) {
        if (ms < 1000) return ms + "ms";
        long s = ms / 1000;
        if (s < 60) return s + "s";
        long m = s / 60;
        s = s % 60;
        return m + "m" + s + "s";
    }

    private String formatUptime(long ms) {
        if (ms <= 0) return "--";
        long s = ms / 1000;
        if (s < 60) return s + "s";
        long m = s / 60; s = s % 60;
        if (m < 60) return m + "m" + s + "s";
        long h = m / 60; m = m % 60;
        if (h < 24) return h + "h" + m + "m";
        long d = h / 24; h = h % 24;
        return d + "d" + h + "h";
    }

    /**
     * Calculate segment-level TRIM coverage:
     * trimSegments = freeSegments / 512
     * invalidSegments = totalSegments * (1 - utilizationPct/100)
     * coverage = (trimSegments / invalidSegments) * 100%
     */
    private float calcTrimCoveragePct(F2fsHelper.F2fsStats st) {
        long trimSegments = st.freeSegments / 512L;
        if (st.totalSegments <= 0 || st.utilizationPct <= 0f) return 0f;
        long invalidSegments = (long) (st.totalSegments * (1f - st.utilizationPct / 100f));
        if (invalidSegments <= 0) return 0f;
        float pct = (trimSegments / (float) invalidSegments) * 100f;
        if (pct < 0f) pct = 0f;
        if (pct > 100f) pct = 100f;
        return pct;
    }

    // ==================== GC Report ====================
    /** Pad label to target visual width (Chinese chars count as 2). */
    private String alignLabel(String label, int targetWidth) {
        int w = 0;
        for (char c : label.toCharArray()) {
            w += (c >= '\u4e00' && c <= '\u9fff') ? 2 : 1;
        }
        int pad = targetWidth - w;
        if (pad < 0) pad = 0;
        StringBuilder sb = new StringBuilder(label);
        for (int i = 0; i < pad; i++) sb.append(' ');
        return sb.toString();
    }

    private void showGcReport() {
        if (layoutGcReport == null || tvGcReportContent == null) return;
        StringBuilder sb = new StringBuilder();

        // ---- Duration stats ----
        sb.append("--- ").append("\u8017\u65f6\u7edf\u8ba1").append(" ---\n");
        sb.append(alignLabel("\u540c\u6b65", 8)).append("  ").append(formatTime(currentSyncMs)).append("\n");
        sb.append(alignLabel("GC", 8)).append("  ").append(formatTime(currentGcMs)).append("\n");
        sb.append(alignLabel("Trim", 8)).append("  ").append(formatTime(currentTrimMs)).append("\n");
        sb.append(alignLabel("\u603b\u8017\u65f6", 8)).append("  ").append(formatTime(currentSyncMs + currentGcMs + currentTrimMs)).append("\n");
        sb.append(alignLabel("\u72b6\u6001", 8)).append("  ").append(currentSuccess ? "\u6210\u529f" : "\u5931\u8d25").append("\n");

        // ---- Segment stats ----
        F2fsHelper.F2fsStats st = mGcReportStats;
        if (st != null && st.totalSegments > 0) {
            sb.append("\n--- ").append("\u6bb5\u72b6\u6001").append(" ---\n");
            sb.append(alignLabel("\u810f\u6bb5", 8)).append("  ").append(st.dirtySegments).append("\n");
            sb.append(alignLabel("\u9884\u91ca\u653e", 8)).append("  ").append(st.prefreeSegments).append("\n");
            sb.append(alignLabel("\u7a7a\u95f2\u6bb5", 8)).append("  ").append(st.freeSegments).append("\n");
            sb.append(alignLabel("\u6709\u6548\u6bb5", 8)).append("  ").append(st.usedSegments).append("\n");
            sb.append(alignLabel("\u603b\u6bb5\u6570", 8)).append("  ").append(st.totalSegments).append("\n");
        } else if (gcBlockGrid != null) {
            sb.append("\n--- ").append("\u6bb5\u72b6\u6001\uff08\u53ef\u89c6\u5316\u6620\u5c04\uff09").append(" ---\n");
            sb.append(alignLabel("\u810f\u6bb5", 8)).append("  ").append(gcBlockGrid.getDirtyCount()).append("\n");
            sb.append(alignLabel("\u9884\u91ca\u653e", 8)).append("  ").append(gcBlockGrid.getPrefreeCount()).append("\n");
            sb.append(alignLabel("\u7a7a\u95f2", 8)).append("  ").append(gcBlockGrid.getFreeCount()).append("\n");
            sb.append(alignLabel("\u6709\u6548", 8)).append("  ").append(gcBlockGrid.getCleanCount()).append("\n");
        }
        tvGcReportContent.setText(sb.toString());
        layoutGcReport.setVisibility(View.VISIBLE);
    }

    // ==================== Score Calculation ====================
    /**
     * Calculate F2FS health score (0-100).
     * v12.0: Full-coverage 15-indicator scoring per user specification.
     * Core Dirty 35% + Key Health 38% + Weakened 5% + Supplementary 22% = 100%
     */
    private int calculateScore(F2fsHelper.F2fsStats stats) {
        if (stats == null) return 0;
        if (!isF2fs && !BuildConfig.IS_DEMO) return 0;

        float score = 0f;

        // ---- 1. Dirty segment ratio (22%) ----
        float dirtyRatio = 0f;
        if (stats.totalSegments > 0) {
            dirtyRatio = stats.dirtySegments * 100f / stats.totalSegments;
        } else if (stats.dirtySegPct > 0) {
            dirtyRatio = stats.dirtySegPct;
        }
        float dirtyRatioScore = Math.max(0f, 100f - (dirtyRatio / 5f) * 100f);
        score += dirtyRatioScore * 0.22f;

        // ---- 2. Dirty/Free ratio (13%) ----
        float dirtyFreeRatio = 0f;
        if (stats.freeSegments > 0) {
            dirtyFreeRatio = (float) stats.dirtySegments / stats.freeSegments;
        } else {
            dirtyFreeRatio = 999f;
        }
        float dirtyFreeScore = Math.max(0f, 100f - (dirtyFreeRatio / 0.2f) * 100f);
        score += dirtyFreeScore * 0.13f;

        // ---- 3. Avg fragmentation (12%) ----
        int avgVb = stats.avgVblocks;
        if (avgVb <= 0) avgVb = 0;
        float avgFragScore = Math.max(0f, 100f - (avgVb / 200f) * 100f);
        score += avgFragScore * 0.12f;

        // ---- 4. Cache hit ratio (8%) ----
        float hitScore = Math.min(100f, (stats.hitRatio / 50f) * 100f);
        score += hitScore * 0.08f;

        // ---- 5. Free segment ratio (7%) ----
        float freeRatio = 0f;
        if (stats.totalSegments > 0) {
            freeRatio = (float) stats.freeSegments / stats.totalSegments;
        }
        float freeScore = Math.min(100f, (freeRatio / 0.65f) * 100f);
        score += freeScore * 0.07f;

        // ---- 6. F2FS memory usage (6%) ----
        float memMb = stats.memoryKb > 0 ? stats.memoryKb / 1024f : 0f;
        float memScore;
        if (memMb <= 150f) {
            memScore = 100f;
        } else if (memMb >= 350f) {
            memScore = 0f;
        } else {
            memScore = 100f * (350f - memMb) / 200f;
        }
        score += memScore * 0.06f;

        // ---- 7. GC/CP health (3%) ----
        float gcSuccessScore = 50f; // assumed 100% success
        float cpErrorScore = 25f;   // unknown default
        if (stats.cpStatus != null && !stats.cpStatus.isEmpty()) {
            cpErrorScore = stats.cpStatus.equalsIgnoreCase("good") ? 50f : 0f;
        }
        float gcCpScore = (gcSuccessScore + cpErrorScore) / 2f;
        score += gcCpScore * 0.03f;

        // ---- 8. Hot data distribution (2%) ----
        long totalBlocks = stats.hotBlocks + stats.warmBlocks + stats.coldBlocks;
        float hotRate = 0f;
        if (totalBlocks > 0) {
            hotRate = stats.hotBlocks * 100f / totalBlocks;
        }
        float hotDistScore = Math.max(0f, 100f - (hotRate / 3f) * 100f);
        score += hotDistScore * 0.02f;

        // ---- 9. BDF fragmentation (3%) ----
        int bdf = Math.max(0, stats.bdf);
        float bdfScore = Math.max(0f, 100f - (bdf / 100f) * 100f);
        score += bdfScore * 0.03f;

        // ---- 10. Utilization (2%) ----
        float util = stats.utilizationPct;
        if (util <= 0f && stats.totalSegments > 0) {
            util = stats.usedSegments * 100f / stats.totalSegments;
        }
        float utilScore = Math.max(0f, 100f - Math.abs(util - 50f) * 2f);
        score += utilScore * 0.02f;

        // ---- 11. Log write efficiency (6%) ----
        float lfsRatio = 0f;
        if (stats.lfsSegments > 0) {
            lfsRatio = (float) stats.lfsBlocks / stats.lfsSegments;
        } else if (stats.lfsBlocks > 0) {
            lfsRatio = stats.lfsBlocks;
        }
        float logScore;
        if (lfsRatio <= 1024f) {
            logScore = 100f;
        } else if (lfsRatio >= 2048f) {
            logScore = 0f;
        } else {
            logScore = 100f * (2048f - lfsRatio) / (2048f - 1024f);
        }
        score += logScore * 0.06f;

        // ---- 12. LFS sync recovery efficiency (5%) ----
        float ssrRatio = 0f;
        if (stats.ssrSegments > 0) {
            ssrRatio = (float) stats.ssrBlocks / stats.ssrSegments;
        } else if (stats.ssrBlocks > 0) {
            ssrRatio = stats.ssrBlocks;
        }
        float lfsSyncScore;
        if (ssrRatio >= 100f) {
            lfsSyncScore = 100f;
        } else if (ssrRatio <= 50f) {
            lfsSyncScore = 0f;
        } else {
            lfsSyncScore = (ssrRatio - 50f) / (100f - 50f) * 100f;
        }
        score += lfsSyncScore * 0.05f;

        // ---- 13. IPU (4%) ----
        long ipu = stats.ipuCount;
        float ipuScore;
        if (ipu >= 50000L) {
            ipuScore = 100f;
        } else if (ipu <= 10000L) {
            ipuScore = 0f;
        } else {
            ipuScore = (float)(ipu - 10000L) / (50000L - 10000L) * 100f;
        }
        score += ipuScore * 0.04f;

        // ---- 14. PreFree segments (3%) ----
        float prefreeScore = stats.prefreeSegments > 0 ? 100f : 0f;
        score += prefreeScore * 0.03f;

        // ---- 15. Valid blocks (4%) ----
        long val = stats.validBlocks;
        float valScore;
        if (val >= 5000000L) {
            valScore = 100f;
        } else if (val <= 1000000L) {
            valScore = 0f;
        } else {
            valScore = (float)(val - 1000000L) / (5000000L - 1000000L) * 100f;
        }
        score += valScore * 0.04f;

        return Math.max(0, Math.min(100, (int) score));
    }

    private String scoreToGrade(int score) {
        if (score >= 90) return getString(R.string.score_excellent);
        if (score >= 75) return getString(R.string.score_good);
        if (score >= 60) return getString(R.string.score_fair);
        if (score >= 40) return getString(R.string.score_poor);
        return getString(R.string.score_critical);
    }

    private int scoreToColor(int score) {
        if (score >= 90) return Color.parseColor("#FF238636"); // green
        if (score >= 75) return Color.parseColor("#FF7EE787"); // light green
        if (score >= 60) return Color.parseColor("#FFFFA657"); // orange
        if (score >= 40) return Color.parseColor("#FFF85149"); // red
        return Color.parseColor("#FFDA3633"); // dark red
    }

    private void updateScoreDisplay(F2fsHelper.F2fsStats stats) {
        if (tvScoreValue == null) return;
        int score = calculateScore(stats);
        tvScoreValue.setText(String.valueOf(score));
        String grade = scoreToGrade(score);
        tvScoreGrade.setText(grade);
        tvScoreGrade.setTextColor(scoreToColor(score));

        // Record score history
        long now = System.currentTimeMillis();
        scoreHistory.add(score);
        scoreTimestamps.add(now);
        // Hard cap to prevent unbounded growth
        while (scoreHistory.size() > SCORE_HISTORY_SIZE) {
            scoreHistory.remove(0);
            scoreTimestamps.remove(0);
        }
        // Trim old entries beyond 15 minutes
        while (scoreTimestamps.size() > 0 && (now - scoreTimestamps.get(0)) > 15 * 60 * 1000L) {
            scoreHistory.remove(0);
            scoreTimestamps.remove(0);
        }

        // Update history labels
        tvScore1m.setText("1\u5206\u524d " + findScoreAtMinutesAgo(1));
        tvScore5m.setText("5\u5206\u524d " + findScoreAtMinutesAgo(5));
        tvScore15m.setText("15\u5206\u524d " + findScoreAtMinutesAgo(15));
    }

    private String findScoreAtMinutesAgo(int minutes) {
        long target = System.currentTimeMillis() - minutes * 60 * 1000L;
        int bestScore = -1;
        long bestDelta = Long.MAX_VALUE;
        for (int i = 0; i < scoreTimestamps.size(); i++) {
            long delta = Math.abs(scoreTimestamps.get(i) - target);
            if (delta < bestDelta) {
                bestDelta = delta;
                bestScore = scoreHistory.get(i);
            }
        }
        if (bestScore < 0) return getString(R.string.score_history_none);
        return String.valueOf(bestScore);
    }

    // ==================== Array helpers ====================
    private long[] toLongArray(List<Long> list) {
        if (list == null) return new long[0];
        long[] arr = new long[list.size()];
        for (int i = 0; i < list.size(); i++) arr[i] = list.get(i);
        return arr;
    }

    private boolean[] toBoolArray(List<Boolean> list) {
        if (list == null) return new boolean[0];
        boolean[] arr = new boolean[list.size()];
        for (int i = 0; i < list.size(); i++) arr[i] = list.get(i);
        return arr;
    }

    private int[] toIntArray(List<Integer> list) {
        if (list == null) return new int[0];
        int[] arr = new int[list.size()];
        for (int i = 0; i < list.size(); i++) arr[i] = list.get(i);
        return arr;
    }

    private List<Long> fromLongArray(long[] arr) {
        List<Long> list = new ArrayList<>();
        if (arr != null) for (long v : arr) list.add(v);
        return list;
    }

    private List<Boolean> fromBoolArray(boolean[] arr) {
        List<Boolean> list = new ArrayList<>();
        if (arr != null) for (boolean v : arr) list.add(v);
        return list;
    }

    private List<Integer> fromIntArray(int[] arr) {
        List<Integer> list = new ArrayList<>();
        if (arr != null) for (int v : arr) list.add(v);
        return list;
    }
}
