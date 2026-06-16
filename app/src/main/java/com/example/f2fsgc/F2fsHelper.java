package com.example.f2fsgc;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.io.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.*;

/**
 * F2FS helper - command execution, device detection, GC ops, log reading, realtime monitor.
 * v5.0 fixes: stream gobblers prevent pipe deadlock, try-with-resources,
 * fixed root check, bounded thread pool, demo mode support.
 */
public class F2fsHelper {

    private static final String TAG = "F2fsHelper";
    private static final int DEFAULT_TIMEOUT = 15000;
    public static final int MONITOR_INTERVAL_MS = 2000;

    // bounded thread pool: capped queue (64) + DiscardPolicy to prevent unbounded growth
    // Rebuildable: if shutdown (e.g. by Activity.onDestroy), it will be recreated on next use.
    private static ThreadPoolExecutor sExecutor;
    private static synchronized ThreadPoolExecutor getExecutor() {
        if (sExecutor == null || sExecutor.isShutdown()) {
            sExecutor = new ThreadPoolExecutor(2, 4, 60L, TimeUnit.SECONDS,
                    new LinkedBlockingQueue<Runnable>(64),
                    new ThreadPoolExecutor.DiscardPolicy());
        }
        return sExecutor;
    }
    private static final Handler sHandler = new Handler(Looper.getMainLooper());

    private static final int MAX_LOG_SIZE = 512 * 1024; // 512KB cap for assembled logs

    private static final java.util.Random sRandom = new java.util.Random();

    // Monitor scheduling - hold reference to shutdown properly
    private ScheduledExecutorService mMonitorScheduler = null;

    public interface SimpleCallback { void onDone(String result); }
    public interface MonitorCallback { void onData(String rawData, F2fsStats stats); }

    public static class CmdResult {
        public final boolean success;
        public final String out;
        public final String err;
        CmdResult(boolean success, String out, String err) {
            this.success = success;
            this.out = out != null ? out : "";
            this.err = err != null ? err : "";
        }
    }

    public static class F2fsStats {
        // Legacy sysfs fields
        public long gcCount = 0;
        public long validBlocks = 0;
        public long discardCount = 0;
        public int totalSegments = 0;
        public int usedSegments = 0;
        public int dirtySegments = 0;
        public int freeSegments = 0;
        public long undiscardBlocks = 0;   // undiscard blocks from Free line
        public float segmentUsePct = 0;

        // Debugfs /d/f2fs/status fields (kernel 4.19+)
        public float utilizationPct = 0;
        public float dirtySegPct = 0;
        public int prefreeSegments = 0;
        public long bgGcCount = 0;
        public long cpCount = 0;
        public long bgCpCount = 0;
        public int dataSegsGc = 0;
        public int nodeSegsGc = 0;
        public long dataBlocksGc = 0;
        public long nodeBlocksGc = 0;
        public long ipuCount = 0;
        public long ssrBlocks = 0;
        public int ssrSegments = 0;
        public long lfsBlocks = 0;
        public int lfsSegments = 0;
        public int bdf = 0;
        public int avgVblocks = 0;
        public long memoryKb = 0;
        public long discardBlocks = 0;
        public int mainAreaSegs = 0;
        public int mainAreaSecs = 0;
        public int mainAreaZones = 0;
        public long validNodeCount = 0;
        public long validInodeCount = 0;
        public String rawStatus = "";

        // Temperature data (from debugfs status)
        public long hotBlocks = 0;
        public long warmBlocks = 0;
        public long coldBlocks = 0;
        public float hitRatio = 0;

        // CP status and trim info
        public String cpStatus = "";       // "good" or other
        public long trimmedBlocks = 0;     // trim block count

        // UFS / Block device I/O stats (from /proc/diskstats or /sys/class/block/sda/stat)
        public long ufsWriteBytes = 0;      // total sectors written * 512
        public long ufsReadBytes = 0;       // total sectors read * 512
        public long ufsWriteSectors = 0;
        public long ufsReadSectors = 0;
        public long ufsIoMs = 0;            // time spent doing IO in ms
        public long uptimeMs = 0;           // system uptime in ms (separate from ufsIoMs)
        public String ufsDevice = "";       // e.g. "sda", "mmcblk0"
        public long writeDeltaBytes = 0;    // write delta since last read (for rate calculation)
    }

    private String mDevicePath = null;
    private boolean mHasRoot = false;
    private boolean mIsMonitoring = false;
    private ScheduledFuture<?> mMonitorTask = null;
    private MonitorCallback mMonitorCb = null;
    private final AtomicLong mLastLifetimeKbytes = new AtomicLong(-1); // track last lifetime_write_kbytes for delta
    private final AtomicLong mMonitorTracker = new AtomicLong(-1);     // isolated tracker for monitor callback rate computation

    // Cache for debugfs status to avoid repeated su exec calls within short intervals
    private String mCachedDebugfsStatus = "";
    private long mCachedDebugfsTime = 0;
    private static final long DEBUGFS_CACHE_TTL_MS = 800;

    private static class Holder {
        static final F2fsHelper INSTANCE = new F2fsHelper();
    }

    public static F2fsHelper get() {
        return Holder.INSTANCE;
    }

    private F2fsHelper() {
        checkRoot();
        detectDevice();
    }

    public boolean hasRoot() { return mHasRoot || BuildConfig.IS_DEMO; }
    public boolean hasF2fs() { return mDevicePath != null || BuildConfig.IS_DEMO; }
    public String getDevicePath() { return mDevicePath; }

    // ==================== Fixed exec() ====================

