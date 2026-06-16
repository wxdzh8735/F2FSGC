package com.example.f2fsgc;

import android.content.Context;
import android.graphics.*;
import android.util.AttributeSet;
import android.view.View;
import java.util.Locale;

/**
 * F2FSGC v8.0 - ChartView
 * LINE: dirty-seg history trend. Y-axis: 100 (top) -> 0 (bottom), dynamic max.
 * PIE:  block distribution, pie on LEFT half, legend on RIGHT half with values.
 * BAR:  UFS write history, unit=GB, max scale=150GB.
 */
public class ChartView extends View {

    public static final int CHART_LINE = 0;
    public static final int CHART_PIE  = 1;
    public static final int CHART_BAR  = 2;
    public static final int CHART_HBAR = 3;

    private int chartType = CHART_LINE;

    private static final int BG_COLOR     = 0xFF161B22;
    private static final int GRID_COLOR   = 0xFF21262D;
    private static final int TEXT_DIM     = 0xFF6E7681;
    private static final int TEXT_MID     = 0xFF8B949E;
    private static final int TEXT_BRIGHT  = 0xFFE6EDF3;

    private static final int[] PALETTE = {
        0xFF58A6FF, 0xFFF85149, 0xFFFFA657, 0xFF238636,
        0xFFA371F7, 0xFFDB61A2, 0xFF66D9E8, 0xFFD29922,
    };

    // Pre-allocated paints
    private Paint paintLine;
    private Paint paintGrid;
    private Paint paintFill;
    private Paint paintText;
    private Paint paintLabel;
    private Paint[] paintPie;
    private Paint paintEmpty;
    private Paint paintDash;
    private Paint paintDot;
    private Paint paintBarFill;
    private Paint paintHole;
    private Paint paintBorder;

    // Reusable paints for chart elements (avoid allocation in onDraw)
    private Paint paintGridLabel;   // axis labels on line/bar charts
    private Paint paintValueLabel;  // data value labels
    private Paint paintXLabel;      // x-axis labels
    private Paint paintLegendName;  // pie legend name
    private Paint paintLegendVal;   // pie legend value
    private Paint paintBarLabel;    // bar value label

    // Pre-allocated paths
    private Path fillPath;
    private Path linePath;
    private RectF arcRect;
    private RectF barRect;
    private RectF borderRect;
    private RectF emptyRect;
    private RectF legendRect;

    // Line chart data
    private float[] lineValues;
    private int lineCount = 0;
    private String[] lineLabels;

    // Pie chart data
    private float[] pieValues;
    private String[] pieLabels;

    // Bar chart data
    private float[] barValues;
    private String[] barLabels;

    // HBar chart data
    private float[] hbarValues;
    private String[] hbarLabels;
    private float hbarMax = -1;
    private String hbarSuffix = ""; // text displayed after the bar (e.g. write rate)

    // Layout cache
    private float density = 1f;
    private int padding = 40;

    public ChartView(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = getResources().getDisplayMetrics().density;
        padding = (int)(40 * density);
        initPaints();
        initPaths();
    }

