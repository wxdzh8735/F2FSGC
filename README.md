# F2FSGC

F2FS 文件系统状态实时监测与 GC 触发器 — Android 应用

## 功能

- 实时读取 F2FS 文件系统状态（`/d/f2fs/status` 或 `/sys/fs/f2fs/`）
- 可视化展示段信息、脏页比例、空闲段数等关键指标
- 一键触发 F2FS 垃圾回收（需 Root 权限）
- Demo 模式：使用 ext4 / 模拟器环境，无需 Root 即可体验 UI

## 项目结构

```
app/src/main/
├── AndroidManifest.xml
├── java/com/example/f2fsgc/
│   ├── MainActivity.java      # 主界面 & 交互逻辑
│   ├── F2fsHelper.java        # F2FS 状态读取 & GC 触发
│   ├── ChartView.java         # 自定义图表视图
│   ├── GcBlockGridView.java   # GC 段块可视化
│   └── BuildConfig.java       # 构建配置
└── res/                       # 布局、图标、主题等资源

docs/                           # 开发文档 & 安全审计
scripts/                        # 构建脚本
```

## 环境要求

| 项目 | 要求 |
|------|------|
| Android | 6.0+ (API 23+) |
| compileSdk | 34 |
| targetSdk | 33 |
| Root | Release 版需 Root，Demo 版无需 |

## 测试环境

| 项目 | 说明 |
|------|------|
| 设备 | 红魔 5S 国际版 |
| 系统 | Android 11 |
| 文件系统 | F2FS (data 分区) |
| Kernel | 4.19.x |
| 调试路径 | `/d/f2fs/status` |

> **⚠️ 兼容性说明**：Android 12 及以上版本的系统分区普遍采用 EROFS（Enhanced Read-Only File System），该文件系统为只读设计，无法写入 GC 触发命令。因此 GC 触发功能仅适用于 Android 11 及以下且 data 分区为 F2FS 的设备。Demo 模式不受此限制。

## 构建

```bash
# 使用构建脚本
python scripts/build_apk_simple.py

# 或使用 Gradle
./gradlew assembleDebug
```

## 版本

- **Demo APK** — ext4/模拟器环境，无需 Root
- **Release APK** — Root + 真实 F2FS GC 触发

## 许可证

[MIT](LICENSE)
