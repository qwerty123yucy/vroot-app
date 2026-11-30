# Privacy Policy — vroot (`com.vroot.app`)

Effective date: 2026-11-29

## 1. Data Collection

**vroot does not collect, store, transmit, or sell any personal data, analytics, advertising identifiers, or crash telemetry.**

The app operates entirely offline inside your Android device's application sandbox.

## 2. Permissions Used

- **`INTERNET` & `ACCESS_NETWORK_STATE`**: Used solely when you explicitly execute network commands inside your local Linux terminal (such as `apt`, `curl`, `git`, or `ssh`). The host Android app itself does not connect to any analytics or tracking servers.
- **`FOREGROUND_SERVICE` & `FOREGROUND_SERVICE_SPECIAL_USE`**: Keeps user-initiated interactive terminal sessions and local container processes alive while you switch between apps, accompanied by an ongoing system notification.
- **`POST_NOTIFICATIONS`**: Displays the foreground terminal session notification and optional crash diagnostics notification on Android 13+.
- **`WAKE_LOCK`**: Optionally keeps the CPU awake while a user explicitly enables wakelock from the session notification.
- **`VIBRATE`**: Optional haptic feedback for terminal bell events.
- **`SYSTEM_ALERT_WINDOW` (optional, disabled by default)**: Used only if you explicitly enable the background floating quick-return icon in Settings.

vroot does **not** request legacy external storage permissions (`READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`, `MANAGE_EXTERNAL_STORAGE`) or `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`. Importing or exporting files uses the standard Android Storage Access Framework (`ACTION_OPEN_DOCUMENT` / `ACTION_CREATE_DOCUMENT`) and `DocumentsProvider`.

## 3. Local Storage & Deletion

All container root filesystems, terminal settings, and logs live strictly inside the app's private storage (`/data/user/0/com.vroot.app/files`). Uninstalling vroot or clearing app data in Android Settings permanently deletes all local data.

## 4. Contact

For questions or privacy inquiries, please open an issue at:
https://github.com/qwerty123yucy/vroot-app/issues