    private void initPaints() {
        paintLine = new Paint(Paint.ANTI_ALIAS_FLAG);
        paintLine.setStyle(Paint.Style.STROKE);
        paintLine.setStrokeWidth(3 * density);
        paintLine.setColor(PALETTE[0]);
        paintLine.setStrokeCap(Paint.Cap.ROUND);
        paintLine.setStrokeJoin(Paint.Join.ROUND);

        paintGrid = new Paint(Paint.ANTI_ALIAS_FLAG);
        paintGrid.setColor(GRID_COLOR);
        paintGrid.setStrokeWidth(1);

        paintFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        paintFill.setColor(0x3058A6FF);
        paintFill.setStyle(Paint.Style.FILL);

        paintText = new Paint(Paint.ANTI_ALIAS_FLAG);
        paintText.setColor(TEXT_BRIGHT);
        paintText.setTextSize(22 * density);
        paintText.setTextAlign(Paint.Align.CENTER);

        paintLabel = new Paint(Paint.ANTI_ALIAS_FLAG);
        paintLabel.setColor(TEXT_MID);
        paintLabel.setTextSize(16 * density);
        paintLabel.setTextAlign(Paint.Align.CENTER);

        paintPie = new Paint[PALETTE.length];
        for (int i = 0; i < PALETTE.length; i++) {
            paintPie[i] = new Paint(Paint.ANTI_ALIAS_FLAG);
            paintPie[i].setStyle(Paint.Style.FILL);
            paintPie[i].setColor(PALETTE[i]);
        }

        paintEmpty = new Paint(Paint.ANTI_ALIAS_FLAG);
        paintEmpty.setColor(TEXT_DIM);
        paintEmpty.setTextSize(20 * density);
        paintEmpty.setTypeface(Typeface.MONOSPACE);
        paintEmpty.setTextAlign(Paint.Align.CENTER);

        paintDash = new Paint(Paint.ANTI_ALIAS_FLAG);
        paintDash.setColor(0x30FFFFFF);
        paintDash.setStyle(Paint.Style.STROKE);
        paintDash.setStrokeWidth(1);
        paintDash.setPathEffect(new DashPathEffect(new float[]{8 * density, 4 * density}, 0));

        paintDot = new Paint(Paint.ANTI_ALIAS_FLAG);
        paintDot.setColor(TEXT_BRIGHT);
        paintDot.setStyle(Paint.Style.FILL);

        paintBarFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        paintBarFill.setStyle(Paint.Style.FILL);

        paintHole = new Paint(Paint.ANTI_ALIAS_FLAG);
        paintHole.setColor(BG_COLOR);

        paintBorder = new Paint(Paint.ANTI_ALIAS_FLAG);
        paintBorder.setStyle(Paint.Style.FILL);

        // Reusable paints for chart labels (no allocation in onDraw)
        paintGridLabel = new Paint(Paint.ANTI_ALIAS_FLAG);
        paintGridLabel.setColor(TEXT_DIM);
        paintGridLabel.setTextSize(11 * density);
        paintGridLabel.setTextAlign(Paint.Align.RIGHT);

        paintValueLabel = new Paint(Paint.ANTI_ALIAS_FLAG);
        paintValueLabel.setColor(PALETTE[0]);
        paintValueLabel.setTextSize(10 * density);
        paintValueLabel.setTextAlign(Paint.Align.CENTER);

        paintXLabel = new Paint(Paint.ANTI_ALIAS_FLAG);
        paintXLabel.setColor(TEXT_MID);
        paintXLabel.setTextSize(10 * density);
        paintXLabel.setTextAlign(Paint.Align.CENTER);

        paintLegendName = new Paint(Paint.ANTI_ALIAS_FLAG);
        paintLegendName.setTextSize(13 * density);
        paintLegendName.setTextAlign(Paint.Align.LEFT);

        paintLegendVal = new Paint(Paint.ANTI_ALIAS_FLAG);
        paintLegendVal.setTextSize(11 * density);
        paintLegendVal.setTextAlign(Paint.Align.LEFT);

        paintBarLabel = new Paint(Paint.ANTI_ALIAS_FLAG);
        paintBarLabel.setTextSize(10 * density);
        paintBarLabel.setTextAlign(Paint.Align.CENTER);
    }

    private void initPaths() {
        fillPath = new Path();
        linePath = new Path();
        arcRect = new RectF();
        barRect = new RectF();
        borderRect = new RectF();
        emptyRect = new RectF();
        legendRect = new RectF();
    }

    public void setLineData(float[] values, String[] labels) {
        this.lineValues = values;
        this.lineLabels = labels;
        this.lineCount = values == null ? 0 : values.length;
        this.chartType = CHART_LINE;
        invalidate();
    }

    public void setPieData(String[] labels, float[] values) {
        this.pieLabels = labels;
        this.pieValues = values;
        this.chartType = CHART_PIE;
        invalidate();
    }

    public void setBarData(float[] values, String[] labels) {
        this.barValues = values;
        this.barLabels = labels;
        this.chartType = CHART_BAR;
        invalidate();
    }

    public void setHBarData(float[] values, String[] labels, float maxVal) {
        this.hbarValues = values;
        this.hbarLabels = labels;
        this.hbarMax = maxVal;
        this.chartType = CHART_HBAR;
        invalidate();
    }

    public void setHBarSuffix(String suffix) {
        this.hbarSuffix = (suffix != null) ? suffix : "";
        invalidate();
    }

