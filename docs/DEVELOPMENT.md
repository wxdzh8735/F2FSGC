# F2FSGC v7.0 - F2FS 垃圾回收实时监控工具

> **完整开发文档** — 接手即可上手，包含架构、构建、部署、测试全流程

---

## 目录

1. [项目概述](#1-项目概述)
2. [技术栈与依赖](#2-技术栈与依赖)
3. [项目结构](#3-项目结构)
4. [核心模块详解](#4-核心模块详解)
5. [构建指南（从零到APK）](#5-构建指南)
6. [Demo 模式 vs Release 模式](#6-demo模式-vs-release模式)
7. [UI 界面说明](#7-ui界面说明)
8. [测试环境配置](#8-测试环境配置)
9. [功能测试清单](#9-功能测试清单)
10. [已知问题与注意事项](#10-已知问题与注意事项)

---

## 1. 项目概述

### 1.1 是什么
**F2FSGC** 是一款 Android 端的 **F2FS 文件系统垃圾回收实时监控工具**。它通过 root 权限执行 `sync → gc_urgent → sm fstrim` 三步串联 GC 操作，同时实时监控 F2FS 的脏段、有效块、段使用率等关键指标，并以可视化图表展示。

### 1.2 核心功能
| 功能 | 说明 |
|------|------|
| **一键GC** | sync → gc_urgent → sm fstrim 三步串联执行 |
| **实时监控** | 2秒轮询 sysfs/debugfs，更新脏段/写入量/运行时长 |
| **日志解析** | 读取 /d/f2fs/status 完整 debugfs 输出，解析为中文标签 |
| **图表系统** | 折线图(趋势) + 柱状图(写入量) + 饼图(段分布+块类型) |
| **GC动画** | 16×5 格子阵列动画，绿=已整理、红=脏块、灰=空闲 |
| **统计面板** | 3×3 九宫格卡片：执行次数/脏段/GC次数/空闲段/写入量/读取量/运行时长/内存/Root状态 |
| **历史记录** | SharedPreferences 持久化最近20次GC数据 |

### 1.3 版本信息
- **当前版本**: v7.0 (versionCode: 5, versionName: "5.0.0")
- **compileSdk**: 34, **targetSdk**: 33, **minSdk**: 30
- **APK 大小**: ~134 KB (无第三方库依赖)
- **语言**: Java (非 Kotlin)，原生 Activity（非 AppCompatActivity）

---

## 2. 技术栈与依赖

### 2.1 零外部依赖
本项目 **不使用任何第三方库**，纯 Android SDK 开发：
- UI 组件：全部手写 XML + 自定义 View
- 图表：`ChartView.java` 自绘 Canvas（折线/饼图/柱状）
- 动画：`GcBlockGridView.java` ValueAnimator 格子动画
- 网络：无网络请求（纯本地 shell 命令）
- 数据库：无（用 SharedPreferences 存历史）

### 2.2 Android SDK 要求
```
Android SDK Build Tools: 36.0.0
Platform: android-34 (API 34)
JDK: 支持 -source 11 -target 11
aapt2 + d8 + apksigner (手动构建链)
```

### 2.3 为什么不用 Gradle？
本机环境 Gradle 构建因 Google Maven 超时和 AGP 版本兼容问题不可用。
改用手动 Python 构建脚本：`aapt2 compile → aapt2 link → javac → d8 → zip → apksigner`

---

## 3. 项目结构

```
F2FSGC/
├── app/src/main/
│   ├── AndroidManifest.xml          # 清单文件（单Activity, 横屏）
│   ├── java/com/example/f2fsgc/
│   │   ├── MainActivity.java         # 主界面 (~900行) ★ 核心
│   │   ├── F2fsHelper.java           # F2FS操作核心 (~880行) ★ 核心
│   │   ├── ChartView.java            # 自定义图表组件 (~350行)
│   │   ├── GcBlockGridView.java      # GC格子动画视图 (~270行)
│   │   └── BuildConfig.java          # IS_DEMO 开关（构建时切换）
│   └── res/
│       ├── layout/
│       │   ├── activity_main.xml     # 主布局（深色科技风）
│       │   └── stat_item.xml         # 统计卡片子项
│       ├── values/
│       │   ├── strings.xml           # 全部中文字符串
│       │   ├── colors.xml            # 配色方案
│       │   └── themes.xml            # 深色主题
│       ├── drawable/                 # ~30个 XML drawable
│       └── mipmap*/                  # 图标
├── build_apk_simple.py               # 构建脚本（Python）★ 关键
├── build_demo.py                     # Demo版专用构建脚本
├── build_release.py                   # Release版专用构建脚本
├── debug.keystore                    # Debug签名密钥
├── F2FSGC-demo.apk                   # Demo APK（模拟数据，可在任意设备跑）
└── F2FSGC-release.apk                # Release APK（需root+F2FS真机）
```

---

## 4. 核心模块详解

### 4.1 MainActivity.java — 主界面控制器

**职责**: UI 渲染、用户交互、图表联动、状态管理

**关键方法**:

| 方法 | 行号 | 功能 |
|------|------|------|
| `onCreate()` | 84 | 初始化绑定、检测设备、入场动画 |
| `checkDevice()` | 175 | 异步检测 F2FS 文件系统和 Root 权限 |
| `runFullGC()` | 243 | **一键GC三步串联**: sync → gc_urgent → fstrim |
| `readAndParseLog()` | 346 | 异步读取 sysfs 并中文解析展示 |
| `toggleMonitor()` | 363 | 启停实时监控（2秒轮询） |
| `parseAndDisplayLogs()` | 413 | 日志→中文标签列表（支持debugfs格式+sysfs格式） |
| `fillStatsGrid()` | 784 | 填充3×3统计面板 |
| `updateChart()` | 665 | 更新三个图表（折线+柱状+扇形） |
| `saveCurrentToHistory()` | 647 | GC结果存入SharedPreferences |

**状态管理**:
```java
private boolean isF2fs = false;    // 是否检测到F2FS
private boolean isRoot = false;    // 是否有root权限
private boolean isGcRunning = false; // GC是否正在执行
```

**生命周期安全**:
- `onSaveInstanceState()`: 保存所有 history 列表 + isF2fs/isRoot/isGcRunning
- `onRestoreInstanceState()`: 恢复并刷新UI
- GC 回调中有 `isFinishing()` / `isDestroyed()` 检查防止泄漏

### 4.2 F2fsHelper.java — F2FS 操作引擎

**职责**: Shell命令执行、设备探测、GC触发、日志读取、实时监控

**设计模式**: 单例 (`F2fsHelper.get()`)

**核心接口**:
```java
public static void hasF2fsRoot(SimpleCallback cb);     // 设备检测
public static void runSu(String[] cmd, SimpleCallback cb);  // su 执行
public static void triggerGC(SimpleCallback cb);        // 触发 gc_urgent
public static void runSmFstrim(SimpleCallback callback); // 执行 fstrim
public static void getAllLogsAsync(SimpleCallback cb);   // 异步读日志
public void startMonitor(MonitorCallback cb);            // 启动监控
public void stopMonitor();                               // 停止监控
public F2fsStats getStats();                             // 获取最新统计数据
```

**命令执行安全性**:
- `exec()` 方法使用 **双线程 StreamGobbler** 避免 pipe 死锁
- 超时机制：默认15秒，fstrim 120秒
- finally 中 `destroyForcibly()` 强制清理进程
- `readSysFile()` 有路径遍历防护（拒绝 `..` 和 `/`）

**Demo 模式处理**:
所有公开方法开头检查 `BuildConfig.IS_DEMO`：
- `hasF2fsRoot()` → 返回模拟的 HAS_F2FS + HAS_ROOT
- `triggerGC()` → 延迟800ms回调模拟成功
- `getAllLogsAsync()` → 返回 `generateDemoLogData()` 模拟数据
- `getStats()` → 返回 `parseDemoStats()` 随机数据

### 4.3 ChartView.java — 自定义图表组件

**支持的图表类型**:
- `CHART_LINE (0)` — 折线图（带填充区域+数据点圆点）
- `CHART_PIE (1)` — 饼图/甜甜圈（中心显示总计）
- `CHART_BAR (2)` — 柱状图（多色柱子+数值标签）

**性能优化**:
- 所有 `Paint` 对象在构造函数中一次性创建（`initPaints()`）
- 所有 `Path` / `RectF` 对象预分配（`initPaths()`）
- `onDraw()` 中 **零对象创建**（无 new Paint / new Path 等）
- 使用 `LAYER_TYPE_HARDWARE` GPU 加速

**配色方案 (PALETTE)**:
```
蓝#58A6FF | 绿#238636 | 橙#FFA657 | 红#F85149 | 紫#A371F7 | 粉#DB61A2 | 青#66D9E8 | 金#D29922
```

### 4.4 GcBlockGridView.java — GC 动画格子视图

**视觉效果**: 16列 × 5行 = 80个格子的网格动画

**三种格子状态**:
| 状态 | 颜色 | 含义 |
|------|------|------|
| `STATE_CLEAN (0)` | 绿 #238636 | 已整理干净的块 |
| `STATE_DIRTY (1)` | 红 #F85149 | 脏块（需要GC） |
| `STATE_FREE (2)` | 深 #21262D | 空闲/空块 |

**动画逻辑**:
1. `resetGrid(dirtyRatio)` — 按 dirtyRatio 随机分布脏块（默认35%）
2. `startGcAnimation(durationMs)` — ValueAnimator 驱动渐进式变绿
3. 动画结束时保留少量随机红块（模拟真实GC不完全清理）

**对外接口**:
```java
public int getCleanCount();   // 整理好的块数
public int getDirtyCount();   // 脏块数
public int getFreeCount();    // 空闲块数
public String getStatsString(); // 底部统计文本
public void resetGrid(float dirtyRatio);
public void startGcAnimation(int durationMs);
public void stopAnimation();
```

---

## 5. 构建指南

### 5.1 前置要求
1. **Java JDK** (支持 `-source 11`)
2. **Android SDK** (build-tools 36.0.0, platform android-34)
3. **Python 3.x** (用于运行构建脚本)
4. 环境变量 `ANDROID_HOME` 或硬编码 SDK 路径

### 5.2 一键构建

#### 构建 Demo 版（模拟数据，任意设备可装）:
```bash
python build_demo.py
```
输出: `F2FSGC-demo.apk` (~134KB)

#### 构建 Release 版（真机root+F2FS）:
```bash
python build_release.py
```
输出: `F2FSGC-release.apk` (~138KB)

#### 同时构建两个版本:
```bash
python build_apk_simple.py
```
输出: `F2FSGC-release.apk` + `F2FSGC-demo.apk`

### 5.3 构建流程详解（6步）

```
Step 1: aapt2 compile  -- 编译资源文件 → compiled.flata
Step 2: aapt2 link      -- 链接资源 + 生成 R.java
Step 3: javac           -- 编译Java源码 (source 11, target 11, encoding UTF-8)
Step 4: d8              -- 转换为 DEX (min-api 30)
Step 5: package (zip)   -- 打包 resources.ap_ + dex → base.apk
Step 6: apksigner sign  -- 用 debug.keystore 签名 → 最终 .apk
```

### 5.4 构建脚本中的源文件列表
构建脚本必须包含以下5个 `.java` 文件 + R.java：
```python
srcs = [
    "BuildConfig.java",      # IS_DEMO 开关
    "F2fsHelper.java",       # F2FS操作引擎
    "MainActivity.java",     # 主界面
    "ChartView.java",        # 图表组件
    "GcBlockGridView.java",  # 格子动画  ← v7.0新增！不要漏掉
    rjava,                   # R.java (aapt2自动生成)
]
```

### 5.5 关键构建参数
```python
"--target-sdk-version", "33"    # 必须显式传，否则安装失败
"--version-code", "5"
"--version-name", "5.0.0"
javac 参数: "-source", "11", "-target", "11", "-encoding", "UTF-8"
d8 参数: "--min-api", "30"
```

---

## 6. Demo 模式 vs Release 模式

### 6.1 切换方式
修改 `BuildConfig.java` 中的一行：
```java
public static final boolean IS_DEMO = true;   // Demo 模式
public static final boolean IS_DEMO = false;  // Release 模式
```
构建脚本会自动切换并在结束后恢复。

### 6.2 差异对比

| 特性 | Demo 模式 | Release 模式 |
|------|-----------|-------------|
| **设备要求** | 任意 Android 设备 | 必须有 root + F2FS 文件系统 |
| **数据来源** | 随机生成的模拟数据 | 真实 sysfs/debugfs 读取 |
| **GC 操作** | 模拟延迟回调（sync=0ms, gc=800ms, trim=500ms） | 真实执行 su 命令 |
| **监控数据** | 每2秒生成新的随机统计 | 每2秒轮询 /proc/diskstats + debugfs |
| **UI标识** | 右上角橙色「演示」角标 | 绿色「在线」或灰色「离线」|
| **适用场景** | 演示/UI调试/模拟器测试 | 生产环境/真机F2FS优化 |

### 6.3 Demo 数据格式
Demo 的 `generateDemoLogData()` 生成类似真实 `/d/f2fs/status` 的输出：
```
Utilization: XX% (XXXXX valid blocks)
Main area: 1024 segs, 64 secs 1 zones
  - Valid: XXX
  - Dirty: XX
  - Prefree: X
  - Free: XXX (8)
CP calls: X (BG: X)
GC calls: XX (BG: X)
...
```

---

## 7. UI 界面说明

### 7.1 设计风格
- **深色科技风** (GitHub Dark inspired)
- **背景**: #0D1117 (深黑), 卡片: #161B22 (深灰)
- **主色调**: 蓝#58A6FF / 绿#238636 / 橙#FFA657 / 红#F85149 / 紫#A371F7
- **字体**: monospace (等宽) 用于数据和终端风格文本
- **全面中文化**: 所有按钮、标签、提示均为中文

### 7.2 页面结构（从上到下）

```
┌─────────────────────────────────────┐
│  📋 F2FS 回收        [演示/在线]    │  ← 头部标题栏
│  F2FS 垃圾回收实时监控              │
├─────────────────────────────────────┤
│  ● 演示模式 | 模拟 F2FS 数据  [−]   │  ← 状态栏
│  F2FS  已获取                        │
│  上次 GC: Done 1322ms               │
│  回收空间: 无数据                    │
├─────────────────────────────────────┤
│        ═══ 执行 GC ═══              │  ← 主操作按钮(绿色渐变)
├─────────────────────────────────────┤
│    [🔄 刷新数据]    [📡 开始监控]    │  ← 副按钮(Ghost边框)
├─────────────────────────────────────┤
│  运行指标                            │  ← 3×3 统计面板
│  ┌──────┐ ┌──────┐ ┌──────┐       │
│  │ --   │ │19 seg│ │  59  │       │
│  │执行次数│ │脏段占比│ │GC次数│       │
│  ├──────┤ ├──────┤ ├──────┤       │
│  │ 897  │ │  0 B │ │  0 B │       │
│  │空闲段 │ │累计写入│ │累计读取│       │
│  ├──────┤ ├──────┤ ├──────┤       │
│  │  --  │ │  --  │ │已获取│       │
│  │运行时长│ │内存占用│ │Root状态│      │
│  └──────┘ └──────┘ └──────┘       │
├─────────────────────────────────────┤
│  数据分析                            │  ← 图表区域
│  ┌───────────────────────────────┐ │
│  │   脏段趋势 (折线图) 200dp     │ │
│  └───────────────────────────────┘ │
│  ┌───────────────────────────────┐ │
│  │   写入量趋势 (柱状图) 220dp   │ │
│  └───────────────────────────────┘ │
│  ┌───────────────────────────────┐ │
│  │   块类型分布 (饼图) 200dp     │ │
│  └───────────────────────────────┘ │
├─────────────────────────────────────┤
│  (GC进度面板 - 点击执行GC后展开)     │
│  进度条 ████████░░░░ 66%           │
│  ●━━━●━━━○  Sync→GC→Trim        │  ← 三步指示器
│  Step 2: GC running...             │
│  ┌───────────────────────────────┐ │
│  │ ▦▦▢▢▧▢▢▢▢▧▦▢▢▢▧▢▢▦▢▧▢    │ │  ← 格子动画 120dp
│  │ ▢▧▦▢▢▧▦▧▢▢▢▧▦▢▢▧▢▢▧▦▢    │ │
│  │ ... (16×5 = 80格)            │ │
│  │ 整理:52 | 脏块:18 | 空闲:10  │ │
│  └───────────────────────────────┘ │
├─────────────────────────────────────┤
│  (日志解析面板 - 点击[LOG]后展开)     │
│  [利用率] 利用率  85%  文件系统使用率│
│  [GC]     GC次数   42   总GC次数   │
│  [有效块] 有效数据 45.2K  有效数据块│
│  [脏段]   脏段     12(1.2%)  脏段占比│
│  ...                                │
└─────────────────────────────────────┘
```

### 7.3 GC 进度三步指示器

| 步骤 | 颜色 | 操作 | 说明 |
|------|------|------|------|
| Step 1 | 🔵 蓝 #58A6FF | `sync` | 刷盘，确保数据落盘 |
| Step 2 | 🟠 橙 #FFA657 | `gc_urgent` | 触发紧急GC回收脏段 |
| Step 3 | 🟢 绿 #238636 | `sm fstrim -a` | 通知SSD丢弃无效块 |

---

## 8. 测试环境配置

### 8.1 Android 模拟器测试（Demo版）

#### 创建 AVD
```bash
avdmanager create avd -n F2FS_Root \
  -k "system-images;android-34;google_apis;x86_64" \
  -d pixel_6
```

#### 启动模拟器
```bash
emulator -avd F2FS_Root -no-snapshot-load -no-audio -memory 2048
```

> ⚠️ 内存限制在2GB以内，否则电脑可能卡死闪灯。

#### 安装+启动
```bash
adb install -r F2FSGC-demo.apk
adb shell am start -n com.example.f2fsgc/.adb install -r F2FSGC-demo.apk
adb shell am start -n com.example.f2fsgc/.MainActivity
```

#### 截图
```bash
adb shell screencap /sdcard/screenshot.png
adb pull /sdcard/screenshot.png
```

### 8.2 VMware VM 测试环境（Release版）

| 属性 | 值 |
|------|-----|
| **VM名称** | F2FS-Test |
| **系统** | Ubuntu 22.04.5 LTS Server |
| **配置** | 4CPU / 4GB RAM / 20GB disk / BIOS / NAT网卡 |
| **用户名/密码** | a / a |
| **IP** | 192.168.145.128 |
| **F2FS loop设备** | /f2fs-test.img (2GB), 挂载 /mnt/f2fs-test |
| **sysfs路径** | /sys/fs/f2fs/loop3/ |

#### VM 管理
```bash
# 启动VM
vmrun start "C:\Users\wxd1z\VMs\F2FS-Test\Ubuntu 22.04.vmx"

# 在VM内挂载F2FS (需要sudo)
sudo mount -o loop f2fs-test.img /mnt/f2fs-test

# vmrun 执行命令（无TTY，需要nopasswd sudo）
vmrun -T ws -gu a -gp a runProgramInGuest "path/to.vm" /bin/bash -c "echo 'a' | sudo -S ..."
```

> ⚠️ `vmrun runProgramInGuest` 没有 TTY，`sudo` 无法交互输入密码。解决方案：先配置 nopasswd sudo。

---

## 9. 功能测试清单

### 9.1 冒烟测试（Smoke Test）
- [ ] 安装 APK 不报错
- [ ] 启动应用不崩溃
- [ ] Demo 模式下显示「演示」角标
- [ ] 状态栏正确显示 F2FS/Root 信息

### 9.2 核心功能测试

#### GC 一键执行
- [ ] 点击「执行 GC」按钮不崩溃
- [ ] 进度面板展开，三步指示器依次亮起（蓝→橙→绿）
- [ ] 进度条 0% → 33% → 66% → 100%
- [ ] 格子动画播放（红色逐渐变绿）
- [ ] 完成后进度面板收起
- [ ] Toast 提示「GC 执行完成」
- [ ] 统计面板更新（执行次数+1，时间更新）
- [ ] 折线图新增一个数据点
- [ ] **重复点击**：第二次能正常执行（不卡死）
- [ ] **快速连点**：多次点击不会并发执行（isGcRunning 保护）

#### 日志解析
- [ ] 点击「刷新数据」（LOG parse sysfs）展开日志面板
- [ ] 中文标签正确显示（利用率/GC次数/有效块/脏段/空闲段...）
- [ ] 饼图更新（段分布）
- [ ] Release 模式下能读取真实 debugfs 数据
- [ ] Demo 模式下显示模拟数据

#### 实时监控
- [ ] 点击「开始监控」按钮文字变为「停止监控」
- [ ] 每2秒统计面板数据变化（写入量增加等）
- [ ] 再次点击停止监控
- [ ] 停止后数据不再更新

#### 图表联动
- [ ] 折线图：执行GC后新增数据点
- [ ] 柱状图：显示当前UFS写入量
- [ ] 扇形图(块类型)：显示有效/脏/待释放/空闲分布
- [ ] 扇形图(第三张)：与格子动画数据联动

### 9.3 边界条件测试
- [ ] **首次打开**：无历史数据时图表显示空状态
- [ ] **长时间运行**：历史超过20条时自动淘汰旧数据
- [ ] **屏幕旋转**：数据通过 onSaveInstanceState 恢复
- [ ] **Home键切出再回**：监控继续运行
- [ ] **内存不足**：onDetachedFromWindow 取消动画

### 9.4 安全性验证
- [ ] 无 Log.d/v 输出密码或敏感路径
- [ ] readSysFile 拒绝含 ".." 或 "/" 的路径
- [ ] Process/流正确关闭（无泄漏）
- [ ] su 命令参数来自内部拼接（非用户输入），无注入风险

### 9.5 性能基准
- [ ] 启动时间 < 2秒
- [ ] GC 执行总耗时 < 10秒（Demo模式下约1.3秒）
- [ ] 监控轮询不导致 CPU > 5%
- [ ] 图表绘制不卡顿（60fps）

---

## 10. 已知问题与注意事项

### 10.1 构建相关
| 问题 | 解决方案 |
|------|---------|
| javac `-source 11` 不支持非ASCII字符 | 所有 .java 文件必须纯 ASCII，中文放 strings.xml |
| `AnimatorListenerAdapter.onAnimationEnd()` 参数类型 | 必须用 `Animator` 类型（不是 `Animation`）；用 `ValueAnimator` 时去掉 `@Override` |
| aapt2 link 必须 `--target-sdk-version` | 不传则 APK 安装失败 |
| 新增 Java 文件后构建失败 | 必须同步添加到 `build_apk_simple.py` 的 `srcs` 列表 |
| float → int 在 `-source 11` 下需要强转 | `(int)(expr)` 不能省略 |

### 10.2 运行相关
| 问题 | 解决方案 |
|------|---------|
| 模拟器运行 AVD 闪灯卡死 | 内存限制 2GB，关闭其他程序 |
| PlayStore 镜像无法 root | 使用 google_apis 镜像（非 PlayStore） |
| vmrun su 需要 TTY | 先配置 nopasswd sudo |

### 10.3 代码质量备注
- ✅ 无 P0 级安全漏洞
- ✅ Process/Stream 资源正确关闭（finally + destroyForcibly）
- ✅ su 管道死锁已修复（StreamGobbler 双线程）
- ✅ 路径遍历防护到位
- ⚠️ `isGcRunning` 非volatile（但只在主线程读写，实际安全）
- ⚠️ 线程池 FixedThreadPool(4) 有界，但未在 onDestroy 中 shutdown（依赖进程退出清理）

---

## 附录 A: 快速接手 Checklist

拿到代码后的第一件事：

1. **确认 Java 版本**: `java -version` (需要支持 source 11)
2. **确认 Android SDK**: 确保 `$ANDROID_SDK/platforms/android-34/android.jar` 存在
3. **确认构建工具**: `$ANDROID_SDK/build-tools/36.0.0/aapt2.exe` 可用
4. **先构建 Demo 版**: `python build_demo.py`
5. **安装到模拟器测试**: `adb install -r F2FSGC-demo.apk`
6. **确认功能正常后再改代码**
7. **改完后重新构建**: `python build_release.py` (release) 或 `python build_demo.py` (demo)

## 附录 B: 如何修改/扩展

### 添加新的 sysfs 解析字段
1. 在 `F2fsHelper.F2fsStats` 类中加字段
2. 在 `parseDebugfsStatus()` 加正则匹配
3. 在 `MainActivity.parseAndDisplayLogs()` 加 `LogItem`
4. 在 `fillStatsGrid()` 加 `addStatCard()`

### 添加新图表类型
1. 在 `ChartView.java` 加常量 `CHART_xxx`
2. 加 `setXxxData()` 方法
3. 加 `drawXxxChart(Canvas)` 方法
4. 在 `onDraw()` switch 中加入 case

### 修改 UI 配色
编辑 `res/values/colors.xml`，主要颜色常量一目了然。

---

*文档版本: v7.0 | 最后更新: 2026-04-28*
