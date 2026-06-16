package com.example.f2fsgc;

import android.animation.ValueAnimator;
import android.animation.AnimatorListenerAdapter;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * GC Block Grid Animation View
 * Shows a grid of blocks: green=clean, red=dirty, gray=unknown
 * Animates during GC process to show "cleaning" effect.
 *
 * Performance notes:
 * - All Paint objects created once in init()
 * - Block colors pre-computed
 * - Only dirty flag changes on update (no object allocation in onDraw)
 * - Uses ValueAnimator for smooth transitions
 */
public class GcBlockGridView extends View {

    // Block states
    public static final int STATE_CLEAN = 0;   // Green
    public static final int STATE_DIRTY = 1;   // Red
    public static final int STATE_FREE  = 2;   // Dark (free/empty)
    public static final int STATE_PREFREE = 3; // Yellow (pre-free, about to be cleaned)

    private static final int COLS = 16;
    private static final int ROWS = 5;

    // Pre-allocated color arrays (avoid allocation in onDraw)
    private static final int COLOR_CLEAN   = 0xFF238636; // Green
    private static final int COLOR_DIRTY   = 0xFFF85149; // Red
    private static final int COLOR_FREE    = 0xFF21262D; // Dark empty
    private static final int COLOR_PREFREE = 0xFFFFA657; // Yellow (orange-ish)
    private static final int COLOR_BORDER  = 0xFF30363D; // Subtle border

    // Pre-allocated paints (created once)
    private Paint paintBlock;
    private Paint paintBorder;
    private Paint paintText;

    // Pre-allocated block state array (fixed size, no GC pressure)
    private int[] blockStates = new int[COLS * ROWS];
    private float[] blockAlpha = new float[COLS * ROWS]; // for animation transition

    // Layout cache
    private float cellWidth = 0f;
    private float cellHeight = 0f;
    private float cellGap = 2f;
    private float density = 1f;

    // Animation
    private ValueAnimator animator;
    private boolean isAnimating = false;
    private Random random = new Random();

    // Stats label
    private int cleanCount = 0;
    private int dirtyCount = 0;
    private int freeCount = 0;
    private int prefreeCount = 0;

    public GcBlockGridView(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = getResources().getDisplayMetrics().density;
        initPaints();
        initBlocks(0.3f); // default: ~30% dirty
        setLayerType(View.LAYER_TYPE_HARDWARE, null); // GPU acceleration
    }

    private void initPaints() {
        // Single reusable Paint objects
        paintBlock = new Paint(Paint.ANTI_ALIAS_FLAG);
        paintBlock.setStyle(Paint.Style.FILL);

        paintBorder = new Paint(Paint.ANTI_ALIAS_FLAG);
        paintBorder.setStyle(Paint.Style.STROKE);
        paintBorder.setColor(COLOR_BORDER);
        paintBorder.setStrokeWidth(1);

        paintText = new Paint(Paint.ANTI_ALIAS_FLAG);
        paintText.setColor(0xFF8B949E);
        paintText.setTextSize(11 * density);
        paintText.setTextAlign(Paint.Align.LEFT);
    }

    /**
     * Initialize block grid with given dirty ratio (no gray/free blocks).
     * @param dirtyRatio 0.0~1.0 proportion of dirty blocks
     */
    private void initBlocks(float dirtyRatio) {
        int total = COLS * ROWS;
        int dirty = Math.max(1, (int)(total * dirtyRatio));

        // Reset all to clean
        for (int i = 0; i < total; i++) {
            blockStates[i] = STATE_CLEAN;
            blockAlpha[i] = 1.0f;
        }

        // Set dirty blocks randomly
        for (int i = 0; i < dirty; ) {
            int idx = random.nextInt(total);
            if (blockStates[idx] == STATE_CLEAN) {
                blockStates[idx] = STATE_DIRTY;
                i++;
            }
        }

        recount();
    }

    private void recount() {
        cleanCount = 0;
        dirtyCount = 0;
        freeCount = 0;
        prefreeCount = 0;
        for (int s : blockStates) {
            if (s == STATE_CLEAN) cleanCount++;
            else if (s == STATE_DIRTY) dirtyCount++;
            else if (s == STATE_PREFREE) prefreeCount++;
            else freeCount++;
        }
    }