    public static CmdResult exec(String[] cmdArray, int timeoutMs) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmdArray);
            pb.redirectErrorStream(false);
            p = pb.start();

            // separate threads consume stdout/stderr to prevent pipe deadlock
            StreamGobbler outGobbler = new StreamGobbler(p.getInputStream());
            StreamGobbler errGobbler = new StreamGobbler(p.getErrorStream());
            Thread outThread = new Thread(outGobbler);
            Thread errThread = new Thread(errGobbler);
            outThread.start();
            errThread.start();

            long deadline = System.currentTimeMillis() + timeoutMs;
            while (p.isAlive()) {
                if (System.currentTimeMillis() > deadline) {
                    p.destroyForcibly();
                    // Force-close streams to unblock gobbler threads and prevent leaked threads
                    try { p.getInputStream().close(); } catch (Exception ignored) {}
                    try { p.getErrorStream().close(); } catch (Exception ignored) {}
                    try { p.getOutputStream().close(); } catch (Exception ignored) {}
                    return new CmdResult(false, outGobbler.getResult(), errGobbler.getResult() + "\nTIMEOUT");
                }
                Thread.sleep(50);
            }

            outThread.join(1000);
            errThread.join(1000);

            int exitCode = p.exitValue();
            return new CmdResult(exitCode == 0, outGobbler.getResult(), errGobbler.getResult());
        } catch (Exception e) {
            return new CmdResult(false, "", "Exception: " + e.getMessage());
        } finally {
            if (p != null) p.destroyForcibly();
        }
    }

    static class StreamGobbler implements Runnable {
        private static final int MAX_STREAM_SIZE = 256 * 1024; // 256KB cap
        private final InputStream is;
        private final StringBuilder sb = new StringBuilder();
        StreamGobbler(InputStream is) { this.is = is; }
        public void run() {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(is))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (sb.length() + line.length() + 1 > MAX_STREAM_SIZE) {
                        sb.append("\n...[truncated]");
                        break;
                    }
                    sb.append(line).append("\n");
                }
            } catch (IOException e) { /* ignore */ }
        }
        String getResult() { return sb.toString(); }
    }

    // ==================== Debugfs status reader ====================

    public static String readDebugfsStatus() {
        Log.d(TAG, "readDebugfsStatus: trying /d/f2fs/status");
        CmdResult r = exec(new String[]{"su", "-c", "cat /d/f2fs/status"}, DEFAULT_TIMEOUT);
        Log.d(TAG, "readDebugfsStatus: r.success=" + r.success + " outLen=" + r.out.length() + " errLen=" + r.err.length());
        if (r.success && !r.out.trim().isEmpty()) return r.out;
        Log.d(TAG, "readDebugfsStatus: trying /sys/kernel/debug/f2fs/status");
        r = exec(new String[]{"su", "-c", "cat /sys/kernel/debug/f2fs/status"}, DEFAULT_TIMEOUT);
        Log.d(TAG, "readDebugfsStatus: r.success=" + r.success + " outLen=" + r.out.length() + " errLen=" + r.err.length());
        if (r.success && !r.out.trim().isEmpty()) return r.out;
        return "";
    }

    private String readDebugfsStatusCached() {
        long now = System.currentTimeMillis();
        if (!mCachedDebugfsStatus.isEmpty() && (now - mCachedDebugfsTime) < DEBUGFS_CACHE_TTL_MS) {
            return mCachedDebugfsStatus;
        }
        String status = readDebugfsStatus();
        if (!status.isEmpty()) {
            mCachedDebugfsStatus = status;
            mCachedDebugfsTime = now;
        } else if (mCachedDebugfsStatus.isEmpty()) {
            // First-time read failed (su may not be ready yet after reboot).
            // Clear cache TTL so next call retries instead of returning stale empty.
            mCachedDebugfsTime = 0;
        }
        return status;
    }

    public static F2fsStats parseDebugfsStatus(String content) {
        F2fsStats s = new F2fsStats();
        s.rawStatus = content != null ? content : "";
        if (content == null || content.isEmpty()) return s;

        Pattern p;
        Matcher m;

        p = Pattern.compile("Utilization:\\s+(\\d+)%\\s*\\((\\d+)\\s+valid blocks(?:,\\s*(\\d+)\\s+discard blocks)?");
        m = p.matcher(content);
        if (m.find()) {
            try {
                s.utilizationPct = Integer.parseInt(m.group(1));
                s.validBlocks = Long.parseLong(m.group(2));
                if (m.group(3) != null) {
                    s.discardBlocks = Long.parseLong(m.group(3));
                    s.trimmedBlocks = s.discardBlocks; // no "Trimmed:" field, use discard blocks
                }
            } catch (Exception ignored) {}
        }

        p = Pattern.compile("Main area:\\s+(\\d+)\\s+segs,\\s+(\\d+)\\s+secs\\s+(\\d+)\\s+zones");
        m = p.matcher(content);
        if (m.find()) {
            try {
                s.mainAreaSegs = Integer.parseInt(m.group(1));
                s.mainAreaSecs = Integer.parseInt(m.group(2));
                s.mainAreaZones = Integer.parseInt(m.group(3));
                s.totalSegments = s.mainAreaSegs;
            } catch (Exception ignored) {}
        }

        p = Pattern.compile("-\\s+Valid:\\s+(\\d+)");
        m = p.matcher(content);
        if (m.find()) {
            try { s.usedSegments = Integer.parseInt(m.group(1)); } catch (Exception ignored) {}
        }

        p = Pattern.compile("-\\s+Dirty:\\s+(\\d+)");
        m = p.matcher(content);
        if (m.find()) {
            try { s.dirtySegments = Integer.parseInt(m.group(1)); } catch (Exception ignored) {}
        }

        p = Pattern.compile("-\\s+Prefree:\\s+(\\d+)");
        m = p.matcher(content);
        if (m.find()) {
            try { s.prefreeSegments = Integer.parseInt(m.group(1)); } catch (Exception ignored) {}
        }

        p = Pattern.compile("-\\s+Free:\\s+(\\d+)\\s*\\((\\d+)\\)");
        m = p.matcher(content);
        if (m.find()) {
            try { s.freeSegments = Integer.parseInt(m.group(1)); } catch (Exception ignored) {}
            try { s.undiscardBlocks = Long.parseLong(m.group(2)); } catch (Exception ignored) {}
        }

        p = Pattern.compile("CP calls:\\s+(\\d+)\\s*\\(BG:\\s+(\\d+)\\)");
        m = p.matcher(content);
        if (m.find()) {
            try {
                s.cpCount = Long.parseLong(m.group(1));
                s.bgCpCount = Long.parseLong(m.group(2));
            } catch (Exception ignored) {}
        }

        p = Pattern.compile("GC calls:\\s+(\\d+)\\s*\\(BG:\\s+(\\d+)\\)");
        m = p.matcher(content);
        if (m.find()) {
            try {
                s.gcCount = Long.parseLong(m.group(1));
                s.bgGcCount = Long.parseLong(m.group(2));
            } catch (Exception ignored) {}
        }

        p = Pattern.compile("-\\s+data segments\\s*:\\s+(\\d+)\\s*\\((\\d+)\\)");
        m = p.matcher(content);
        if (m.find()) {
            try { s.dataSegsGc = Integer.parseInt(m.group(1)); } catch (Exception ignored) {}
        }

        p = Pattern.compile("-\\s+node segments\\s*:\\s+(\\d+)\\s*\\((\\d+)\\)");
        m = p.matcher(content);
        if (m.find()) {
            try { s.nodeSegsGc = Integer.parseInt(m.group(1)); } catch (Exception ignored) {}
        }

        p = Pattern.compile("Try to move\\s+(\\d+)\\s+blocks\\s*\\(BG:\\s+(\\d+)\\)");
        m = p.matcher(content);
        if (m.find()) {
            try { s.discardCount = Long.parseLong(m.group(1)); } catch (Exception ignored) {}
        }

        p = Pattern.compile("-\\s+data blocks\\s*:\\s+(\\d+)\\s*\\((\\d+)\\)");
        m = p.matcher(content);
        if (m.find()) {
            try { s.dataBlocksGc = Long.parseLong(m.group(1)); } catch (Exception ignored) {}
        }

        p = Pattern.compile("-\\s+node blocks\\s*:\\s+(\\d+)\\s*\\((\\d+)\\)");
        m = p.matcher(content);
        if (m.find()) {
            try { s.nodeBlocksGc = Long.parseLong(m.group(1)); } catch (Exception ignored) {}
        }

        p = Pattern.compile("IPU:\\s+(\\d+)\\s+blocks");
        m = p.matcher(content);
        if (m.find()) {
            try { s.ipuCount = Long.parseLong(m.group(1)); } catch (Exception ignored) {}
        }

        p = Pattern.compile("SSR:\\s+(\\d+)\\s+blocks\\s+in\\s+(\\d+)\\s+segments");
        m = p.matcher(content);
        if (m.find()) {
            try {
                s.ssrBlocks = Long.parseLong(m.group(1));
                s.ssrSegments = Integer.parseInt(m.group(2));
            } catch (Exception ignored) {}
        }

        p = Pattern.compile("LFS:\\s+(\\d+)\\s+blocks\\s+in\\s+(\\d+)\\s+segments");
        m = p.matcher(content);
        if (m.find()) {
            try {
                s.lfsBlocks = Long.parseLong(m.group(1));
                s.lfsSegments = Integer.parseInt(m.group(2));
            } catch (Exception ignored) {}
        }

        p = Pattern.compile("BDF:\\s+(\\d+),\\s+avg\\.\\s+vblocks:\\s+(\\d+)");
        m = p.matcher(content);
        if (m.find()) {
            try {
                s.bdf = Integer.parseInt(m.group(1));
                s.avgVblocks = Integer.parseInt(m.group(2));
            } catch (Exception ignored) {}
        }

        p = Pattern.compile("Memory:\\s+(\\d+)\\s+KB");
        m = p.matcher(content);
        if (m.find()) {
            try { s.memoryKb = Long.parseLong(m.group(1)); } catch (Exception ignored) {}
        }

        // Temperature data: Hot/Warm/Cold data segments
        // Format: "  - COLD  data: 32392, 32392, 32392" or "Hot: N blocks"
        // Matches appear in order: COLD, WARM, HOT (as in the status output)
        // Or possibly HOT, WARM, COLD - check labels to determine
        p = Pattern.compile("-\\s+(HOT|WARM|COLD)\\s+data:\\s+(\\d+)");
        m = p.matcher(content);
        while (m.find()) {
            String type = m.group(1).trim();
            try {
                long val = Long.parseLong(m.group(2));
                if ("HOT".equals(type)) s.hotBlocks = val;
                else if ("WARM".equals(type)) s.warmBlocks = val;
                else if ("COLD".equals(type)) s.coldBlocks = val;
            } catch (Exception ignored) {}
        }
        // Fallback: old format "Hot: N blocks"
        if (s.hotBlocks == 0 && s.warmBlocks == 0 && s.coldBlocks == 0) {
            p = Pattern.compile("Hot:\\s+(\\d+)\\s+blocks?");
            m = p.matcher(content);
            if (m.find()) { try { s.hotBlocks = Long.parseLong(m.group(1)); } catch (Exception ignored) {} }
            p = Pattern.compile("Warm:\\s+(\\d+)\\s+blocks?");
            m = p.matcher(content);
            if (m.find()) { try { s.warmBlocks = Long.parseLong(m.group(1)); } catch (Exception ignored) {} }
            p = Pattern.compile("Cold:\\s+(\\d+)\\s+blocks?");
            m = p.matcher(content);
            if (m.find()) { try { s.coldBlocks = Long.parseLong(m.group(1)); } catch (Exception ignored) {} }
        }

        // If still zero, estimate from segment distribution
        if (s.hotBlocks == 0 && s.warmBlocks == 0 && s.coldBlocks == 0 && s.validBlocks > 0) {
            long estHot = Math.max(s.dirtySegments * 512L, 0);
            long estWarm = Math.max(s.prefreeSegments * 512L, 0);
            long estCold = Math.max(s.validBlocks - estHot - estWarm, 0);
            if (estCold > 0 || estHot > 0) {
                s.hotBlocks = estHot;
                s.warmBlocks = estWarm;
                s.coldBlocks = estCold;
            }
        }

        // Hit ratio
        p = Pattern.compile("[Hh]it\\s*[Rr]atio:\\s*(\\d+(?:\\.\\d+)?)");
        m = p.matcher(content);
        if (m.find()) {
            try { s.hitRatio = Float.parseFloat(m.group(1)); } catch (Exception ignored) {}
        }

        // CP status (e.g. "CP: good" or "CP: corrupted")
        p = Pattern.compile("CP:\\s+(\\w+)");
        m = p.matcher(content);
        if (m.find()) {
            s.cpStatus = m.group(1).trim();
        }

        // Trimmed blocks (e.g. "Trimmed: XXX blocks")
        p = Pattern.compile("[Tt]rimmed:\\s+(\\d+)\\s+blocks?");
        m = p.matcher(content);
        if (m.find()) {
            try { s.trimmedBlocks = Long.parseLong(m.group(1)); } catch (Exception ignored) {}
        }

        p = Pattern.compile("-\\s+Node:\\s+(\\d+)\\s*\\(Inode:\\s+(\\d+)");
        m = p.matcher(content);
        if (m.find()) {
            try {
                s.validNodeCount = Long.parseLong(m.group(1));
                s.validInodeCount = Long.parseLong(m.group(2));
            } catch (Exception ignored) {}
        }

        if (s.totalSegments > 0) {
            s.segmentUsePct = (s.usedSegments * 100f / s.totalSegments);
        }
        int nonFree = s.usedSegments + s.dirtySegments + s.prefreeSegments;
        if (nonFree > 0 || s.freeSegments > 0) {
            int totalKnown = nonFree + s.freeSegments;
            if (totalKnown > 0) {
                s.dirtySegPct = (s.dirtySegments * 100f / totalKnown);
            }
        }
        return s;
    }

    // ==================== Async wrappers ====================

    public static void runSu(final String cmd, final SimpleCallback cb) {
        getExecutor().execute(() -> {
            CmdResult r = exec(new String[]{"su", "-c", cmd}, DEFAULT_TIMEOUT);
            String result = r.success ? (r.out.isEmpty() ? "(success)" : r.out.trim()) : ("ERR: " + r.err.trim());
            sHandler.post(() -> cb.onDone(result));
        });
    }

    public static void runCmd(final String[] cmdArray, final SimpleCallback cb) {
        getExecutor().execute(() -> {
            CmdResult r = exec(cmdArray, DEFAULT_TIMEOUT);
            String result = r.success ? r.out.trim() : ("ERR: " + r.err.trim());
            sHandler.post(() -> cb.onDone(result));
        });
    }

    // ==================== Device detection ====================

    public static void hasF2fsRoot(SimpleCallback cb) {
        getExecutor().execute(() -> {
            StringBuilder sb = new StringBuilder();
            if (BuildConfig.IS_DEMO) {
                sb.append("Root: YES (demo)\n");
                sb.append("F2FS: YES (demo)\n");
                sb.append("HAS_F2FS\n");
                sb.append("HAS_ROOT\n");
                sHandler.post(() -> cb.onDone(sb.toString()));
                return;
            }

            // Reuse singleton's cached results to avoid redundant su calls
            F2fsHelper h = get();
            boolean root = h.hasRoot();
            boolean hasF2fs = h.hasF2fs();
            sb.append("Root: ").append(root ? "YES" : "NO").append("\n");
            sb.append("F2FS: ");
            if (hasF2fs) {
                sb.append("YES\n");
                sb.append(h.getDevicePath()).append("\n");
                sb.append("HAS_F2FS\n");
                if (root) sb.append("HAS_ROOT\n");
            } else {
                sb.append("NO\n");
                CmdResult r = exec(new String[]{"sh", "-c", "df -T /data /sdcard 2>/dev/null || mount | head -5"}, DEFAULT_TIMEOUT);
                sb.append("Current FS:\n").append(r.out);
            }
            sHandler.post(() -> cb.onDone(sb.toString()));
        });
    }

    // ==================== GC operations ====================

    public static final int DIRTY_THRESHOLD = 500;
    /** GC stops (echo 0) when dirty drops below this value */
    public static final int DIRTY_STOP_THRESHOLD = 400;

    public interface GcProgressCallback {
        /** Called at start with initial dirty segment count */
        void onGcStart(int initialDirty);
        /** Called each poll tick with current dirty count, elapsed time */
        void onDirtyUpdate(int dirtySegs, long elapsedMs);
        /** Called when GC completes (dirty == 0 or stalled/flatlined) */
        void onDone(String result, int finalDirty, long totalMs);
    }

    public static void triggerGC(SimpleCallback cb) {
        if (BuildConfig.IS_DEMO) {
            sHandler.postDelayed(() -> cb.onDone("(demo gc triggered)"), 800);
            return;
        }
        F2fsHelper helper = get();
        String devPath = helper.getDevicePath();
        if (devPath == null || devPath.isEmpty()) {
            sHandler.post(() -> cb.onDone("ERR: no F2FS device"));
            return;
        }
        // Validate devPath contains only safe characters (no shell metacharacters)
        if (!devPath.matches("^/sys/fs/f2fs/[a-zA-Z0-9_-]+$")) {
            sHandler.post(() -> cb.onDone("ERR: invalid device path"));
            return;
        }
        runSu("echo 1 > " + devPath + "/gc_urgent", cb);
    }

    /**
     * Stop urgent GC by writing 0 to gc_urgent.
     */
    public static void stopGC(SimpleCallback cb) {
        if (BuildConfig.IS_DEMO) {
            sHandler.postDelayed(() -> cb.onDone("(demo gc stopped)"), 200);
            return;
        }
        F2fsHelper helper = get();
        String devPath = helper.getDevicePath();
        if (devPath == null || devPath.isEmpty()) {
            sHandler.post(() -> cb.onDone("ERR: no device"));
            return;
        }
        if (!devPath.matches("^/sys/fs/f2fs/[a-zA-Z0-9_-]+$")) {
            sHandler.post(() -> cb.onDone("ERR: invalid device path"));
            return;
        }
        runSu("echo 0 > " + devPath + "/gc_urgent", cb);
    }

    /**
     * Start continuous GC: echo 1 to gc_urgent, then poll dirty segments until
     * dirty < DIRTY_STOP_THRESHOLD. Calls onDone when clean, stalled, or on read failure.
     */
    public static void startGCAndMonitor(GcProgressCallback cb) {
        if (BuildConfig.IS_DEMO) {
            int fakeInit = 1200;
            sHandler.post(() -> cb.onGcStart(fakeInit));
            // Simulate dirty dropping over 4 seconds
            sHandler.postDelayed(() -> cb.onDirtyUpdate(900, 1000), 1000);
            sHandler.postDelayed(() -> cb.onDirtyUpdate(500, 2000), 2000);
            sHandler.postDelayed(() -> cb.onDirtyUpdate(350, 3000), 3000);
            sHandler.postDelayed(() -> cb.onDone("(demo gc clean)", 350, 3500L), 4000);
            return;
        }
        getExecutor().execute(() -> {
            F2fsHelper helper = get();
            String devPath = helper.getDevicePath();
            if (devPath == null || devPath.isEmpty()) {
                sHandler.post(() -> cb.onDone("ERR: no F2FS device", 0, 0));
                return;
            }
            if (!devPath.matches("^/sys/fs/f2fs/[a-zA-Z0-9_-]+$")) {
                sHandler.post(() -> cb.onDone("ERR: invalid device path", 0, 0));
                return;
            }

            // Read initial dirty
            int dirtySegs = readDirtySegments();
            long totalMs = 0;
            final int initialDirty = dirtySegs >= 0 ? dirtySegs : 0;
            final long pollIntervalMs = 1500; // poll every 1.5s
            final int stallThreshold = 10; // exit if dirty rises for 10 polls (~15s)

            sHandler.post(() -> cb.onGcStart(initialDirty));

            // If already clean, skip GC entirely
            if (dirtySegs >= 0 && dirtySegs < DIRTY_STOP_THRESHOLD) {
                final int skipDirty = dirtySegs;
                sHandler.post(() -> cb.onDone("Already clean, dirty=" + skipDirty, skipDirty, 0));
                return;
            }

            // Start GC: echo 1 > gc_urgent
            long t0 = System.currentTimeMillis();
            CmdResult r = exec(new String[]{"su", "-c", "echo 1 > " + devPath + "/gc_urgent"}, DEFAULT_TIMEOUT);
            if (!r.success) {
                Log.w(TAG, "Failed to start GC: " + r.err);
                final int failDirty = dirtySegs >= 0 ? dirtySegs : 0;
                sHandler.post(() -> cb.onDone("ERR: gc_urgent failed: " + r.err, failDirty, 0));
                return;
            }

            // Verify gc_urgent is non-zero (system may set values other than 1)
            CmdResult verifyR = exec(new String[]{"su", "-c", "cat " + devPath + "/gc_urgent"}, 5000);
            boolean gcUrgentOk = verifyR.success;
            try {
                int gv = Integer.parseInt(verifyR.out.trim());
                gcUrgentOk = gv != 0;
            } catch (Exception ignored) {}
            Log.d(TAG, "GC started: gc_urgent=" + (gcUrgentOk ? "non-zero (verified)" : "? (verify failed)")
                  + ", initial dirty=" + dirtySegs);

            // Poll dirty until clean, timeout, or stall
            int lastDirty = initialDirty;
            int failCount = 0;
            int cleanConfirmCount = 0;
            int stallCount = 0;         // consecutive polls where dirty >= lastPollDirty
            int flatlineCount = 0;      // consecutive polls where dirty didn't change
            int minDirtySeen = initialDirty;
            boolean wasInterrupted = false;
            try {
                while (true) {
                    Thread.sleep(pollIntervalMs);
                    totalMs = System.currentTimeMillis() - t0;

                    int newDirty = readDirtySegments();
                    if (newDirty < 0) {
                        failCount++;
                        Log.w(TAG, "GC read failed #" + failCount + ", dirty=" + lastDirty);
                        if (failCount > 10) {
                            Log.e(TAG, "Too many read failures, stopping");
                            break;
                        }
                        final int cbDirty1 = lastDirty;
                        final long cbTime1 = totalMs;
                        sHandler.post(() -> cb.onDirtyUpdate(cbDirty1, cbTime1));
                        continue;
                    }
                    failCount = 0;

                    dirtySegs = newDirty;
                    Log.d(TAG, "GC poll[" + (totalMs / 1000) + "s]: dirty=" + dirtySegs
                          + " last=" + lastDirty + " min=" + minDirtySeen
                          + " stall=" + stallCount + " flatline=" + flatlineCount);

                    if (dirtySegs < minDirtySeen) minDirtySeen = dirtySegs;
                    final int cbDirty2 = dirtySegs;
                    final long cbTime2 = totalMs;
                    sHandler.post(() -> cb.onDirtyUpdate(cbDirty2, cbTime2));

                    if (dirtySegs < DIRTY_STOP_THRESHOLD) {
                        cleanConfirmCount++;
                        if (cleanConfirmCount >= 2) {
                            Log.d(TAG, "GC clean confirmed: dirty=" + dirtySegs);
                            break;
                        }
                        Log.d(TAG, "GC clean candidate: dirty=" + dirtySegs);
                        stallCount = 0;
                        flatlineCount = 0;
                    } else {
                        cleanConfirmCount = 0;
                        if (dirtySegs >= lastDirty) {
                            // Dirty stagnated or rose compared to last poll
                            if (dirtySegs > lastDirty) {
                                stallCount++;
                                Log.w(TAG, "GC stall: dirty rose " + (dirtySegs - lastDirty)
                                      + " (#" + stallCount + ")");
                                if (stallCount >= stallThreshold) {
                                    Log.w(TAG, "GC stalled, stopping");
                                    break;
                                }
                            } else {
                                // Exactly equal to last poll
                                flatlineCount++;
                                Log.w(TAG, "GC flatline: dirty unchanged (#" + flatlineCount + ")");
                                if (flatlineCount >= stallThreshold * 2) {
                                    Log.w(TAG, "GC flatlined too long, stopping");
                                    break;
                                }
                            }
                        } else {
                            // Dirty is improving
                            stallCount = 0;
                            flatlineCount = 0;
                        }
                    }
                    lastDirty = dirtySegs;
                }
            } catch (InterruptedException e) {
                Log.w(TAG, "GC monitor interrupted");
                wasInterrupted = true;
                dirtySegs = minDirtySeen;
            }

            // Stop GC: echo 0 > gc_urgent
            long finalTotalMs = System.currentTimeMillis() - t0;
            int finalDirty2 = dirtySegs >= 0 ? dirtySegs : lastDirty;

            // Attempt to stop GC with verification and retry
            boolean gcStopped = false;
            for (int attempt = 0; attempt < 3; attempt++) {
                CmdResult stopR = exec(new String[]{"su", "-c", "echo 0 > " + devPath + "/gc_urgent"}, 5000);
                if (stopR.success) {
                    // Verify gc_urgent is actually 0
                    CmdResult verifyStop = exec(new String[]{"su", "-c", "cat " + devPath + "/gc_urgent"}, 3000);
                    if (verifyStop.success) {
                        try {
                            int gv = Integer.parseInt(verifyStop.out.trim());
                            if (gv == 0) {
                                gcStopped = true;
                                break;
                            }
                        } catch (Exception ignored) {}
                    }
                }
                Log.w(TAG, "GC stop attempt " + (attempt + 1) + " failed, retrying...");
                try { Thread.sleep(500); } catch (InterruptedException ignored) {}
            }
            Log.d(TAG, "GC stopped: " + (gcStopped ? "verified gc_urgent=0" : "STOP FAILED")
                  + ", final dirty=" + dirtySegs);

            String summary;
            boolean exitedClean = (dirtySegs >= 0 && dirtySegs < DIRTY_STOP_THRESHOLD && failCount <= 5);
            if (exitedClean) {
                summary = "GC clean, dirty=" + dirtySegs + " (" + finalTotalMs + "ms)";
            } else if (stallCount >= stallThreshold) {
                summary = "GC stalled (dirty rose), best=" + minDirtySeen + ", final=" + dirtySegs
                          + " (" + finalTotalMs + "ms)";
            } else if (wasInterrupted) {
                summary = "GC interrupted, best=" + minDirtySeen + ", final=" + dirtySegs
                          + " (" + finalTotalMs + "ms)";
            } else {
                summary = "GC stopped, best=" + minDirtySeen + ", final=" + dirtySegs
                          + " (" + finalTotalMs + "ms)";
            }
            sHandler.post(() -> cb.onDone(summary, finalDirty2, finalTotalMs));
        });
    }

    /** Read current dirty segments from sysfs or debugfs. Returns -1 on read failure. */
    private static int readDirtySegments() {
        // Try sysfs first (more reliable on real devices)
        F2fsHelper h = get();
        int sysfsDirty = -1;
        String val = h.readSysFile("dirty_segments");
        try {
            if (val != null) {
                sysfsDirty = Integer.parseInt(val.trim());
            }
        } catch (Exception ignored) {}

        // Retry once if sysfs read failed (GC load may cause transient exec timeout)
        if (sysfsDirty < 0) {
            try { Thread.sleep(200); } catch (InterruptedException ignored) {}
            val = h.readSysFile("dirty_segments");
            try {
                if (val != null) {
                    sysfsDirty = Integer.parseInt(val.trim());
                }
            } catch (Exception ignored) {}
        }

        // Sysfs may transiently report 0 during GC while debugfs still shows dirty > 0.
        // Cross-check with debugfs when sysfs reports 0 to avoid false clean detection.
        if (sysfsDirty == 0) {
            String status = get().readDebugfsStatusCached();
            if (!status.isEmpty()) {
                F2fsStats s = parseDebugfsStatus(status);
                if (s.dirtySegments > 0) {
                    Log.d(TAG, "readDirtySegments: sysfs=0 but debugfs=" + s.dirtySegments
                          + ", using debugfs");
                    return s.dirtySegments;
                }
            }
        }

        // Also cross-check suspiciously low sysfs values during heavy GC.
        // Sysfs may transiently report < DIRTY_STOP_THRESHOLD while debugfs still shows high dirty.
        if (sysfsDirty >= 0 && sysfsDirty < DIRTY_STOP_THRESHOLD) {
            String status = get().readDebugfsStatusCached();
            if (!status.isEmpty()) {
                F2fsStats s = parseDebugfsStatus(status);
                if (s.dirtySegments >= DIRTY_STOP_THRESHOLD) {
                    Log.d(TAG, "readDirtySegments: sysfs=" + sysfsDirty + " but debugfs="
                          + s.dirtySegments + ", using debugfs");
                    return s.dirtySegments;
                }
            }
        }

        if (sysfsDirty >= 0) return sysfsDirty;

        // Fallback: debugfs
        String status = get().readDebugfsStatusCached();
        if (!status.isEmpty()) {
            F2fsStats s = parseDebugfsStatus(status);
            if (s.dirtySegments >= 0) return s.dirtySegments;
        }
        return -1; // read failed
    }

    public static void runSmFstrim(SimpleCallback callback) {
        if (BuildConfig.IS_DEMO) {
            sHandler.postDelayed(() -> callback.onDone("sm fstrim 0 bytes"), 500);
            return;
        }
        getExecutor().execute(() -> {
            CmdResult r = exec(new String[]{"su", "-c", "sm fstrim -a"}, 120000);
            StringBuilder report = new StringBuilder();
            if (r.success) report.append(r.out).append("\n");
            else {
                report.append("sm fstrim -a failed: ").append(r.err)
                      .append("\nfallback to sm fstrim -v...\n");
                r = exec(new String[]{"su", "-c", "sm fstrim -v"}, 60000);
                if (r.success) report.append(r.out); else report.append("ERR: ").append(r.err);
            }
            sHandler.post(() -> callback.onDone(report.toString()));
        });
    }

    // ==================== Log reading ====================

    public static void getAllLogsAsync(SimpleCallback cb) {
        getExecutor().execute(() -> {
            if (BuildConfig.IS_DEMO) {
                sHandler.post(() -> cb.onDone(generateDemoLogData()));
                return;
            }
            // Priority 1: debugfs status (single file with all info)
            String status = readDebugfsStatus();
            if (!status.isEmpty()) {
                sHandler.post(() -> cb.onDone("=== F2FS Debugfs Status ===\n" + status));
                return;
            }
            // Priority 2: sysfs individual files (legacy fallback)
            StringBuilder sb = new StringBuilder();
            CmdResult r = exec(new String[]{"su", "-c", "ls /sys/fs/f2fs/"}, DEFAULT_TIMEOUT);
            if (!r.success || r.out.trim().isEmpty()) {
                sHandler.post(() -> cb.onDone("ERROR: no F2FS device"));
                return;
            }
            String devName = null;
            for (String line : r.out.split("\n")) {
                line = line.trim();
                if (!line.isEmpty() && !"status".equals(line) && line.matches("^[a-zA-Z0-9_]+$")) { devName = line; break; }
            }
            if (devName == null) {
                sHandler.post(() -> cb.onDone("ERROR: cannot determine F2FS device name"));
                return;
            }
            String basePath = "/sys/fs/f2fs/" + devName;
            sb.append("[DEVICE] ").append(basePath).append("\n");
            boolean truncated = false;
            CmdResult lr = exec(new String[]{"su", "-c", "ls " + basePath}, DEFAULT_TIMEOUT);
            if (lr.success && !lr.out.trim().isEmpty()) {
                for (String f : lr.out.trim().split("\\s+")) {
                    f = f.trim();
                    if (f.isEmpty() || "status".equals(f)) continue;
                    // Sanitize: only allow safe sysfs file names
                    if (!f.matches("^[a-zA-Z0-9_.]+$")) continue;
                    CmdResult rf = exec(new String[]{"cat", basePath + "/" + f}, DEFAULT_TIMEOUT);
                    if (rf.success) {
                        sb.append("\n[").append(f).append("]\n");
                        sb.append(rf.out.trim());
                        if (sb.length() > MAX_LOG_SIZE) {
                            sb.append("\n...[LOG TRUNCATED]");
                            truncated = true;
                            break;
                        }
                    }
                }
            }
            if (!truncated) {
                r = exec(new String[]{"su", "-c", "ls /proc/fs/f2fs/"}, DEFAULT_TIMEOUT);
                if (!r.success || r.out.trim().isEmpty()) {
                    r = exec(new String[]{"ls", "/proc/fs/f2fs/"}, DEFAULT_TIMEOUT);
                }
                if (r.success && !r.out.trim().isEmpty()) {
                    sb.append("\n[PROC_FS]");
                    for (String pf : r.out.split("\\s+")) {
                        pf = pf.trim();
                        if (!pf.isEmpty()) {
                            // Sanitize: only allow safe file names
                            if (!pf.matches("^[a-zA-Z0-9_.-]+$")) continue;
                            CmdResult pr = exec(new String[]{"su", "-c", "cat /proc/fs/f2fs/" + pf}, DEFAULT_TIMEOUT);
                            if (!pr.success) {
                                pr = exec(new String[]{"cat", "/proc/fs/f2fs/" + pf}, DEFAULT_TIMEOUT);
                            }
                            sb.append("\n[").append(pf).append("]\n");
                            sb.append(pr.success ? pr.out.trim() : "(unreadable)");
                            if (sb.length() > MAX_LOG_SIZE) {
                                sb.append("\n...[LOG TRUNCATED]");
                                truncated = true;
                                break;
                            }
                        }
                    }
                }
            }
            if (!truncated) {
                r = exec(new String[]{"su", "-c", "dmesg | grep -i f2fs | tail -20"}, DEFAULT_TIMEOUT);
                if (!r.success || r.out.trim().isEmpty()) {
                    r = exec(new String[]{"sh", "-c", "dmesg | grep -i f2fs | tail -20"}, DEFAULT_TIMEOUT);
                }
                if (r.success && !r.out.trim().isEmpty()) sb.append("\n[KERNEL_LOG]\n").append(r.out.trim());
            }
            sHandler.post(() -> cb.onDone(sb.toString()));
        });
    }

    private static String generateDemoLogData() {
        int gc = 12 + sRandom.nextInt(50);
        int valid = 45000 + sRandom.nextInt(5000);
        int dirty = sRandom.nextInt(20);
        int prefree = sRandom.nextInt(10);
        int free = 800 + sRandom.nextInt(200);
        int total = 1024;
        int used = total - dirty - prefree - free;
        if (used < 0) used = total / 2;
        int util = (int)(valid * 100f / 50000);
        return "=====[ partition info(demo). #0, RW, CP: Good ]=====\n"
            + "[SB: 1] [CP: 2] [SIT: 2] [NAT: 8] [SSA: 4] [MAIN: " + total + "(OverProv:64 Resv:16)]\n\n"
            + "Utilization: " + util + "% (" + valid + " valid blocks)\n"
            + "  - Node: 1200 (Inode: 800)\n"
            + "  - Data: " + (valid - 1200) + "\n\n"
            + "Main area: " + total + " segs, 64 secs 1 zones\n"
            + "  - Valid: " + used + "\n"
            + "  - Dirty: " + dirty + "\n"
            + "  - Prefree: " + prefree + "\n"
            + "  - Free: " + free + " (8)\n\n"
            + "CP calls: 5 (BG: 3)\n"
            + "GC calls: " + gc + " (BG: " + (gc/2) + ")\n"
            + "  - data segments : " + (gc*2) + " (" + gc + ")\n"
            + "  - node segments : " + gc + " (" + (gc/2) + ")\n"
            + "Try to move " + (gc*50) + " blocks (BG: " + (gc*25) + ")\n"
            + "  - data blocks : " + (gc*30) + " (" + (gc*15) + ")\n"
            + "  - node blocks : " + (gc*20) + " (" + (gc*10) + ")\n\n"
            + "IPU: 200 blocks\n"
            + "SSR: 500 blocks in 10 segments\n"
            + "LFS: 8000 blocks in 200 segments\n\n"
            + "BDF: 12, avg. vblocks: 256\n\n"
            + "Hot: " + (2000 + sRandom.nextInt(3000)) + " blocks\n"
            + "Warm: " + (5000 + sRandom.nextInt(5000)) + " blocks\n"
            + "Cold: " + (30000 + sRandom.nextInt(10000)) + " blocks\n\n"
            + "Hit ratio: " + (70 + sRandom.nextInt(25)) + "%\n\n"
            + "CP: good\n\n"
            + "Trimmed: " + (gc * 100 + sRandom.nextInt(500)) + " blocks\n\n"
            + "Memory: 2048 KB\n";
    }

    // ==================== Realtime monitor ====================

    public synchronized void startMonitor(MonitorCallback cb) {
        if (mIsMonitoring) return;
        mIsMonitoring = true;
        mMonitorCb = cb;
        // Reset trackers for accurate delta on monitor start
        mLastLifetimeKbytes.set(-1);
        mMonitorTracker.set(-1);
        mMonitorScheduler = Executors.newSingleThreadScheduledExecutor();
        // Use scheduleWithFixedDelay to prevent task accumulation if getAllLogs() takes longer than interval
        mMonitorTask = mMonitorScheduler.scheduleWithFixedDelay(() -> {
            try {
                if (BuildConfig.IS_DEMO) {
                    sHandler.post(() -> {
                        if (mMonitorCb != null) mMonitorCb.onData(generateDemoLogData(), parseDemoStats());
                    });
                    return;
                }
                String data = getAllLogs();
                F2fsStats stats = parseStatsFromString(data);
                sHandler.post(() -> {
                    if (mMonitorCb != null) mMonitorCb.onData(data, stats);
                });
            } catch (Exception e) {
                sHandler.post(() -> {
                    if (mMonitorCb != null) mMonitorCb.onData("Monitor error: " + e.getMessage(), new F2fsStats());
                });
            }
        }, 0, MONITOR_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    public synchronized void stopMonitor() {
        mIsMonitoring = false;
        if (mMonitorTask != null) { mMonitorTask.cancel(false); mMonitorTask = null; }
        if (mMonitorScheduler != null) {
            mMonitorScheduler.shutdownNow();
            mMonitorScheduler = null;
        }
        mMonitorCb = null;
        mMonitorTracker.set(-1);
    }

    public synchronized boolean isMonitoring() { return mIsMonitoring; }

    /** Shutdown the global executor service. Call from Application/Activity onDestroy. */
    public static synchronized void shutdownExecutor() {
        if (sExecutor != null && !sExecutor.isShutdown()) {
            sExecutor.shutdown();
            try {
                if (!sExecutor.awaitTermination(3, TimeUnit.SECONDS)) {
                    sExecutor.shutdownNow();
                }
            } catch (InterruptedException e) {
                sExecutor.shutdownNow();
            }
        }
    }

    /** Read lifetime write kbytes from sysfs */
    private static void readLifetimeWrite(F2fsStats stats) {
        readLifetimeWrite(stats, null);
    }

    /**
     * Read lifetime write kbytes from sysfs.
     * @param tracker if non-null, use this AtomicLong for delta computation instead of the singleton.
     *                This prevents external getStats() calls from interfering with monitor rate tracking.
     */
    private static void readLifetimeWrite(F2fsStats stats, AtomicLong tracker) {
        if (BuildConfig.IS_DEMO) {
            stats.ufsWriteBytes = 1024L * 1024 * 1024 * (10 + sRandom.nextInt(50));
            stats.writeDeltaBytes = 1024L * 1024 * (sRandom.nextInt(10) + 1);
            return;
        }
        F2fsHelper h = get();
        String devPath = h.getDevicePath();

        long kbytes = -1;

        // Try /sys/fs/f2fs/<dev>/lifetime_write_kbytes (if device path known)
        if (devPath != null && !devPath.isEmpty()) {
            String content = h.readSysFile("lifetime_write_kbytes");
            if (content != null && !content.isEmpty() && !content.startsWith("Read failed") && !content.startsWith("No f2fs")) {
                try { kbytes = Long.parseLong(content.trim()); } catch (NumberFormatException ignored) {}
            }
        }

        // Fallback: read directly with device name from mount (works even if mDevicePath is null)
        if (kbytes < 0) {
            CmdResult r = exec(new String[]{"su", "-c", "mount | grep 'type f2fs' | head -1"}, DEFAULT_TIMEOUT);
            if (r.success && !r.out.isEmpty()) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("/dev/(?:block/)?(\\w+)\\s+on").matcher(r.out);
                if (m.find()) {
                    String blockDev = m.group(1);
                    String[] paths = {
                        "/sys/fs/f2fs/" + blockDev + "/lifetime_write_kbytes",
                        "/sys/block/" + blockDev + "/lifetime_write_kbytes"
                    };
                    for (String p : paths) {
                        CmdResult lr = exec(new String[]{"su", "-c", "cat " + p}, 5000);
                        if (!lr.success) lr = exec(new String[]{"cat", p}, 5000);
                        if (lr.success && !lr.out.trim().isEmpty()) {
                            try { kbytes = Long.parseLong(lr.out.trim()); } catch (NumberFormatException ignored) {}
                            if (kbytes >= 0) break;
                        }
                    }
                }
            }
        }

        if (kbytes >= 0) {
            stats.ufsWriteBytes = kbytes * 1024L; // KB -> bytes
            // Compute delta from last read (use provided tracker if available)
            AtomicLong t = (tracker != null) ? tracker : h.mLastLifetimeKbytes;
            long prevKb = t.get();
            if (prevKb >= 0) {
                long deltaKb = kbytes - prevKb;
                if (deltaKb < 0) deltaKb = 0; // counter reset
                stats.writeDeltaBytes = deltaKb * 1024L;
            }
            t.set(kbytes);
            if (stats.writeDeltaBytes > 0) {
                Log.d(TAG, "readLifetimeWrite: " + kbytes + " KB, delta=" + stats.writeDeltaBytes + " bytes");
            }
            return;
        }

        // Last fallback to diskstats (no delta available)
        readUfsStats(stats);
    }

    // ==================== UFS / Block I/O stats ====================

    public static void readUfsStats(F2fsStats stats) {
        if (BuildConfig.IS_DEMO) {
            stats.ufsWriteBytes = 1024L * 1024 * 1024 * (10 + sRandom.nextInt(50));
            stats.ufsReadBytes = stats.ufsWriteBytes / 3;
            stats.ufsWriteSectors = stats.ufsWriteBytes / 512;
            stats.ufsReadSectors = stats.ufsReadBytes / 512;
            stats.ufsIoMs = 3600000 + sRandom.nextInt(86400000);
            stats.uptimeMs = stats.ufsIoMs;
            stats.ufsDevice = "demo";
            return;
        }
        // Try /proc/diskstats first (more reliable)
        String diskData = readProcDiskstats();
        if (!diskData.isEmpty()) {
            parseDiskstats(diskData, stats);
            Log.d(TAG, "readUfsStats: device=" + stats.ufsDevice
                + " writeBytes=" + stats.ufsWriteBytes
                + " readBytes=" + stats.ufsReadBytes
                + " ioMs=" + stats.ufsIoMs);
        } else {
            Log.w(TAG, "readUfsStats: /proc/diskstats empty, trying /sys/class/block fallback");
            readSysBlockStat(stats);
        }
    }

    private static String readProcDiskstats() {
        CmdResult r = exec(new String[]{"cat", "/proc/diskstats"}, DEFAULT_TIMEOUT);
        return r.success && !r.out.trim().isEmpty() ? r.out : "";
    }

    private static void parseDiskstats(String content, F2fsStats s) {
        // /proc/diskstats format:
        // major minor  name  reads_completed  reads_merged sectors_read time_reading writes_completed writes_merged sectors_written time_writes io_in_progress time_ms weighted_time_ms
        // We want: main data partition (usually mmcblk0p12 or sda)
        // Priority order: mmcblk0 > sda > any block device with most writes
        long bestWrites = -1;
        for (String line : content.split("\n")) {
            line = line.trim();
            if (line.isEmpty()) continue;
            String[] parts = line.split("\\s+");
            if (parts.length < 14) continue;
            String devName = parts[2];
            // Skip loop devices, dm devices, ram
            if (devName.startsWith("loop") || devName.startsWith("dm-") || devName.startsWith("ram")) continue;
            try {
                long writesCompleted = Long.parseLong(parts[9]);
                long sectorsWritten = Long.parseLong(parts[11]);
                long timeMs = Long.parseLong(parts[13]);
                // Pick the main data partition (most writes)
                if (sectorsWritten > bestWrites) {
                    bestWrites = sectorsWritten;
                    s.ufsDevice = devName;
                    s.ufsWriteSectors = sectorsWritten * 512;
                    s.ufsWriteBytes = s.ufsWriteSectors; // already in bytes
                    s.ufsIoMs = timeMs;
                    s.ufsReadSectors = Long.parseLong(parts[5]) * 512;
                    s.ufsReadBytes = s.ufsReadSectors;
                }
            } catch (Exception ignored) {}
        }
    }

    private static void readSysBlockStat(F2fsStats s) {
        // Try common device names
        String[] devs = {"mmcblk0", "sda", "nvme0n1"};
        for (String dev : devs) {
            CmdResult r = exec(new String[]{"cat", "/sys/class/block/" + dev + "/stat"}, DEFAULT_TIMEOUT);
            if (r.success) {
                String[] fields = r.out.trim().split("\\s+");
                if (fields.length >= 7) {
                    try {
                        s.ufsDevice = dev;
                        s.ufsReadSectors = Long.parseLong(fields[2]);
                        s.ufsWriteSectors = Long.parseLong(fields[6]);
                        s.ufsReadBytes = s.ufsReadSectors * 512;
                        s.ufsWriteBytes = s.ufsWriteSectors * 512;
                    } catch (Exception ignored) {}
                    break;
                }
            }
        }
    }

    public static void readUptime(F2fsStats stats) {
        if (BuildConfig.IS_DEMO) { stats.uptimeMs = 3600000 + sRandom.nextInt(86400000); return; }
        CmdResult r = exec(new String[]{"cat", "/proc/uptime"}, DEFAULT_TIMEOUT);
        if (r.success && r.out.contains(".")) {
            try {
                String[] parts = r.out.trim().split("\\s+");
                if (parts.length > 0) {
                    double secs = Double.parseDouble(parts[0]);
                    stats.uptimeMs = (long)(secs * 1000);
                }
            } catch (Exception ignored) {}
        }
    }

    // ==================== Stats parsing ====================

    /** Async stats - delivers F2fsStats on main thread */
    public interface StatsCallback { void onStats(F2fsStats stats); }

    public void getStatsAsync(StatsCallback cb) {
        getExecutor().execute(() -> {
            F2fsStats stats = getStats();
            sHandler.post(() -> cb.onStats(stats));
        });
    }

    public F2fsStats getStats() {
        if (BuildConfig.IS_DEMO) return parseDemoStats();
        F2fsStats stats = new F2fsStats();
        if (!hasF2fs()) {
            // Retry device detection (Magisk may need time to initialize after reboot)
            detectDevice();
            if (!hasF2fs()) return stats;
        }

        // Priority 1: debugfs status (single file with all info)
        String status = readDebugfsStatusCached();
        if (!status.isEmpty()) {
            Log.d(TAG, "getStats: debugfs OK, contentLen=" + status.length() + " preview=" + status.substring(0, Math.min(150, status.length())).replace("\n", "|"));
            stats = parseDebugfsStatus(status);
            Log.d(TAG, "getStats: parsed lfsBlocks=" + stats.lfsBlocks + " lfsSegments=" + stats.lfsSegments);
            readLifetimeWrite(stats);
            readUptime(stats);
            return stats;
        }

        // Priority 2: sysfs individual files (legacy fallback)
        String statContent = readSysFile("stat");
        if (isSysfsReadable(statContent)) parseStat(statContent, stats);

        String segInfo = readSysFile("segment_info");
        if (isSysfsReadable(segInfo)) parseSegmentInfo(segInfo, stats);

        if (stats.gcCount == 0) {
            try {
                long bg = Long.parseLong(readSysFile("gc_background_calls").trim());
                long fg = Long.parseLong(readSysFile("gc_foreground_calls").trim());
                stats.gcCount = bg + fg;
            } catch (Exception ignored) {}
        }

        if (stats.validBlocks == 0) {
            try {
                stats.validBlocks = Long.parseLong(readSysFile("avg_vblocks").trim());
            } catch (Exception ignored) {}
        }

        if (stats.discardCount == 0) {
            try {
                stats.discardCount = Long.parseLong(readSysFile("batched_trim_sections").trim());
            } catch (Exception ignored) {}
        }

        try { stats.dirtySegments = Integer.parseInt(readSysFile("dirty_segments").trim()); } catch (Exception ignored) {}
        try { stats.freeSegments = Integer.parseInt(readSysFile("free_segments").trim()); } catch (Exception ignored) {
            try { stats.freeSegments = Integer.parseInt(readSysFile("free_seg").trim()); } catch (Exception ignored2) {}
        }

        if (stats.totalSegments == 0 && stats.freeSegments > 0) {
            try {
                int known = stats.freeSegments + stats.dirtySegments;
                if (known > 0) {
                    if (known <= 512) stats.totalSegments = 1024;
                    else if (known <= 1024) stats.totalSegments = 2048;
                    else if (known <= 2048) stats.totalSegments = 4096;
                    else stats.totalSegments = known + 256;
                    stats.usedSegments = stats.totalSegments - stats.freeSegments;
                }
            } catch (Exception ignored) {}
        }

        if (stats.totalSegments > 0) {
            stats.segmentUsePct = (stats.usedSegments * 100f / stats.totalSegments);
        }
        // Also read write amount and uptime
        readLifetimeWrite(stats);
        readUptime(stats);
        return stats;
    }

    private boolean isSysfsReadable(String content) {
        return content != null && !content.isEmpty()
            && !content.startsWith("Read failed")
            && !content.startsWith("No f2fs");
    }

    private F2fsStats parseDemoStats() {
        F2fsStats s = new F2fsStats();
        s.gcCount = 12 + sRandom.nextInt(50);
        s.validBlocks = 45000 + sRandom.nextInt(5000);
        s.discardCount = 300 + sRandom.nextInt(100);
        s.dirtySegments = sRandom.nextInt(20);
        s.freeSegments = 800 + sRandom.nextInt(200);
        s.prefreeSegments = sRandom.nextInt(10);
        s.totalSegments = 1024;
        s.usedSegments = s.totalSegments - s.freeSegments;
        s.segmentUsePct = s.totalSegments > 0 ? (s.usedSegments * 100f / s.totalSegments) : 0;
        // UFS I/O demo data (10~60 GB written)
        s.ufsWriteBytes = 1024L * 1024 * 1024 * (10 + sRandom.nextInt(50));
        s.ufsReadBytes = s.ufsWriteBytes / 3;
        s.ufsWriteSectors = s.ufsWriteBytes / 512;
        s.ufsReadSectors = s.ufsReadBytes / 512;
        s.ufsIoMs = 3600000L + sRandom.nextInt(86400000);
        s.uptimeMs = s.ufsIoMs;
        s.utilizationPct = s.validBlocks * 100f / 50000f;
        s.bdf = sRandom.nextInt(40);
        s.avgVblocks = 100 + sRandom.nextInt(200);
        s.cpCount = 5 + sRandom.nextInt(30);
        s.bgCpCount = s.cpCount / 2;
        s.memoryKb = 2048 + sRandom.nextInt(4096);
        s.hotBlocks = 2000 + sRandom.nextInt(3000);
        s.warmBlocks = 5000 + sRandom.nextInt(5000);
        s.coldBlocks = 30000 + sRandom.nextInt(10000);
        s.hitRatio = 70 + sRandom.nextInt(25);
        s.cpStatus = "good";
        s.trimmedBlocks = 1000 + sRandom.nextInt(2000);
        // SSR sync recovery data
        s.ssrBlocks = 300 + sRandom.nextInt(300);
        s.ssrSegments = 5 + sRandom.nextInt(15);
        // LFS structured write data
        s.lfsBlocks = 5000 + sRandom.nextInt(5000);
        s.lfsSegments = 150 + sRandom.nextInt(150);
        // Compute dirty percentage
        int nonFree = s.usedSegments + s.dirtySegments + s.prefreeSegments;
        int totalKnown = nonFree + s.freeSegments;
        if (totalKnown > 0) {
            s.dirtySegPct = (s.dirtySegments * 100f / totalKnown);
        }
        // Simulate write delta (1~10 MB in 2s interval)
        s.writeDeltaBytes = 1024L * 1024 * (1 + sRandom.nextInt(10));
        return s;
    }

    private F2fsStats parseStatsFromString(String raw) {
        // If raw looks like debugfs status format, use full parser
        F2fsStats s;
        if (raw != null && raw.contains("Utilization:") && raw.contains("Main area:")) {
            s = parseDebugfsStatus(raw);
        } else {
            s = new F2fsStats();
            parseStat(raw, s);
            parseSegmentInfo(raw, s);
            Pattern dp = Pattern.compile("(?:dirty_segments|dirty).*?[:=]?\\s*(\\d+)", Pattern.CASE_INSENSITIVE);
            Matcher m = dp.matcher(raw);
            if (m.find()) try { s.dirtySegments = Integer.parseInt(m.group(1)); } catch (Exception ignored) {}
            Pattern fp = Pattern.compile("(?:free_seg|free).*?[:=]?\\s*(\\d+)", Pattern.CASE_INSENSITIVE);
            m = fp.matcher(raw);
            if (m.find()) try { s.freeSegments = Integer.parseInt(m.group(1)); } catch (Exception ignored) {}

            if (s.gcCount == 0) {
                Pattern gp = Pattern.compile("(?:gc_background_calls|gc_calls).*?[:=]?\\s*(\\d+)", Pattern.CASE_INSENSITIVE);
                m = gp.matcher(raw);
                if (m.find()) try { s.gcCount = Long.parseLong(m.group(1)); } catch (Exception ignored) {}
            }
            if (s.validBlocks == 0) {
                Pattern vp = Pattern.compile("(?:avg_vblocks|valid_blocks).*?[:=]?\\s*(\\d+)", Pattern.CASE_INSENSITIVE);
                m = vp.matcher(raw);
                if (m.find()) try { s.validBlocks = Long.parseLong(m.group(1)); } catch (Exception ignored) {}
            }
        }
        // Always read write amount and uptime (needed for monitor)
        if (!BuildConfig.IS_DEMO) {
            readLifetimeWrite(s, mMonitorTracker);
            readUptime(s);
        }
        return s;
    }

    private void parseStat(String content, F2fsStats s) {
        if (content == null) return;
        for (String line : content.split("\n")) {
            if (line.contains(":")) {
                String[] parts = line.split(":", 2);
                if (parts.length < 2) continue;
                String key = parts[0].trim().toLowerCase();
                String val = parts[1].trim();
                try {
                    if (key.contains("gc") && key.contains("count")) s.gcCount = Long.parseLong(val);
                    else if (key.contains("valid") && key.contains("block")) s.validBlocks = Long.parseLong(val);
                    else if (key.contains("discard")) s.discardCount = Long.parseLong(val);
                } catch (NumberFormatException ignored) {}
            }
        }
    }

    private void parseSegmentInfo(String content, F2fsStats s) {
        if (content == null) return;
        Pattern p = Pattern.compile("(\\d+)\\s*/\\s*(\\d+)");
        Matcher m = p.matcher(content);
        if (m.find()) {
            try { s.usedSegments = Integer.parseInt(m.group(1)); s.totalSegments = Integer.parseInt(m.group(2)); }
            catch (Exception ignored) {}
        }
        s.segmentUsePct = s.totalSegments > 0 ? (s.usedSegments * 100f / s.totalSegments) : 0;
    }

    // ==================== Internal ====================

    private void checkRoot() {
        if (BuildConfig.IS_DEMO) { mHasRoot = true; return; }
        CmdResult r = exec(new String[]{"su", "-c", "id"}, DEFAULT_TIMEOUT);
        if (r.success && r.out.contains("uid=0")) { mHasRoot = true; return; }
        // removed broken cat /proc/1/status check
        mHasRoot = false;
    }

    private void detectDevice() {
        if (BuildConfig.IS_DEMO) { mDevicePath = "/sys/fs/f2fs/demo0"; return; }
        CmdResult r = exec(new String[]{"su", "-c", "ls /sys/fs/f2fs/"}, DEFAULT_TIMEOUT);
        if (r.success && !r.out.trim().isEmpty()) {
            for (String line : r.out.split("\n")) {
                line = line.trim();
                // Skip known non-device entries: status (global), features (global flags)
                if (!line.isEmpty() && line.matches("^[a-zA-Z0-9]+$")
                    && !"status".equals(line) && !"features".equals(line)) {
                    // Verify this is a real F2FS device: it must have gc_urgent file
                    CmdResult vr = exec(new String[]{"su", "-c",
                        "test -f /sys/fs/f2fs/" + line + "/gc_urgent && echo OK"}, 5000);
                    if (vr.success && vr.out.trim().contains("OK")) {
                        mDevicePath = "/sys/fs/f2fs/" + line;
                        // Clear debugfs cache so next read gets fresh data (fixes stale cache after reboot)
                        mCachedDebugfsStatus = "";
                        mCachedDebugfsTime = 0;
                        return;
                    }
                }
            }
        }
        // Fallback: parse device name from mount output
        r = exec(new String[]{"sh", "-c", "mount | grep f2fs | head -1"}, DEFAULT_TIMEOUT);
        if (r.success && !r.out.isEmpty()) {
            String devName = null;
            // Try simple path first: /dev/block/sda17 or /dev/sda
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("/dev/(?:block/)?(\\w+)\\s+on\\s+/\\S+\\s+type\\s+f2fs").matcher(r.out);
            if (m.find()) {
                devName = m.group(1);
                m = java.util.regex.Pattern.compile("^([a-zA-Z]+)\\d*$").matcher(devName);
                if (m.find()) devName = m.group(1);
            }
            // If simple match failed (e.g. /dev/block/bootdevice/by-name/userdata),
            // resolve the block device via /sys/block/ symlinks
            if (devName == null) {
                m = java.util.regex.Pattern.compile("^(\\S+)\\s+on\\s+").matcher(r.out);
                if (m.find()) {
                    String blkPath = m.group(1);
                    CmdResult rr = exec(new String[]{"su", "-c",
                        "realpath " + blkPath + " 2>/dev/null || readlink -f " + blkPath + " 2>/dev/null"}, DEFAULT_TIMEOUT);
                    if (rr.success && !rr.out.trim().isEmpty()) {
                        String real = rr.out.trim();
                        // /dev/block/sda17 -> sda
                        java.util.regex.Matcher mm = java.util.regex.Pattern.compile("/([a-zA-Z]+)\\d*$").matcher(real);
                        if (mm.find()) devName = mm.group(1);
                    }
                }
            }
            if (devName != null && !devName.isEmpty()) {
                mDevicePath = "/sys/fs/f2fs/" + devName;
                // Clear debugfs cache so next read gets fresh data
                mCachedDebugfsStatus = "";
                mCachedDebugfsTime = 0;
                return;
            }
            // Last resort: try su ls to get sysfs device entries directly
            r = exec(new String[]{"su", "-c", "ls /sys/fs/f2fs/"}, DEFAULT_TIMEOUT);
            if (r.success) {
                for (String line : r.out.split("\n")) {
                    line = line.trim();
                    if (!line.isEmpty() && line.matches("^[a-zA-Z0-9]+$")
                        && !"status".equals(line) && !"features".equals(line)) {
                        CmdResult vr = exec(new String[]{"su", "-c",
                            "test -f /sys/fs/f2fs/" + line + "/gc_urgent && echo OK"}, 5000);
                        if (vr.success && vr.out.trim().contains("OK")) {
                            mDevicePath = "/sys/fs/f2fs/" + line;
                            // Clear debugfs cache so next read gets fresh data
                            mCachedDebugfsStatus = "";
                            mCachedDebugfsTime = 0;
                            return;
                        }
                    }
                }
            }
        }
    }

    public String readSysFile(String relativePath) {
        if (mDevicePath == null) return "No f2fs device found";
        // Whitelist: only allow alphanumeric, underscore, hyphen, dot
        if (!relativePath.matches("^[a-zA-Z0-9_.-]+$")) {
            return "Read failed: invalid path";
        }
        CmdResult r = exec(new String[]{"su", "-c", "cat " + mDevicePath + "/" + relativePath}, DEFAULT_TIMEOUT);
        if (!r.success) {
            // Fallback without su (some sysfs files are world-readable)
            r = exec(new String[]{"cat", mDevicePath + "/" + relativePath}, DEFAULT_TIMEOUT);
        }
        return r.success ? r.out : "Read failed: " + r.err;
    }

    public String getAllLogs() {
        if (!hasF2fs()) {
            detectDevice(); // Retry after reboot
            if (!hasF2fs()) return "No F2FS detected.\nEnsure root access and F2FS filesystem.";
        }
        if (BuildConfig.IS_DEMO) return generateDemoLogData();

        String status = readDebugfsStatusCached();
        if (!status.isEmpty()) {
            return "=== F2FS Debugfs Status ===\n" + status;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("=== F2FS Device ===\n").append(mDevicePath).append("\n\n");
        String[] files = {"stat","segment_info","gc_urgent","victim_segmap","dirty_segments"};
        for (String f : files) {
            sb.append("=== ").append(f).append(" ===\n").append(readSysFile(f)).append("\n\n");
        }
        return sb.toString();
    }

    public static long parseTrimBytes(String output) {
        if (output == null || output.isEmpty()) return 0;
        // Try "XXX bytes" pattern first
        Pattern p = Pattern.compile("(\\d+)\\s+bytes?");
        Matcher m = p.matcher(output);
        if (m.find()) {
            try { return Long.parseLong(m.group(1)); } catch (NumberFormatException ignored) {}
        }
        // Try "XXX KB/MB/GB" pattern
        p = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*(KB|MB|GB)", Pattern.CASE_INSENSITIVE);
        m = p.matcher(output);
        if (m.find()) {
            try {
                double val = Double.parseDouble(m.group(1));
                String unit = m.group(2).toUpperCase();
                if ("GB".equals(unit)) return (long)(val * 1024 * 1024 * 1024);
                if ("MB".equals(unit)) return (long)(val * 1024 * 1024);
                if ("KB".equals(unit)) return (long)(val * 1024);
            } catch (NumberFormatException ignored) {}
        }
        return 0;
    }
}
