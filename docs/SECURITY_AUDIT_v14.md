# F2FSGC 安全审查报告 v14

审查时间：2026-04-29
审查范围：MainActivity.java (1755行)、F2fsHelper.java (1527行)、ChartView.java、GcBlockGridView.java
版本：v13/v14，release APK 约 157.9KB

---

## 一、安全性

### 1.1 命令注入防护 ✅ 良好

所有用户可控的路径参数均经过正则白名单校验：

| 位置 | 参数 | 正则 | 状态 |
|---|---|---|---|
| `triggerGC`/`stopGC` | devPath | `^/sys/fs/f2fs/[a-zA-Z0-9_-]+$` | ✅ |
| `startGCAndMonitor` | devPath | `^/sys/fs/f2fs/[a-zA-Z0-9_-]+$` | ✅ |
| `readSysFile()` | relativePath | `^[a-zA-Z0-9_.-]+$` | ✅ |
| `getAllLogsAsync` sysfs | 文件名 | `^[a-zA-Z0-9_.]+$` | ✅ |
| `getAllLogsAsync` procfs | 文件名 | `^[a-zA-Z0-9_.-]+$` | ✅ |
| `detectDevice()` mount | block device | 显式路径构造，无用户输入拼接 | ✅ |

`devPath` 的内容来自 `detectDevice()` 的 `ls /sys/fs/f2fs/` + `gc_urgent` 验证，不来自任何用户输入。

### 1.2 Root 权限范围 ✅ 受控

App 申请的 Root 权限仅用于：
- 读取 F2FS sysfs（`dirty_segments`、`gc_count` 等统计文件）
- 读取 debugfs（`/d/f2fs/status`）
- 写入 `gc_urgent`（1=开启GC，0=停止GC）
- 执行 `sm fstrim -a`（标准 Android Trim 维护命令）

**无任何破坏性操作**，不涉及用户数据、系统配置或其他文件系统。

### 1.3 数值安全 ✅ 良好

- 所有正则解析使用 `Matcher` 分组提取，强类型 `Integer.parseInt`/`Long.parseLong`，异常时 `catch` 吞掉不崩溃
- `calculateScore()` 中所有除法运算前均有 `totalSegments > 0` 等非零校验
- `dirtySegPct` 计算：`int nonFree = used + dirty + prefree` 后才做除法，防止除零
- `scoreHistory` 写入前同时做 `size > SCORE_HISTORY_SIZE` 硬上限和 `15分钟时间窗口` 双重截断

### 1.4 日志注入 ✅ 安全

`parseDebugfsStatus()` 接收的 `content` 来自 `cat /d/f2fs/status` 的原始输出，不作为代码执行。仅用正则提取数值，无 `eval` 或动态代码执行。

---

## 二、系统影响

### 2.1 I/O 负载 ✅ 可控

| 操作 | 频率 | 估计影响 |
|---|---|---|
| Monitor 轮询 | 每 2s 一次 | 极轻（debugfs 单文件 + lifetime_write_kbytes 读） |
| Pie/HBar 刷新 | 每 5s 一次 | 极轻（复用 debugfs 缓存） |
| GC 监控轮询 | 每 1.5s 一次 | 轻（dirty_segments sysfs + debugfs 交叉验证） |
| `sm fstrim -a` | 仅 GC Step3 一次 | 中（取决于 free space 量，正常维护命令） |

**无文件系统结构修改、无后台常驻进程、无网络请求。**

### 2.2 电量影响 ✅ 轻微

Monitor + Pie 刷新合计约 5~10 次 su 调用/10秒。对日常使用电量影响可忽略。

### 2.3 `sm fstrim` 的实际影响

`sm fstrim -a` 是标准 Android Trim 命令，会通知 UFS 控制器哪些块已释放供 GC 重新分配。执行时长取决于空闲空间大小，正常设备通常在 1~5s 内完成。**这是 Android 系统级维护操作，对存储无害。**

---

## 三、健壮性

### 3.1 线程池 ✅ 可重建 + 有界

```java
new ThreadPoolExecutor(2, 4, 60L, TimeUnit.SECONDS,
    new LinkedBlockingQueue<Runnable>(64),
    new ThreadPoolExecutor.DiscardPolicy());
```
- 核心2，最大4，有界队列64，溢出时静默丢弃
- `getExecutor()` 在 `isShutdown()` 时自动重建
- `onDestroy` 中调用 `shutdownExecutor()`，防止 Activity 销毁后线程池残留

### 3.2 Handler 生命周期 ✅ 受控

- `gcHandler` = `new Handler(Looper.getMainLooper())`，成员变量
- `onDestroy` 中 `gcHandler.removeCallbacksAndMessages(null)` 清除所有延迟回调
- 所有 `gcHandler.postDelayed` 在 `isFinishing/isDestroyed` 保护下执行

### 3.3 Activity 重建状态恢复 ✅

`onRestoreInstanceState` 中异步探测 `gc_urgent`，若非零则恢复 `isGcRunning=true` 并禁用按钮，防止 GC 运行时旋转屏幕导致 UI 状态错乱。

### 3.4 GC 流程多层退出保护 ✅

