# F2FSGC v10.0 安全与健壮性审计报告

**审计日期**: 2026-05-07
**审计范围**: 全部 Java 源码 (MainActivity.java, F2fsHelper.java, ChartView.java, GcBlockGridView.java, BuildConfig.java), AndroidManifest.xml, build_apk_simple.py
**审计重点**: Root 权限安全、系统影响、缓存/日志无限增长、代码健壮性

---

## 1. 执行摘要

| 维度 | 评级 | 说明 |
|------|------|------|
| Root 权限安全 | **良好** | 所有 sysfs 路径均经过正则白名单验证，命令执行有超时保护，StreamGobbler 有输出上限 |
| 系统影响 | **中等风险** | GC + fstrim 会显著增加 I/O 负载和 CPU 占用，长时间运行耗电；已配置 15min watchdog |
| 缓存/日志增长 | **可控** | SharedPreferences 历史数据有上限 (10/5/180)，日志读取有 256KB/512KB 截断，线程池有界队列 (64) |
| 代码健壮性 | **良好** | Activity 生命周期保护完善，configChanges 防止重建，恢复轮询器已修复 |

**本次修复的问题**: 3 项 (见第 4 节)

---

## 2. Root 权限安全分析

### 2.1 命令执行路径

App 通过 `F2fsHelper.exec()` 执行 `su -c "..."` 命令。所有涉及 root 的操作集中在 `F2fsHelper` 中。

**已验证的安全措施**:
- `devPath` 正则验证: `^/sys/fs/f2fs/[a-zA-Z0-9_-]+$` (triggerGC/stopGC)
- `readSysFile()` 的 `relativePath` 白名单: `^[a-zA-Z0-9_.-]+$`
- `getAllLogsAsync()` 的 sysfs 文件名 sanitize: `^[a-zA-Z0-9_.]+$`
- `StreamGobbler` 输出上限: 256KB (exec 输出) + 512KB (日志组装)
- `exec()` 超时: 默认 15s，超时后 `destroyForcibly()` + 强制关闭所有流

### 2.2 gc_urgent 写入安全

| 操作 | 值 | 路径验证 | 风险 |
|------|-----|----------|------|
| 启动 GC | `echo 1 > .../gc_urgent` | 是 | 低 (标准 F2FS 调优接口) |
| 停止 GC | `echo 0 > .../gc_urgent` | 是 | 低 |
| 轮询状态 | `cat .../gc_urgent` | 是 | 无 |

`gc_urgent` 是内核公开的标准调优节点，写入 0/1 是正常操作，不会导致文件系统损坏。

### 2.3 修复: runSu() API 注入隐患 (P2)

**原问题**: `runSu(String[] cmdArray, ...)` 将数组元素用空格拼接成命令字符串。如果未来调用方传入包含 `;`、`|` 等特殊字符的元素，可能导致命令注入。

**修复**: 将签名改为 `runSu(String cmd, ...)`，接受单个完整命令字符串，消除拼接逻辑。同时更新了所有调用方 (MainActivity + F2fsHelper 共 5 处)。

---

## 3. 系统影响评估

### 3.1 GC 执行对系统的影响

三步 GC 流程: `sync` -> `gc_urgent` -> `sm fstrim -a`

| 阶段 | 持续时间 | I/O 影响 | CPU 影响 | 电池影响 |
|------|----------|----------|----------|----------|
| sync | 100ms~2s | 高 (刷写缓存) | 低 | 低 |
| gc_urgent | 10s~数分钟 (取决于 dirty 量) | 极高 (持续读写) | 中~高 | 中 (FLAG_KEEP_SCREEN_ON) |
| sm fstrim -a | 10s~数分钟 | 高 (TRIM) | 低 | 中 |

**总体风险**: 中。GC 期间系统可能出现短暂卡顿，但这是 F2FS GC 的固有特性。App 本身不会损坏数据。

### 3.2 后台轮询开销

- `startGcRestorePoller`: 每 2s 轮询 `gc_urgent` + dirty — 开销极低
- `pieRefreshRunnable`: 每 5s 更新饼图和 HBar — 开销极低
- `startGCAndMonitor`: 每 1.5s 读取 dirty_segments — 开销极低

### 3.3 资源保护

- `FLAG_KEEP_SCREEN_ON`: GC 和 Monitor 期间保持屏幕常亮，增加耗电。已在 `onDestroy()` / `stopMonitor()` / GC 完成时清除。
- **15 分钟 watchdog**: 如果 GC 流程因异常卡住，15 分钟后 UI 层强制重置，避免 `isGcRunning` 永久为 true。

---

## 4. 缓存与日志增长风险评估

### 4.1 SharedPreferences 存储

| 数据 | Key | 上限 | 清理策略 |
|------|-----|------|----------|
| GC 历史 | `history_v6` | MAX_HISTORY=10 | 超出时 remove(0)，加载时防御性 trim |
| 写入历史 | `write_history_v1` | MAX_WRITE_HISTORY=5 | 同上 |
| 旧版本 key | `history_v2~v5` 等 | N/A | `loadHistoryFromPrefs()` 中显式 remove |
| 评分历史 | 内存 `scoreHistory` | SCORE_HISTORY_SIZE=180 | 双保险: 数量上限 + 15min 时间窗口 |

**结论**: 不会无限增长。

