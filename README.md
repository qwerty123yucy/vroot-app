# vroot-app (`com.vroot.app`)

面向 Android 14–16+（`compileSdkVersion=36`，`targetSdkVersion=36`）的独立 `vroot` 终端与容器宿主应用。不携带 Termux Bionic 引导包、不声明 `sharedUserId`、不依赖 API 28 执行权限兼容模式，符合 Google Play 2026 新应用目标 API、16 KB 页对齐、Predictive Back 与权限合规基线，可与现有 `com.termux` 在同一台手机上并存运行。

- **`main` 分支**：轻量版（仅内置约 1.3 MB 静态 `rescue` 救援环境，支持通过系统文件选择器流式导入任意 ARM64 Debian 根文件系统）。
- **`seed-debian` 分支**：自带精简版 Debian 13 (`trixie`) ARM64 种子环境，首次启动自动解包进入开箱即用的 Debian 终端。

---

## 1. 设计与权限边界

### 1.1 不依赖 API 28 的执行路径
- **`libvroot.so` 置于 `apk_data_file`**：构建时将静态 16 KB 对齐的 `/root/vroot/build/vroot` 剥离符号后打包为 `lib/arm64-v8a/libvroot.so`（`extractNativeLibs="true"`）。系统安装时将其提取到 `ApplicationInfo.nativeLibraryDir`（SELinux 标签 `apk_data_file`），在 `targetSdkVersion=36`（标准 `untrusted_app` 域）下具备合法的内核 `execve`（`execute_no_trans`）权限；容器内部后续所有 `execve` 交接均通过 `/proc/self/exe` 回到该二进制。
- **客户机代码加载与远期回退**：Debian 根文件系统位于应用私有目录 `files/containers/debian/rootfs`（`app_data_file`）。当前 Android 系统允许对只读打开的 `app_data_file` 执行 `mmap(PROT_READ | PROT_EXEC, MAP_PRIVATE)`，客户机 ELF 与动态库保持纯文件映射（`Private_Dirty = 0`）；若未来系统收紧 `app_data_file:file execute`，`vroot` 启动探针会自动启用仅针对非匿名 `PROT_EXEC` `mmap` 的 BPF 谓词，通过匿名 `execmem` + `pread64` + AArch64 I-Cache 同步完成回退加载。

### 1.2 Google Play 上架合规与 Android 16 (API 36) 适配
- **目标 API、Edge-to-Edge 与 Predictive Back**：`minSdkVersion=24`，`compileSdkVersion=36`，`targetSdkVersion=36`。全部 5 个 Activity（`TermuxActivity`、`SettingsActivity`、`ReportActivity`、`HelpActivity`、`TextIOActivity`）均启用 `resizeableActivity="true"`、消费 API 30+ `WindowInsets.Type.systemBars() | displayCutout() | ime()`，并接入公开 API 33+ `OnBackInvokedDispatcher`（`android:enableOnBackInvokedCallback="true"`）以适配 Android 16 默认启用的预测性返回手势。
- **受限权限清零与显式引导**：不申请 `WRITE_EXTERNAL_STORAGE`、`MANAGE_EXTERNAL_STORAGE`、`REQUEST_INSTALL_PACKAGES` 及受限权限 `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`（电池优化改由设置页跳转系统 `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` 引导）；移除未适配的 `LEANBACK_LAUNCHER` 声明；前台服务声明 `FOREGROUND_SERVICE_SPECIAL_USE` 及明确的 `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` 用途说明；可选悬浮窗在跳转 `ACTION_MANAGE_OVERLAY_PERMISSION` 前先弹出用途说明与确认框；内置离线 [隐私政策](PRIVACY.md) 与开源许可说明。
- **零非 SDK 反射绕过**：移除原 `termux-shared` 中的 `org.lsposed.hiddenapibypass`（构建阶段同步从 DEX 剥离）及对 `android.os.SELinux`、`ApplicationInfo.seInfo`、`Process.pid` 的隐藏反射，SELinux 上下文直接读取标准 `/proc/self/attr/current`。
- **零存储权限导入**：根文件系统归档通过系统文件选择器（`ACTION_OPEN_DOCUMENT`）经应用内匿名命名管道（FIFO）直接流式送入 `libvroot.so --strict-id0 -l` 解包，不产生双倍临时文件占用；同时保留 `DocumentsProvider`（`com.vroot.app.documents`）供系统「文件」应用直接访问容器与主目录。
- **16 KB 页对齐与 AAB 产物**：构建脚本同步生成经过 `zipalign -c -P 16` + `apksigner` 校验的 `build/vroot-app.apk` 与经过 `bundletool validate`（`PAGE_ALIGNMENT_16K`）校验的 Google Play 应用包 `build/vroot-app.aab`。