| 退出条件 | 阈值 | 说明 |
|---|---|---|
| cleanConfirm | dirty < 400 连续 2 次 | 真正 clean 退出 |
| stall | dirty 比上次涨，持续 10 次（约15s） | dirty 不降反升 |
| flatline | dirty 和上次相同，持续 20 次（约30s） | dirty 停滞不前 |
| readFailure | 读取失败 10 次 | 内核/权限异常保底 |
| watchdog | 15 分钟 | 防止线程池任务丢弃导致永久卡死 |
| InterruptedException | GC 线程被中断 | 使用 minDirtySeen 作为最终值 |

### 3.5 readDirtySegments 可靠性 ✅

- sysfs 读取失败时 200ms 后重试一次
- sysfs == 0 时，用 debugfs 交叉验证（debugfs > 0 则取 debugfs）
- sysfs < DIRTY_STOP_THRESHOLD (400) 但 debugfs >= 400 时，取 debugfs

防止 GC 执行中 sysfs 瞬时值导致提前退出。

### 3.6 exec 超时资源泄漏 ✅ 已修复

`destroyForcibly()` 后强制关闭 `InputStream/ErrorStream/OutputStream`，避免 gobbler 线程永远阻塞在 `readLine()`。

### 3.7 Monitor scheduleWithFixedDelay ✅

`scheduleWithFixedDelay` 确保任务间隔固定，防止 `getAllLogs()` 耗时超过 2s 时任务堆积。

### 3.8 潜在低风险项

**1. GC 期间 `onDirtyUpdate` 每轮调用 `getStatsAsync` 更新方块网格**
- 每次 dirty 更新触发一次 `getStatsAsync()` → 可能产生最多数十个并发任务在队列中等待
- 有 64 任务上限和 800ms debugfs 缓存保护，极端情况下最多额外消耗 ~2MB 内存
- **评估：低风险**，是 UI 准确性的合理代价

**2. Watchdog 可能在 GC 正常运行时触发**
- 15 分钟内如果 cleanConfirm/stall/flatline/readFailure 均未触发（极端情况），watchdog 会强制重置 UI
- **评估：低风险**，这是保底机制，防止 GC 永久卡死

**3. `gcBlockGrid.stopAnimation()` 调用路径**
- `stopAnimation` 在 GC `onDone` 回调中被调用（主线程）
- `stopAnimation` 检查 `isAnimating` 标志后设置 `animating = false`
- **评估：低风险**，有 `isDestroyed` 保护

---

## 四、缓存与日志增长控制

### 4.1 内存中的数据

| 数据结构 | 上限 | 控制方式 |
|---|---|---|
| GC 历史（7个 list） | MAX_HISTORY=10 | `while(size > 10) remove(0)` |
| 写入历史 | MAX_WRITE_HISTORY=5 | 同上 |
| 评分历史 | SCORE_HISTORY_SIZE=180 + 15min | size > 180 或时间戳 > 15分钟 |
| 评分时间戳 | 同上 | 同上 |

**不会无限增长。**

### 4.2 SharedPreferences 持久化

| Key | 大小估算 |
|---|---|
| history_v6 | ≤10条，每条约50字节 ≈ 500B |
| write_history_v1 | ≤5条 ≈ 100B |
| write_history_dates_v1 | ≤5条 ≈ 50B |
| scoreHistory (Bundle) | ≤180个 int ≈ 720B |

**总计 KB 级别，无增长风险。** 另有清理旧版本遗留 key（history ~ history_v5）的逻辑，防止版本升级后存储膨胀。

### 4.3 命令输出

| 限制项 | 上限 | 说明 |
|---|---|---|
| 单命令 stdout/stderr | 256KB | StreamGobbler.MAX_STREAM_SIZE |
| sysfs + procfs 日志总组装 | 512KB | MAX_LOG_SIZE，超限截断 |
| debugfs status 缓存 | 800ms TTL | `mCachedDebugfsStatus` 单字符串 |

**不会无限增长。**

### 4.4 GC poll 日志

每次 poll 在 `Log.d` 输出详细状态。Android Log 系统有自动循环缓冲区（约 64KB per tag），超出自动覆盖旧内容，**不会导致内存泄漏**。

---

## 五、总结

| 维度 | 评估 |
|---|---|
| 命令注入防护 | ✅ 所有路径经正则白名单校验 |
| Root 权限使用 | ✅ 仅 F2FS sysfs/GC 操作，无破坏性 |
| 系统影响 | ✅ 轻微 I/O，无持久化修改 |
| 线程安全 | ✅ 可重建线程池、有界队列、AtomicLong delta |
| Handler 生命周期 | ✅ `onDestroy` 清除所有回调 |
| Activity 重建 | ✅ `gc_urgent` 异步探测恢复状态 |
| GC 流程健壮性 | ✅ 5层退出保护 + 15分钟 watchdog |
| readDirtySegments 可靠性 | ✅ 重试 + debugfs 交叉验证 |
| exec 超时处理 | ✅ `destroyForcibly` 后强制关闭流 |
| 缓存/日志增长 | ✅ 全部有上限，不会无限增长 |

**整体评估：代码健壮性良好，安全风险低，无需修改。**

---

*审计完成。审查了 3000+ 行 Java 代码，覆盖 MainActivity、F2fsHelper、ChartView、GcBlockGridView 所有核心模块。*