### 4.2 日志读取上限

- `StreamGobbler.MAX_STREAM_SIZE = 256KB` — exec 命令输出截断
- `F2fsHelper.MAX_LOG_SIZE = 512KB` — `getAllLogsAsync()` 组装日志截断
- `readDebugfsStatusCached()` — 800ms 缓存 TTL，减少重复 su 调用

**结论**: 不会无限增长。

### 4.3 线程池

- `ThreadPoolExecutor`: core=2, max=4, 队列上限=64, DiscardPolicy
- 任务堆积超过 64 时新任务被丢弃，不会 OOM
- `getExecutor()` 在 `isShutdown()` 时自动重建

**结论**: 不会无限增长。

### 4.4 内存泄漏风险

| 潜在泄漏点 | 状态 | 说明 |
|-----------|------|------|
| `pieRefreshHandler` | **已保护** | `onPause()/onDestroy()` 中 `removeCallbacks()` |
| `gcHandler` | **已保护** | `onDestroy()` 中 `removeCallbacksAndMessages(null)` |
| `mProgressAnimator` | **已修复** | `onDestroy()` 中新增 `cancel()` + null |
| `mGcRestorePoller` | **已保护** | `gcHandler.removeCallbacksAndMessages(null)` 覆盖 |
| `mGcWatchdog` | **已保护** | `onDestroy()` 中显式 `removeCallbacks()` |
| Monitor callback | **已保护** | 回调中检查 `isFinishing() || isDestroyed()` |
| `GcBlockGridView.animator` | **已保护** | `onDetachedFromWindow()` 中 `stopAnimation()` |

---

## 5. 代码健壮性评估

### 5.1 Activity 生命周期

- `android:configChanges="orientation|screenSize|keyboardHidden|smallestScreenSize"` — 防止旋转重建
- `onRestoreInstanceState()` — 异步探测 `gc_urgent` 恢复 GC 状态
- **修复 P1**: `onRestoreInstanceState` 中新增"检测期间禁用按钮"逻辑，防止竞态重复触发 GC
- **修复 P1**: `onRestoreInstanceState` 中恢复 GC 状态时重新 arm watchdog (15min)

### 5.2 GC 流程健壮性

- `startGCAndMonitor()`: 一次性 `echo 1`，后台轮询 dirty，降到 400 以下才 `echo 0`
- stall 检测: dirty 连续 10 次上升则退出 (约 15s)
- flatline 检测: dirty 连续 20 次不变则退出 (约 30s)
- 停止 GC 时带验证 + 3 次重试
- `readDirtySegments()`: sysfs=0 时交叉验证 debugfs，防止误判

### 5.3 网络/外部依赖

- **无网络权限**，无第三方库，纯离线工具
- 不访问互联网，无隐私泄露风险

---

## 6. 本次修复详情

### 修复 1: runSu() API 注入隐患 (P2)
- **文件**: `F2fsHelper.java`
- **变更**: `runSu(String[] cmdArray, ...)` -> `runSu(String cmd, ...)`
- **影响**: 消除数组拼接导致的潜在命令注入风险

### 修复 2: onRestoreInstanceState 竞态条件 (P1)
- **文件**: `MainActivity.java`
- **变更**: 检测开始前禁用 GC 按钮，检测完成后若 GC 未运行则恢复按钮
- **影响**: 防止 Activity 重建后用户重复点击触发 GC

### 修复 3: mProgressAnimator 内存泄漏 (P1)
- **文件**: `MainActivity.java`
- **变更**: `onDestroy()` 中新增 `mProgressAnimator.cancel()` + null
- **影响**: 防止 Activity 销毁后 ObjectAnimator 持有引用

### 修复 4: 恢复状态缺少 watchdog (P1)
- **文件**: `MainActivity.java`
- **变更**: `onRestoreInstanceState` 中恢复 GC 状态时重新设置 15min watchdog
- **影响**: 防止重建后 GC 永久卡住无超时保护

---

## 7. 残留建议 (非紧急)

1. **GC 线程无法被外部中断**: `startGCAndMonitor()` 在线程池中运行，watchdog 只能重置 UI 状态，无法中断后台线程。建议添加 `volatile boolean gcStopRequested` 标志，GC 轮询中检查并提前退出。

2. **F2fsHelper 单例与 Monitor 状态**: `F2fsHelper` 是单例，`mIsMonitoring` 是实例变量。如果 Activity A 启动 monitor 后崩溃，Activity B 无法自动恢复 monitor。建议将 monitor 状态持久化到 SharedPreferences。

3. **addLogItemRow 频繁创建 View**: 每次点击 `[LOG]` 都会创建大量 LinearLayout/TextView，建议改为 RecyclerView 或 ViewPool 复用。

4. **strings.xml 包含中文**: 构建脚本已使用 `-encoding UTF-8`，但 javac `-source 11` 下 Java 源文件中的非 ASCII 字符可能导致编译错误。建议保持 Java 源文件纯 ASCII，中文只放在 `strings.xml` 中。

---

## 8. 总结

F2FSGC v10.0 的整体安全性和健壮性处于**良好水平**。Root 权限使用谨慎，所有路径均经过验证，有完善的超时和上限控制。本次修复消除了 3 个 P1/P2 级问题，剩余建议为非紧急优化项。