---

## 2. 终端交互与悬浮窗

界面与交互逻辑与定制版 `termux-app` 保持一致：
- **字体与自绘符号**：内置 JetBrainsMonoNL、NotoSansSymbols2 与 SymbolsNerdFontMono 回退链，保留 `CustomGlyphRenderer`（Box Drawing / Block / Braille / Powerline 像素对齐绘制）。
- **滚动、键盘与链接**：保留文档行锚定平滑滚动（`OverScroller`）、软键盘弹出主屏平移不重排（`soft-keyboard-pan-main-screen`）、OSC 8 超链接与跨行 URL 点击识别、双行扩展按键栏（含 `SCROLL` `⇳`）及返回手势开关左侧会话抽屉。
- **侧边栏实时进程与后台呼吸悬浮窗**：保留 `SessionProcessInspector`（自动显示 `debian · bash`、`debian · agy`、`rescue · sh`）及 31dp 无边框自由放置悬浮图标（支持通知栏 `Show float / Hide float` 与设置页独立开关；悬浮图标与桌面图标采用青色 `>` 提示符以便与并存的 `Termux` 区分）。

---

## 3. 使用与导入 Debian 容器

1. **首次启动（内置 `rescue` 环境）**  
   安装 `build/vroot-app.apk` 后打开 `vroot`，首次启动会在约 0.1 秒内解包内置 `assets/rescue-rootfs.zip`（约 1.3 MB，含静态 `busybox`、静态 `zstdcat` 与 `vroot-ctl`），并通过 `libvroot.so` 进入救援容器终端，可直接查看当前内核、虚拟 `uid=0` 与 `untrusted_app` SELinux 上下文。
2. **导入现有或全新 Debian 根文件系统**  
   - 在终端内长按 → **More...** → **Import Debian Rootfs**，在系统文件选择器中选取 `.tar.zst`、`.tar.xz`、`.tar.gz` 或 `.tar` 归档（支持 `/sdcard/Download/termux-migration/debian-proot.tar.zst` 这类 `proot-distro backup` 归档，也支持标准 Debian ARM64 rootfs 归档）。
   - 导入过程在 `libvroot.so --strict-id0 -l` 下流式执行，自动识别目录层级、保留或转换 `.l2s` 硬链接并补齐 `/etc/resolv.conf`，完成后自动打开 Debian 会话。
3. **多模式新建会话与一键进 `rescue`**  
   - 单击左侧抽屉 **New** 按钮：进入默认容器（已安装 Debian 时直接进入 Debian，否则进入 `rescue`）。
   - 直接进入 `rescue` 救援环境：支持 **终端长按 → More... → Rescue Shell**、**Settings → Open Rescue Shell**、**桌面长按 `vroot` 图标 → Rescue Shell**，以及左侧抽屉长按 **New** 按钮。
   - 宿主原生调试：左侧抽屉长按 **New** 按钮可打开 `Host Shell (/system/bin/sh)`。
   - 容器内原生运行 ADB：`vroot` 已将 glibc `__NR_accept (202)` 转译为 Android Zygote 允许的 `__NR_accept4 (242)`，容器内可直接运行 Debian `/usr/bin/adb` 守护进程与无线配对。

---

## 4. 构建与测试

```bash
# 离线编译（API 36）、剥离非 SDK 绕过类、16 KB 对齐并签名生成：
#   - build/vroot-app.apk（直装 APK，zipalign -P 16 + apksigner 校验）
#   - build/vroot-app.aab（Google Play App Bundle，PAGE_ALIGNMENT_16K + bundletool validate 校验）
python3 /root/vroot-app/scripts/build_apk.py

# 运行本地离线单元测试
python3 /root/vroot-app/scripts/run_tests.py

# （可选，需开启 avf）在原生 ARM64 Linux 内核上验证 ANON_EXEC 回退与 FIFO .tar.zst 流式导入
bash /root/vroot-app/scripts/test_avf_e2e.sh
```
