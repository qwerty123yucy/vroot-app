# Privacy Policy / 隐私政策 — vroot (`com.vroot.app`)

[English](#english) · [简体中文](#简体中文)

Effective date / 生效日期: 2026-11-29

---

<a id="english"></a>

## English

### 1. Data Collection
**vroot does not collect, store, transmit, or sell any personal data, analytics, advertising identifiers, or crash telemetry.** The application runs locally inside your Android device's app sandbox.

### 2. Permissions Used
- **`INTERNET` & `ACCESS_NETWORK_STATE`**: Used only when you explicitly run network commands inside your local Linux terminal (such as `apt`, `curl`, `git`, or `ssh`). The host Android app makes no background connections to analytics or tracking servers.
- **`FOREGROUND_SERVICE` & `FOREGROUND_SERVICE_SPECIAL_USE`**: Keeps user-initiated interactive terminal sessions and local container processes running while switching apps, accompanied by a visible system notification.
- **`POST_NOTIFICATIONS`**: Displays the ongoing session notification and optional local crash report notifications on Android 13+.
- **`WAKE_LOCK`**: Optionally prevents CPU sleep when explicitly enabled from the session notification.
- **`VIBRATE`**: Optional haptic feedback for terminal bell events.
- **`SYSTEM_ALERT_WINDOW` (optional, disabled by default)**: Used only if you explicitly enable the background floating quick-return icon in Settings.

vroot does **not** request legacy external storage permissions (`READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`, `MANAGE_EXTERNAL_STORAGE`) or `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`. Importing or exporting files uses Android's Storage Access Framework (`ACTION_OPEN_DOCUMENT` / `ACTION_CREATE_DOCUMENT`) and `DocumentsProvider`.

### 3. Local Storage & Deletion
All container root filesystems, configuration files, and logs remain inside private app storage (`/data/user/0/com.vroot.app/files`). Uninstalling vroot or clearing app data in Android Settings permanently deletes all local data.

### 4. Contact
Questions or issues: https://github.com/qwerty123yucy/vroot-app/issues

---

<a id="简体中文"></a>

## 简体中文

### 1. 数据收集
**vroot 不收集、存储、上传或出售任何个人数据、统计分析、广告标识符或崩溃遥测信息。** 应用完全在设备本地的 Android 应用沙盒内运行。

### 2. 权限用途说明
- **`INTERNET` 与 `ACCESS_NETWORK_STATE`**：仅当您在本地 Linux 终端中主动执行网络命令（如 `apt`、`curl`、`git`、`ssh`）时由容器内程序使用；宿主 Android 应用本身不向任何统计或追踪服务器发起连接。
- **`FOREGROUND_SERVICE` 与 `FOREGROUND_SERVICE_SPECIAL_USE`**：在切换应用期间保持用户主动开启的交互式终端会话与本地容器进程运行，并伴随常驻通知栏提示。
- **`POST_NOTIFICATIONS`**：在 Android 13+ 上显示前台会话通知与可选的本地崩溃诊断通知。
- **`WAKE_LOCK`**：仅在用户从通知栏手动开启唤醒锁时防止 CPU 休眠。
- **`VIBRATE`**：用于可选的终端响铃触觉反馈。
- **`SYSTEM_ALERT_WINDOW`（可选，默认关闭）**：仅当您在设置页主动开启后台悬浮快速返回图标时使用。

vroot **不申请**旧版外部存储权限（`READ_EXTERNAL_STORAGE`、`WRITE_EXTERNAL_STORAGE`、`MANAGE_EXTERNAL_STORAGE`）及受限权限 `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`。文件导入与导出均通过系统标准存储访问框架（`ACTION_OPEN_DOCUMENT` / `ACTION_CREATE_DOCUMENT`）与 `DocumentsProvider` 完成。

### 3. 本地存储与删除
所有容器根文件系统、终端配置文件与日志均保存在应用私有目录（`/data/user/0/com.vroot.app/files`）内。卸载应用或在系统设置中清除应用数据即可永久删除全部本地数据。

### 4. 联系方式
如有问题请在仓库提交 Issue：https://github.com/qwerty123yucy/vroot-app/issues