    /**
     * Start GC animation - gradually turns red(dirty)->yellow(prefree)->green(clean)
     * @param durationMs animation duration in ms
     */
    public void startGcAnimation(int durationMs) {
        if (isAnimating) return;
        isAnimating = true;

        final int initialDirty = dirtyCount; // snapshot before animation starts

        animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(durationMs);
        animator.setInterpolator(new android.view.animation.DecelerateInterpolator());

        animator.addUpdateListener(animation -> {
            if (!isAttachedToWindow()) return;
            float progress = (float) animation.getAnimatedValue();
            int total = COLS * ROWS;

            if (progress < 0.5f) {
                // Phase 1 (0%-50%): dirty -> prefree (red -> yellow)
                float phaseProgress = progress / 0.5f; // 0..1 within this phase
                int keepDirty = (int)((1f - phaseProgress) * initialDirty);
                int seenDirty = 0;
                for (int i = 0; i < total; i++) {
                    if (blockStates[i] == STATE_DIRTY) {
                        seenDirty++;
                        if (seenDirty > keepDirty) {
                            blockStates[i] = STATE_PREFREE;
                        }
                    }
                }
            } else {
                // Phase 2 (50%-100%): prefree -> clean (yellow -> green)
                float phaseProgress = (progress - 0.5f) / 0.5f; // 0..1 within this phase
                // Count remaining prefree
                int prefreeTotal = 0;
                for (int i = 0; i < total; i++) {
                    if (blockStates[i] == STATE_PREFREE) prefreeTotal++;
                }
                int keepPrefree = (int)((1f - phaseProgress) * prefreeTotal);
                int seenPrefree = 0;
                for (int i = 0; i < total; i++) {
                    if (blockStates[i] == STATE_PREFREE) {
                        seenPrefree++;
                        if (seenPrefree > keepPrefree) {
                            blockStates[i] = STATE_CLEAN;
                        }
                    }
                    // Also clean any remaining dirty directly in later phase
                    if (blockStates[i] == STATE_DIRTY && phaseProgress > 0.8f) {
                        if (random.nextFloat() < 0.3f) {
                            blockStates[i] = STATE_PREFREE;
                        }
                    }
                }
            }

            recount();
            invalidate();
        });

        animator.addListener(new AnimatorListenerAdapter() {
            public void onAnimationEnd(ValueAnimator animation) {
                isAnimating = false;
                // Final state: mostly clean, few dirty
                for (int i = 0; i < blockStates.length; i++) {
                    if (blockStates[i] == STATE_PREFREE) {
                        blockStates[i] = STATE_CLEAN;
                    }
                    if (blockStates[i] == STATE_DIRTY && random.nextFloat() > 0.15f) {
                        blockStates[i] = STATE_CLEAN;
                    }
                }
                recount();
                invalidate();
            }
        });

        animator.start();
    }

    /**
     * Stop any running animation immediately.
     */
    public void stopAnimation() {
        isAnimating = false;
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
    }

    /**
     * Reset grid to initial dirty state (for next GC run).
     * @param dirtyRatio 0.0~1.0 proportion of dirty blocks
     */
    public void resetGrid(float dirtyRatio) {
        stopAnimation();
        initBlocks(dirtyRatio);
        invalidate();
    }

    /**
     * Update grid based on actual dirty ratio from GC monitor.
     * Maps real dirty ratio (0.0~1.0) to block grid states.
     * @param dirtyRatio 0.0~1.0 current proportion of dirty blocks
     */
    public void updateByDirtyRatio(float dirtyRatio) {
        // Data-driven update: no time-based animation interference
        int total = COLS * ROWS;
        int targetDirty = Math.max(0, Math.min(total, (int)(total * dirtyRatio)));

        // Count current states
        int curDirty = 0, curPrefree = 0, curClean = 0;
        for (int s : blockStates) {
            if (s == STATE_DIRTY) curDirty++;
            else if (s == STATE_PREFREE) curPrefree++;
            else curClean++;
        }

        // Phase 1: if dirty needs to decrease, convert dirty -> prefree first
        if (curDirty > targetDirty) {
            int toConvert = curDirty - targetDirty;
            int converted = 0;
            for (int i = 0; i < total && converted < toConvert; i++) {
                if (blockStates[i] == STATE_DIRTY) {
                    blockStates[i] = STATE_PREFREE;
                    converted++;
                }
            }
        }
        // Phase 2: if dirty needs to increase (unlikely during GC), convert clean -> dirty
        else if (curDirty < targetDirty) {
            int toConvert = targetDirty - curDirty;
            int converted = 0;
            for (int i = 0; i < total && converted < toConvert; i++) {
                if (blockStates[i] == STATE_CLEAN || blockStates[i] == STATE_PREFREE) {
                    blockStates[i] = STATE_DIRTY;
                    converted++;
                }
            }
        }

        // Phase 3: convert some prefree -> clean to show progress
        // Keep prefree count roughly proportional to remaining dirty work
        int remainingWork = targetDirty; // dirty still to clean
        int maxPrefree = Math.max(1, (int)(remainingWork * 0.6f));
        int curPrefree2 = 0;
        for (int s : blockStates) if (s == STATE_PREFREE) curPrefree2++;
        if (curPrefree2 > maxPrefree) {
            int toClean = curPrefree2 - maxPrefree;
            int cleaned = 0;
            for (int i = 0; i < total && cleaned < toClean; i++) {
                if (blockStates[i] == STATE_PREFREE) {
                    blockStates[i] = STATE_CLEAN;
                    cleaned++;
                }
            }
        }

        recount();
        invalidate();
    }

