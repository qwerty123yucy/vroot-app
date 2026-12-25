# vroot-app (`com.vroot.app`)

[English](#english) · [简体中文](#简体中文)

---

<a id="english"></a>

## English

`vroot-app` (`com.vroot.app`) is a standalone Android terminal and `AArch64` Linux container host targeting Android 14–16+ (`minSdkVersion=34`, `compileSdkVersion=36`, `targetSdkVersion=36`). Powered by the `ptrace`-free [vroot](https://github.com/qwerty123yucy/vroot) runtime, it runs standard `AArch64` Linux containers (such as Debian 13 `trixie`) inside the modern `untrusted_app` SELinux sandbox without API 28 `execve` exemptions, without Termux's Bionic `$PREFIX` bootstrap, and without `sharedUserId`, allowing it to coexist side by side with `com.termux` on the same device.

Two release variants are built from a single codebase (`main`):
- **Standalone (`v0.3.11`, default)**: Minimal build (~`6.9 MiB` APK), bundling only a `1.3 MB` static `rescue` rootfs (`busybox`, `zstdcat`, `vroot-ctl`) for zero-permission streaming import of any custom `AArch64` Linux rootfs archive.
- **Seed Debian (`v0.3.11+debian13`, `-PwithSeedDebian=true`)**: Self-contained build (~`34.6 MiB` APK), bundling a clean `27.7 MiB` **Debian 13 (`trixie`) ARM64** seed rootfs (`apt`, `dpkg`, `bash`, `ca-certificates`, `curl`, `nano`, `less`, `procps`, `netbase`, `locales`, `tzdata`; fixed to `en_US.UTF-8` and `America/Los_Angeles`) generated into `build/seed-debian/assets/` that streams directly into place on first launch.

### 1. Relationship with Termux: What Was Reused vs. What Changed

`vroot-app` derives its Android terminal UI layer from [`termux/termux-app`](https://github.com/termux/termux-app) under **GNU GPLv3**, while replacing the underlying execution model, bootstrap userland, and Android sandbox integration.

#### 1.1 Reused & Customized from `termux-app`
1. **Terminal Emulator & View Engine (`terminal-emulator`, `terminal-view`)**:
   - VT100/xterm escape parser, transcript ring buffer, JNI PTY allocation (`libtermux.so`, rebuilt with 16 KB ELF segment alignment), touch text selection, pinch-to-zoom, OSC 8 hyperlinks, OSC 9 / 777 notifications, and multi-line URL detection.
   - **Custom terminal enhancements included**: DECSET 2026 synchronized output, document-row-anchored sub-pixel scrolling via `OverScroller`, `soft-keyboard-pan-main-screen` (avoids spurious PTY `SIGWINCH` reflows on IME toggle), pixel-aligned `CustomGlyphRenderer` (Box Drawing, Block Elements, Braille, Powerline), and an embedded `JetBrainsMonoNL` + `NotoSansSymbols2` + `SymbolsNerdFontMono` font fallback chain.
2. **Session Host & Configuration Shell (`app`, `termux-shared`)**:
   - `TermuxActivity` left session drawer, `TermuxService` foreground session lifecycle and wakelock controls, dual-row `ExtraKeysView` (including a `SCROLL` mode key), `termux.properties` / `colors.properties` styling support, `DocumentsProvider` (`com.vroot.app.documents`) for Android's system Files app, and `ReportActivity` Markdown diagnostics.

#### 1.2 Fundamentally Different from `termux-app`
| Dimension | Upstream `termux-app` (`com.termux`) | `vroot-app` (`com.vroot.app`) |
| :--- | :--- | :--- |
| **Target SDK & SELinux Domain** | Locked at `targetSdkVersion=28` (`untrusted_app_27`) to retain legacy `execve()` exemptions on writable `app_data_file` paths. | `targetSdkVersion=36` (Android 16, standard `untrusted_app` domain); zero legacy SDK exemptions. |
| **Execution Architecture** | Direct kernel `execve()` on Bionic binaries inside `/data/data/com.termux/files/usr/bin`; running Debian/Ubuntu requires `proot` (`ptrace` tracer with 4 context switches per syscall). | Packages static 16 KB-aligned `vroot` as `lib/arm64-v8a/libvroot.so` (`apk_data_file`, legal kernel `execve`); loads guest ELF & glibc libraries in user space via `mmap(PROT_EXEC)` (with automatic `execmem` fallback) and virtualizes syscalls in-process via `SECCOMP_RET_TRAP` (`SIGSYS`). |
| **Userland & Bootstrap** | Ships ~`30 MB` Bionic `$PREFIX` bootstrap (`libtermux-bootstrap.so`); packages must be cross-patched for Bionic libc and hardcoded `/data/data/com.termux` paths. | **Zero Bionic bootstrap**: runs unmodified upstream `AArch64` glibc distributions (e.g. standard Debian `apt`/`dpkg` packages) directly at virtual `/`. |
| **Package Identity & Plugins** | `com.termux` with `sharedUserId="com.termux"` and cross-app `Termux:API` / `Boot` / `Float` / `Styling` / `Tasker` / `Widget` plugin couplings. | Independent `com.vroot.app`, no `sharedUserId`, dead plugin code/XMLs removed; installs and runs alongside `com.termux` without conflict. |
| **Permissions & Non-SDK APIs** | Requests storage / battery-whitelist / package-install permissions and bundles `org.lsposed.hiddenapibypass` + `SELinux` reflection. | Strips `hiddenapibypass` and all hidden `SELinux`/`ApplicationInfo` reflections (reads `/proc/self/attr/current`); requests **zero** storage permissions (SAF FIFO streaming) and **zero** `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`. |
| **Android 15/16 UX & Additions** | Legacy `onBackPressed()` and pre-API-35 window insets. | Android 16 `OnBackInvokedDispatcher` Predictive Back, Edge-to-Edge `WindowInsets` across all activities, live drawer process inspection (`debian · bash`, `rescue · sh`), offline HTML help, and an optional 28dp floating session-activity & quick-return icon (long-press to drag). |

### 2. Quick Start & Container Management

1. **First Launch**:
   - **Standalone build**: Unpacks `assets/rescue-rootfs.zip` (`1.3 MB`) in ~`0.1 s` and opens the `rescue` shell.
   - **Seed Debian build (`-PwithSeedDebian=true`)**: Automatically streams `assets/debian-seed-arm64.tar.zst` (`27.7 MiB`) from `AssetManager` into `libvroot.so --strict-id0 -l` with a progress bar (without duplicating the archive on disk, and never overwriting an existing Debian installation) and opens an interactive Debian 13 `bash -l` session.
2. **Importing or Resetting Debian**:
   - **Import custom rootfs**: Long-press terminal → **More...** → **Import Debian Rootfs** (or **Settings → Import Debian Rootfs...**) and pick any `.tar.zst`, `.tar.xz`, `.tar.gz`, or `.tar` archive (supports `proot-distro backup` archives and standard `AArch64` rootfs tarballs, preserving `.l2s` hardlinks).
   - **Offline reset (Seed Debian build)**: **Settings → Reset to Built-in Seed Debian** restores a clean Debian 13 environment offline.
3. **Session Modes**:
   - **Tap `NEW`**: Opens `debian` if installed, otherwise `rescue`.
   - **Long-press `NEW`**: Choose *Named Session*, *Rescue Shell*, or *Host Shell* (`/system/bin/sh`).
   - **Native ADB inside container**: `vroot` remaps glibc `__NR_accept (202)` to Android Zygote-allowed `__NR_accept4 (242)`, allowing Debian's `/usr/bin/adb` server and wireless pairing to run directly inside the container.

### 3. Build & Verification

Requires JDK 17, Android SDK 36 (`platforms;android-36`, `build-tools;36.0.0`), and Android NDK `28.2.13676358`, with [`vroot`](https://github.com/qwerty123yucy/vroot) checked out as a sibling directory (`../vroot`, or passed via `-PvrootDir=/path/to/vroot`).

```bash
# Run all unit tests (JUnit 4 across all 4 modules + rescue/vroot-ctl tests)
./gradlew check

# Build signed 16 KB-aligned APK + Play App Bundle (AAB) into build/dist/ and verify all invariants
# (compiles libtermux.so via NDK, builds & verifies libvroot.so via NDK clang, generates rescue-rootfs.zip)
./gradlew check verifyReleaseArtifacts

# Verify the packaged libvroot.so and rescue-rootfs.zip end-to-end on AVF (ARM64 Linux 6.12)
bash scripts/test_avf_e2e.sh --apk build/dist/vroot-app-v0.3.11-arm64-v8a.apk

# Optional: build minimal Debian 13 (trixie) arm64 seed archive into build/seed-debian/assets/
# and package + verify the self-contained +debian13 release variant
bash scripts/build_seed_debian.sh
./gradlew -PwithSeedDebian=true check verifyReleaseArtifacts
```

### 4. Privacy & License

- **Privacy**: Zero analytics, telemetry, or data collection — see [PRIVACY.md](PRIVACY.md).
- **License**: `vroot-app` is licensed under [GNU GPLv3](LICENSE.md) (with upstream attribution to [Termux](https://github.com/termux/termux-app)); the embedded [`vroot`](https://github.com/qwerty123yucy/vroot) container runtime is licensed under MIT.

---

<a id="简体中文"></a>

## 简体中文

`vroot-app`（`com.vroot.app`）是面向 Android 14–16+（`minSdkVersion=34`，`compileSdkVersion=36`，`targetSdkVersion=36`）的独立终端与 `AArch64` Linux 容器宿主应用。底层基于无 `ptrace` 的 [vroot](https://github.com/qwerty123yucy/vroot) 运行时，在标准现代 `untrusted_app` SELinux 沙盒内直接运行标准 `AArch64` Linux 容器（如 Debian 13 `trixie`），不依赖 API 28 执行权限豁免、不携带 Termux Bionic `$PREFIX` 引导包、不声明 `sharedUserId`，可与现有 `com.termux` 在同一台设备上并存运行。

单一主干分支（`main`）通过构建参数生成两种发行变体：
- **纯净轻量版（`v0.3.11`，默认构建）**：APK 约 `6.9 MiB`，仅内置 `1.3 MB` 静态 `rescue` 救援环境（`busybox`、`zstdcat`、`vroot-ctl`），可通过系统文件选择器零存储权限流式导入任意 `AArch64` Linux 根文件系统归档。
- **整合种子环境版（`v0.3.11+debian13`，`-PwithSeedDebian=true`）**：APK 约 `34.6 MiB`，按需打包生成在 `build/seed-debian/assets/` 下的 `27.7 MiB` 精简版 **Debian 13 (`trixie`) ARM64** 根文件系统（含 `apt`、`dpkg`、`bash`、`ca-certificates`、`curl`、`nano`、`less`、`procps`、`netbase`、`locales`、`tzdata`，默认区域与语言为 `en_US.UTF-8`、时区为 `America/Los_Angeles`），首次启动自动流式解包并直接进入 Debian 终端。

### 1. 与 Termux 的关系：复用了什么，改写了什么

`vroot-app` 的 Android 终端界面层衍生自 [`termux/termux-app`](https://github.com/termux/termux-app)（遵循 **GNU GPLv3**），同时重写了底层容器执行路径、用户态环境与现代 Android 沙盒适配。

#### 1.1 复用并增强自 `termux-app` 的部分
1. **终端模拟器与视图渲染层（`terminal-emulator`、`terminal-view`）**：
   - 保留 VT100/xterm 转义序列解析、回滚缓冲区、PTY JNI 分配（`libtermux.so`，已按 16 KB ELF 段对齐编译）、触摸选词、双指缩放、OSC 8 超链接、OSC 9 / 777 通知与跨行 URL 点击识别。
   - **包含的定制终端增强**：DECSET 2026 同步输出支持、基于文档行锚定的 `OverScroller` 亚像素平滑滚动、软键盘弹出主屏平移不触发多余 `SIGWINCH` 重排（`soft-keyboard-pan-main-screen`）、像素对齐自绘符号渲染器 `CustomGlyphRenderer`（Box Drawing / Block / Braille / Powerline），以及内置 `JetBrainsMonoNL` + `NotoSansSymbols2` + `SymbolsNerdFontMono` 字体回退链。
2. **会话宿主与配置外壳（`app`、`termux-shared`）**：
   - 保留 `TermuxActivity` 左侧会话抽屉、`TermuxService` 前台会话保活与唤醒锁控制、双行扩展按键栏 `ExtraKeysView`（含 `SCROLL` `⇳` 滚动模式键）、`termux.properties` / `colors.properties` 样式配置、`DocumentsProvider`（`com.vroot.app.documents`）系统「文件」应用集成，以及 `ReportActivity` Markdown 诊断报告页。

#### 1.2 与 `termux-app` 存在本质差异的部分
| 维度 | 上游 `termux-app` (`com.termux`) | `vroot-app` (`com.vroot.app`) |
| :--- | :--- | :--- |
| **目标 API 与 SELinux 沙盒** | 锁定在 `targetSdkVersion=28`（`untrusted_app_27`），依赖旧版对私有可写目录 `app_data_file` 直接 `execve()` 的历史豁免。 | `targetSdkVersion=36`（Android 16，标准现代 `untrusted_app` 域），不依赖任何旧版 SDK 豁免。 |
| **底层执行架构** | 直接对 `/data/data/com.termux/files/usr/bin` 下的 Bionic 二进制调用 `execve()`；运行 Debian/Ubuntu 需借助 `proot`（基于 `ptrace` 跨进程拦截，单次系统调用伴随 4 次上下文切换）。 | 将静态 16 KB 对齐的 `vroot` 置于 `lib/arm64-v8a/libvroot.so`（`apk_data_file`，具备合法内核 `execve` 权限）；客户机 ELF 与 glibc 动态库经用户态 `mmap(PROT_EXEC)`（及自动匿名 `execmem` 回退）加载，系统调用在进程内经 `SECCOMP_RET_TRAP`（`SIGSYS`）直接分发。 |
| **用户态环境与引导包** | 内置约 `30 MB` Android Bionic `$PREFIX` 引导包（`libtermux-bootstrap.so`），软件包需针对 Bionic libc 与硬编码 `/data/data/com.termux` 路径专门打补丁编译。 | **完全移除 Bionic 引导包**：在虚拟 `/` 下直接运行未经修改的标准上游 `AArch64` glibc 发行版（直接使用官方 Debian `apt`/`dpkg` 仓库）。 |
| **包名隔离与插件体系** | 使用 `com.termux` 与 `sharedUserId="com.termux"`，耦合 `Termux:API` / `Boot` / `Float` / `Styling` / `Tasker` / `Widget` 外部插件。 | 独立包名 `com.vroot.app`，移除 `sharedUserId` 及全部遗留插件类与 XML 资源，可与手机上已安装的 `com.termux` 无冲突并存。 |
| **权限边界与非 SDK 接口** | 申请外部存储、电池白名单弹窗与安装包等权限，携带 `org.lsposed.hiddenapibypass` 及隐藏 `SELinux` 反射。 | 构建阶段剥离 `hiddenapibypass` 及全部隐藏反射（SELinux 上下文直接读取 `/proc/self/attr/current`）；**零**外部存储权限（SAF 流式管道导入）、**零** `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`。 |
| **Android 15/16 交互与新增能力** | 传统 `onBackPressed()` 与旧版窗口边距处理。 | 接入 Android 16 `OnBackInvokedDispatcher` 预测性返回手势、全页面 Edge-to-Edge `WindowInsets` 适配、侧边栏实时进程名检测（`debian · bash`、`rescue · sh`）、内置离线文档页，以及可选的 28dp 悬浮后台会话动态与快速返回图标（长按拖动）。 |

### 2. 使用与容器管理

1. **首次启动**：
   - **纯净轻量版**：约 `0.1` 秒内解包内置 `assets/rescue-rootfs.zip`（`1.3 MB`）进入 `rescue` 救援终端。
   - **整合种子环境版（`-PwithSeedDebian=true`）**：首次打开且尚无 Debian 容器时，自动将未压缩存储的 `assets/debian-seed-arm64.tar.zst`（`27.7 MiB`）从 `AssetManager` 直接流式送入 `libvroot.so --strict-id0 -l` 解包（显示实时百分比进度条，不产生双倍临时文件，且若已有 Debian 容器绝不覆盖），完成后直接进入 Debian 13 `bash -l` 会话。
2. **导入或离线重置 Debian**：
   - **导入自定义根文件系统**：终端内长按 → **More...** → **Import Debian Rootfs**（或 **Settings → Import Debian Rootfs...**），选择 `.tar.zst`、`.tar.xz`、`.tar.gz` 或 `.tar` 归档（兼容 `proot-distro backup` 备份与标准 `AArch64` rootfs，自动保留 `.l2s` 硬链接）。
   - **离线重置（种子版）**：**Settings → Reset to Built-in Seed Debian** 可随时离线恢复干净的内置 Debian 13 环境。
3. **多模式会话**：
   - **单击左侧抽屉 `NEW`**：已安装 Debian 时进入 Debian，否则进入 `rescue`。
   - **长按左侧抽屉 `NEW`**：可选择命名会话、`Rescue Shell` 或宿主原生 `Host Shell (/system/bin/sh)`。
   - **容器内原生运行 ADB**：`vroot` 已将 glibc `__NR_accept (202)` 转译为 Android Zygote 允许的 `__NR_accept4 (242)`，容器内可直接运行 Debian `/usr/bin/adb` 守护进程与无线配对。

### 3. 构建与测试

构建依赖 JDK 17、Android SDK 36（`platforms;android-36`、`build-tools;36.0.0`）与 Android NDK `28.2.13676358`，并将 [`vroot`](https://github.com/qwerty123yucy/vroot) 放在同级目录 `../vroot`（或通过 `-PvrootDir=/path/to/vroot` 指定）。

```bash
# 运行全部单元测试（4 个模块 JUnit 4 + rescue/vroot-ctl 测试）
./gradlew check

# 正式编译打包并全量校验（NDK 编译 libtermux.so 与 libvroot.so、生成 rescue-rootfs.zip、
# 产出 build/dist/ 下的签名 APK、Play App Bundle AAB 及 SHA256SUMS）
./gradlew check verifyReleaseArtifacts

# 在本地 AVF（ARM64 Linux 6.12）端到端验证 APK 内打包的 libvroot.so 与 rescue-rootfs.zip
bash scripts/test_avf_e2e.sh --apk build/dist/vroot-app-v0.3.11-arm64-v8a.apk

# 可选：生成精简版 Debian 13 (trixie) arm64 种子归档至 build/seed-debian/assets/，并打包校验 +debian13 变体
bash scripts/build_seed_debian.sh
./gradlew -PwithSeedDebian=true check verifyReleaseArtifacts
```

### 4. 隐私与许可证

- **隐私说明**：无任何统计、遥测或个人数据收集，详见 [PRIVACY.md](PRIVACY.md)。
- **开源许可**：`vroot-app` 遵循 [GNU GPLv3](LICENSE.md)（致谢上游 [Termux](https://github.com/termux/termux-app)）；内置的 [`vroot`](https://github.com/qwerty123yucy/vroot) 容器运行时遵循 MIT 许可证。