    public void setChartType(int type) {
        this.chartType = type;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (getWidth() == 0 || getHeight() == 0) return;
        switch (chartType) {
            case CHART_LINE: drawLineChart(canvas); break;
            case CHART_PIE:  drawPieChart(canvas);  break;
            case CHART_BAR:  drawBarChart(canvas);   break;
            case CHART_HBAR: drawHBarChart(canvas);  break;
            default:         drawEmpty(canvas, "NO DATA"); break;
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        lineValues = null;
        lineLabels = null;
        pieValues = null;
        pieLabels = null;
        barValues = null;
        barLabels = null;
        hbarValues = null;
        hbarLabels = null;
    }

    // ==================== LINE Chart ====================
    // Y-axis: top=maxVal (or 100%), bottom=0. Dynamic max scale from data.
    // Cached layout metrics for line chart
    private int cachedLineW = -1, cachedLineH = -1;
    private int cachedLineChartX, cachedLineChartW, cachedLineChartH, cachedLineChartTop;
    private float cachedLineMaxVal = -1;
    private String[] cachedLineGridLabels = new String[5];

    private void drawLineChart(Canvas canvas) {
        if (lineValues == null || lineCount == 0) { drawEmpty(canvas, "NO HISTORY"); return; }
        int w = getWidth(), h = getHeight();

        // Cache layout metrics if size unchanged
        if (w != cachedLineW || h != cachedLineH) {
            cachedLineW = w; cachedLineH = h;
            int labelWidth = (int)(42 * density);
            cachedLineChartX = padding + labelWidth;
            cachedLineChartW = w - cachedLineChartX - (int)(8 * density);
            cachedLineChartH = h - padding - (int)(30 * density) - (int)(20 * density);
            cachedLineChartTop = (int)(20 * density);
        }
        int chartX = cachedLineChartX;
        int chartW = cachedLineChartW;
        int chartH = cachedLineChartH;
        int chartTop = cachedLineChartTop;

        // Compute dynamic max (round up to nice number)
        float dataMax = 0;
        for (float v : lineValues) if (v > dataMax) dataMax = v;
        float maxVal = computeNiceMax(dataMax);
        if (maxVal <= 0) maxVal = 100;

        // Cache grid labels if max changed
        if (maxVal != cachedLineMaxVal) {
            cachedLineMaxVal = maxVal;
            for (int i = 0; i <= 4; i++) {
                cachedLineGridLabels[i] = formatAxisLabel(maxVal * (1f - (float)i / 4f), maxVal);
            }
        }

        // Draw grid lines (5 divisions)
        Paint.Align oldAlign = paintGridLabel.getTextAlign();
        paintGridLabel.setTextAlign(Paint.Align.LEFT);
        for (int i = 0; i <= 4; i++) {
            int y = chartTop + (chartH * i / 4);
            canvas.drawLine(chartX, y, chartX + chartW, y, paintGrid);
            canvas.drawText(cachedLineGridLabels[i], 4 * density, y + 4 * density, paintGridLabel);
        }
        paintGridLabel.setTextAlign(oldAlign);

        // Fill area + Line + Data points (single pass)
        fillPath.reset();
        linePath.reset();
        float stepX = lineCount > 1 ? (float)chartW / (lineCount - 1) : chartW;
        float baseY = chartTop + chartH;
        fillPath.moveTo(chartX, baseY);
        for (int i = 0; i < lineCount; i++) {
            float x = chartX + i * stepX;
            float ratio = maxVal > 0 ? lineValues[i] / maxVal : 0;
            float y = chartTop + chartH - (chartH * ratio);
            fillPath.lineTo(x, y);
            if (i == 0) linePath.moveTo(x, y); else linePath.lineTo(x, y);
        }
        fillPath.lineTo(chartX + (lineCount - 1) * stepX, baseY);
        fillPath.close();
        canvas.drawPath(fillPath, paintFill);
        canvas.drawPath(linePath, paintLine);

        // Data points + value labels
        for (int i = 0; i < lineCount; i++) {
            float x = chartX + i * stepX;
            float ratio = maxVal > 0 ? lineValues[i] / maxVal : 0;
            float y = chartTop + chartH - (chartH * ratio);
            canvas.drawCircle(x, y, 4 * density, paintDot);
            // value label above dot
            canvas.drawText(formatAxisLabel(lineValues[i], maxVal), x, y - 6 * density, paintValueLabel);
        }

        // X axis labels (ensure last data point is always shown)
        int maxShow = Math.min(lineCount, 10);
        int step = lineCount > 10 ? lineCount / maxShow : 1;
        for (int i = 0; i < lineCount; i += step) {
            String label = (lineLabels != null && i < lineLabels.length) ? lineLabels[i] : ("#" + (i + 1));
            canvas.drawText(label, chartX + i * stepX, h - padding + 14 * density, paintXLabel);
        }
        // Always draw the last label if not already drawn
        int lastIdx = lineCount - 1;
        if (step > 1 && lastIdx % step != 0) {
            String label = (lineLabels != null && lastIdx < lineLabels.length) ? lineLabels[lastIdx] : ("#" + (lastIdx + 1));
            canvas.drawText(label, chartX + lastIdx * stepX, h - padding + 14 * density, paintXLabel);
        }
    }

    /** Round up to a nice axis max value */
    private float computeNiceMax(float dataMax) {
        if (dataMax <= 0) return 100;
        if (dataMax <= 10) return 10;
        if (dataMax <= 20) return 20;
        if (dataMax <= 50) return 50;
        if (dataMax <= 100) return 100;
        if (dataMax <= 200) return 200;
        if (dataMax <= 500) return 500;
        if (dataMax <= 1000) return 1000;
        return (float)(Math.ceil(dataMax / 100.0) * 100);
    }

    // Cache for formatAxisLabel to avoid repeated String.format on identical values
    private float lastAxisLabelVal = Float.NaN;
    private String lastAxisLabelResult = "";

    /** Format axis label: always show as raw number (dynamic scale) */
    private String formatAxisLabel(float val, float max) {
        if (val == lastAxisLabelVal) return lastAxisLabelResult;
        lastAxisLabelVal = val;
        if (val >= 1000) {
            lastAxisLabelResult = String.format(Locale.US, "%.0fK", val / 1000f);
        } else {
            lastAxisLabelResult = String.valueOf(Math.round(val));
        }
        return lastAxisLabelResult;
    }

    // ==================== PIE Chart (pie LEFT, legend RIGHT with values) ====================
    private void drawPieChart(Canvas canvas) {
        if (pieValues == null || pieValues.length == 0) { drawEmpty(canvas, "NO DATA"); return; }
        int w = getWidth(), h = getHeight();

        float total = 0;
        for (float v : pieValues) total += v;

        // Left half: pie chart
        int pieAreaW = w / 2;
        int pieAreaH = h;
        int pieSize = (int)(Math.min(pieAreaW, pieAreaH) * 0.82f) - (int)(8 * density);
        if (pieSize < 20) { drawEmpty(canvas, "TOO SMALL"); return; }
        int cx = pieAreaW / 2;
        int cy = pieAreaH / 2;

        arcRect.set(cx - pieSize / 2f, cy - pieSize / 2f,
                    cx + pieSize / 2f, cy + pieSize / 2f);
        float startAngle = -90;
        for (int i = 0; i < pieValues.length; i++) {
            float sweep = total > 0 ? 360f * pieValues[i] / total : 0;
            canvas.drawArc(arcRect, startAngle, sweep, true, paintPie[i % PALETTE.length]);
            startAngle += sweep;
        }

        // Center hole (donut effect) - no center text

        // Right half: legend list with color box + label + value + percentage
        int legendX = pieAreaW + (int)(10 * density);
        int legendW = w - legendX - (int)(8 * density);
        int itemH = (int)(36 * density); // taller items for readability
        int n = pieValues.length;
        // Vertical center the legend list
        int totalLegendH = n * itemH;
        int legendStartY = (h - totalLegendH) / 2;
        if (legendStartY < (int)(8 * density)) legendStartY = (int)(8 * density);

        for (int i = 0; i < n; i++) {
            int ly = legendStartY + i * itemH;
            if (ly + itemH > h) break;

            // Color box (larger)
            paintLegendName.setStyle(Paint.Style.FILL);
            paintLegendName.setColor(PALETTE[i % PALETTE.length]);
            float boxSize = 11 * density;
            legendRect.set(legendX, ly + (itemH * 0.35f - boxSize / 2f),
                           legendX + boxSize, ly + (itemH * 0.35f + boxSize / 2f));
            canvas.drawRect(legendRect, paintLegendName);

            // Label name (on first line, vertically centered with box)
            paintLegendName.setColor(TEXT_BRIGHT);
            paintLegendName.setStyle(Paint.Style.FILL);
            String label = (pieLabels != null && i < pieLabels.length) ? pieLabels[i] : ("S" + i);
            canvas.drawText(label, legendX + boxSize + 5 * density,
                            ly + itemH * 0.35f + 4 * density, paintLegendName);

            // Percentage on second line (no absolute value)
            float pct = total > 0 ? pieValues[i] * 100f / total : 0;
            String valStr = String.format(Locale.US, "%.1f%%", pct);
            paintLegendVal.setColor(TEXT_MID);
            canvas.drawText(valStr, legendX + boxSize + 5 * density,
                            ly + itemH * 0.35f + 18 * density, paintLegendVal);
        }
    }

    private String formatPieTotal(float total) {
        if (total >= 1000) return String.format(Locale.US, "%.1fK", total / 1000f);
        return String.format(Locale.US, "%.0f", total);
    }

    private String formatPieValue(float v) {
        if (v >= 1000) return String.format(Locale.US, "%.1fK", v / 1000f);
        return String.format(Locale.US, "%.0f", v);
    }

    // ==================== BAR Chart (unit: GB, max scale 150 GB) ====================
    private static final float BAR_MAX_GB = 150f; // 150 GB upper limit

    // Cached layout metrics for bar chart
    private int cachedBarW = -1, cachedBarH = -1;
    private int cachedBarChartX, cachedBarChartW, cachedBarChartH, cachedBarChartTop;
    private float cachedBarMaxGB = -1;
    private String[] cachedBarGridLabels = new String[5];

    private void drawBarChart(Canvas canvas) {
        if (barValues == null || barValues.length == 0) { drawEmpty(canvas, "NO BAR DATA"); return; }
        int w = getWidth(), h = getHeight();

        // Cache layout metrics
        if (w != cachedBarW || h != cachedBarH) {
            cachedBarW = w; cachedBarH = h;
            int labelWidth = (int)(42 * density);
            cachedBarChartX = padding + labelWidth;
            cachedBarChartW = w - cachedBarChartX - (int)(8 * density);
            cachedBarChartH = h - padding - (int)(30 * density) - (int)(16 * density);
            cachedBarChartTop = (int)(16 * density);
        }
        int chartX = cachedBarChartX;
        int chartW = cachedBarChartW;
        int chartH = cachedBarChartH;
        int chartTop = cachedBarChartTop;

        // Determine max: cap at BAR_MAX_GB
        float dataMaxGB = 0;
        for (float v : barValues) {
            float gb = v / 1024f;
            if (gb > dataMaxGB) dataMaxGB = gb;
        }
        float maxGB = BAR_MAX_GB;
        if (dataMaxGB > BAR_MAX_GB) maxGB = (float)(Math.ceil(dataMaxGB / 50.0) * 50);

        // Cache grid labels
        if (maxGB != cachedBarMaxGB) {
            cachedBarMaxGB = maxGB;
            for (int i = 0; i <= 4; i++) {
                cachedBarGridLabels[i] = String.format(Locale.US, "%.0fg", maxGB * (1f - (float)i / 4f));
            }
        }

        // Grid lines (5 divisions)
        Paint.Align oldAlign = paintGridLabel.getTextAlign();
        paintGridLabel.setTextAlign(Paint.Align.LEFT);
        for (int i = 0; i <= 4; i++) {
            int y = chartTop + (chartH * i / 4);
            canvas.drawLine(chartX, y, chartX + chartW, y, paintGrid);
            canvas.drawText(cachedBarGridLabels[i], 4 * density, y + 4 * density, paintGridLabel);
        }
        paintGridLabel.setTextAlign(oldAlign);

        int n = barValues.length;
        float barWidth = Math.min((float)(chartW * 0.5f) / Math.max(n, 1),
                                  (float)chartW / Math.max(n, 1));
        float gap = n > 0 ? (chartW - barWidth * n) / (n + 1f) : 0;

        for (int i = 0; i < n; i++) {
            float gb = barValues[i] / 1024f;
            float ratio = maxGB > 0 ? gb / maxGB : 0;
            if (ratio > 1f) ratio = 1f;
            float bh = ratio * chartH;
            float x = chartX + gap + i * (barWidth + gap);
            float top = chartTop + chartH - bh;

            int barColor = PALETTE[i % PALETTE.length];
            paintBarFill.setColor(barColor);
            barRect.set(x, top, x + barWidth, chartTop + chartH);
            canvas.drawRect(barRect, paintBarFill);

            // Value label above bar (skip if bar too small)
            if (bh > 8 * density) {
                paintBarLabel.setColor(barColor);
                canvas.drawText(String.format(Locale.US, "%.1fg", gb),
                                x + barWidth / 2f, top - 3 * density, paintBarLabel);
            }
        }

        // X labels
        for (int i = 0; i < n; i++) {
            String label = (barLabels != null && i < barLabels.length) ? barLabels[i] : ("#" + (i + 1));
            float x = chartX + gap + i * (barWidth + gap) + barWidth / 2f;
            canvas.drawText(label, x, h - padding + 14 * density, paintXLabel);
        }
    }

    // ==================== Horizontal BAR Chart (compact stacked bar: dirty/prefree/free) ====================
    private void drawHBarChart(Canvas canvas) {
        if (hbarValues == null || hbarValues.length == 0) { return; }
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;

        int n = hbarValues.length;
        float total = 0;
        for (float v : hbarValues) total += v;
        if (total <= 0) total = 1;

        // Reserve space for suffix text on the right (~90dp for "999.99 MB/s")
        int suffixW = 0;
        if (hbarSuffix != null && !hbarSuffix.isEmpty()) {
            suffixW = (int)(90 * density);
        }

        // Padding: horizontal 12dp to align with stat_item, vertical 4dp for full height bar
        int padH = (int)(12 * density);
        int padV = (int)(4 * density);
        int barH = h - padV * 2;
        if (barH < 4) barH = h;
        int barW = w - padH * 2 - suffixW - (int)(2 * density); // 2dp gap before suffix (minimal)
        if (barW < 4) barW = 4;

        int barLeft = padH;
        int barTop = padV;

        // Colors: dirty=red, prefree=orange, free=green, valid=blue
        int[] colors = {0xFFF85149, 0xFFFFA657, 0xFF238636, 0xFF58A6FF};

        // Minimum width for non-zero segments so tiny values remain visible (~3dp)
        float minSegW = 3 * density;

        // First pass: compute raw widths with minimum enforced for non-zero values
        float[] segWidths = new float[n];
        float usedW = 0;
        int maxIdx = -1;
        float maxVal = -1;
        for (int i = 0; i < n; i++) {
            if (hbarValues[i] <= 0) continue;
            float sw = barW * (hbarValues[i] / total);
            if (sw < minSegW) sw = minSegW;
            segWidths[i] = sw;
            usedW += sw;
            if (hbarValues[i] > maxVal) {
                maxVal = hbarValues[i];
                maxIdx = i;
            }
        }

        // Second pass: if enforcing minimums caused overflow, deduct from the largest segment
        if (usedW > barW && maxIdx >= 0) {
            float over = usedW - barW;
            segWidths[maxIdx] -= over;
            if (segWidths[maxIdx] < minSegW) segWidths[maxIdx] = minSegW;
        }

        // Draw stacked segments left to right with 1px gap between segments
        float gapPx = 1f;
        float x = barLeft;
        for (int i = 0; i < n; i++) {
            if (hbarValues[i] <= 0) continue;
            float segW = segWidths[i];
            int colorIdx = i % colors.length;

            // Simple colored rectangle (no round corners for inner segments)
            barRect.set(x, barTop, x + segW - gapPx, barTop + barH);
            paintBarFill.setColor(colors[colorIdx]);
            canvas.drawRect(barRect, paintBarFill);
            x += segW;
        }

        // Optional: draw border around the whole bar
        paintBorder.setColor(0xFF30363D);
        paintBorder.setStyle(Paint.Style.STROKE);
        paintBorder.setStrokeWidth(1);
        borderRect.set(barLeft, barTop, barLeft + barW, barTop + barH);
        canvas.drawRoundRect(borderRect, 3 * density, 3 * density, paintBorder);
        paintBorder.setStyle(Paint.Style.FILL);

        // Draw suffix text (write rate) right-aligned after the bar
        if (hbarSuffix != null && !hbarSuffix.isEmpty() && suffixW > 0) {
            paintLegendVal.setColor(0xFF58A6FF);
            Paint.Align oldAlign = paintLegendVal.getTextAlign();
            paintLegendVal.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText(hbarSuffix,
                w - padH,
                barTop + barH * 0.5f + 4 * density,
                paintLegendVal);
            paintLegendVal.setTextAlign(oldAlign);
        }
    }

    // ==================== Empty State ====================
    private void drawEmpty(Canvas canvas, String msg) {
        canvas.drawText(msg, getWidth() / 2f, getHeight() / 2f, paintEmpty);
        emptyRect.set(padding, padding, getWidth() - padding, getHeight() - padding);
        canvas.drawRoundRect(emptyRect, 12 * density, 12 * density, paintDash);
    }
}