    /**
     * Update grid based on actual F2FS segment stats.
     * Maps real dirty/prefree/free/clean proportions to block grid.
     * @param dirty actual dirty segments
     * @param prefree actual prefree segments
     * @param free actual free segments
     * @param total total segments
     */
    public void updateByActualStats(int dirty, int prefree, int free, int total) {
        int blockTotal = COLS * ROWS;
        if (total <= 0 || blockTotal <= 0) {
            // fallback to dirty ratio if stats invalid
            float ratio = (dirty > 0) ? Math.min(1f, dirty / 5000f) : 0f;
            updateByDirtyRatio(ratio);
            return;
        }
        // Clamp values
        dirty = Math.max(0, dirty);
        prefree = Math.max(0, prefree);
        free = Math.max(0, free);
        int clean = Math.max(0, total - dirty - prefree - free);
        int sum = dirty + prefree + free + clean;
        if (sum <= 0) sum = 1;

        // Map to block counts
        int targetDirty = Math.max(0, Math.min(blockTotal, Math.round(blockTotal * dirty / (float) sum)));
        int targetPrefree = Math.max(0, Math.min(blockTotal - targetDirty, Math.round(blockTotal * prefree / (float) sum)));
        int targetFree = Math.max(0, Math.min(blockTotal - targetDirty - targetPrefree, Math.round(blockTotal * free / (float) sum)));
        int targetClean = blockTotal - targetDirty - targetPrefree - targetFree;

        // Apply states in order: dirty, prefree, free, clean
        int idx = 0;
        for (int i = 0; i < targetDirty && idx < blockTotal; i++, idx++) blockStates[idx] = STATE_DIRTY;
        for (int i = 0; i < targetPrefree && idx < blockTotal; i++, idx++) blockStates[idx] = STATE_PREFREE;
        for (int i = 0; i < targetFree && idx < blockTotal; i++, idx++) blockStates[idx] = STATE_FREE;
        for (int i = 0; i < targetClean && idx < blockTotal; i++, idx++) blockStates[idx] = STATE_CLEAN;

        recount();
        invalidate();
    }

    /**
     * Get current stats string for display (percentages).
     */
    public String getStatsString() {
        int total = COLS * ROWS;
        if (total <= 0) total = 1;
        int dPct = dirtyCount * 100 / total;
        int pPct = prefreeCount * 100 / total;
        int fPct = freeCount * 100 / total;
        int cPct = cleanCount * 100 / total;
        return "\u810f\u6bb5:" + dPct + "% \u9884\u91ca\u653e:" + pPct + "% \u7a7a\u95f2:" + fPct + "% \u6709\u6548:" + cPct + "%";
    }

    public int getCleanCount() { return cleanCount; }
    public int getDirtyCount() { return dirtyCount; }
    public int getFreeCount() { return freeCount; }
    public int getPrefreeCount() { return prefreeCount; }

    // Pre-computed cell rects to avoid allocation in onDraw
    private RectF[] cellRects;
    private boolean cellRectsDirty = true;

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        float pad = 4 * density;
        cellGap = 2 * density;
        cellWidth = (w - pad * 2 - cellGap * (COLS - 1)) / COLS;
        cellHeight = (h - pad * 2 - cellGap * (ROWS - 1) - 20 * density) / ROWS;
        cellRectsDirty = true;
    }

    private void rebuildCellRects() {
        if (cellWidth <= 0 || getHeight() <= 0) return;
        int total = COLS * ROWS;
        if (cellRects == null || cellRects.length != total) {
            cellRects = new RectF[total];
        }
        float pad = 4 * density;
        float offsetX = pad;
        float offsetY = pad;
        for (int row = 0; row < ROWS; row++) {
            for (int col = 0; col < COLS; col++) {
                int idx = row * COLS + col;
                float left = offsetX + col * (cellWidth + cellGap);
                float top = offsetY + row * (cellHeight + cellGap);
                if (cellRects[idx] == null) cellRects[idx] = new RectF();
                cellRects[idx].set(left, top, left + cellWidth, top + cellHeight);
            }
        }
        cellRectsDirty = false;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (cellWidth <= 0 || getHeight() <= 0) return;
        if (cellRectsDirty) rebuildCellRects();

        float pad = 4 * density;

        // Draw all blocks from pre-allocated state array
        int total = COLS * ROWS;
        for (int i = 0; i < total; i++) {
            int color;
            switch (blockStates[i]) {
                case STATE_DIRTY:   color = COLOR_DIRTY;   break;
                case STATE_FREE:    color = COLOR_FREE;    break;
                case STATE_PREFREE: color = COLOR_PREFREE; break;
                default:            color = COLOR_CLEAN;   break;
            }
            paintBlock.setColor(color);
            RectF rc = cellRects[i];
            canvas.drawRect(rc, paintBlock);
        }

        // Stats text below grid
        float textY = getHeight() - pad;
        canvas.drawText(getStatsString(), pad, textY, paintText);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        stopAnimation(); // prevent leaks
    }
}
