package com.termux.app.fragments.settings;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.preference.Preference;
import androidx.preference.PreferenceCategory;
import androidx.preference.PreferenceDataStore;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.PreferenceManager;
import androidx.preference.PreferenceScreen;
import androidx.preference.SwitchPreferenceCompat;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.overlay.TermuxFloatingOverlayManager;
import com.termux.app.vroot.VRootContainerManager;
import com.termux.shared.android.SELinuxUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.packages.PermissionUtils;
import com.termux.shared.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.view.ViewUtils;

@Keep
public class TermuxPreferencesFragment extends PreferenceFragmentCompat {

    public static final String ARG_AUTO_REQUEST_FLOATING_OVERLAY = "auto_request_floating_overlay";
    private static final String STATE_PENDING_ENABLE_AFTER_PERMISSION = "state_pending_enable_after_permission";
    private static final String STATE_HANDLED_AUTO_REQUEST_ARG = "state_handled_auto_request_arg";
    private static final String LOG_TAG = "TermuxPreferencesFragment";

    private Preference mDebianStatusPreference;
    private Preference mBatteryOptimizationPreference;
    private FloatingOverlaySwitchPreference mFloatingOverlayPreference;
    private boolean mPendingEnableAfterPermission = false;
    private boolean mHandledAutoRequestArg = false;

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        if (savedInstanceState != null) {
            mPendingEnableAfterPermission = savedInstanceState.getBoolean(STATE_PENDING_ENABLE_AFTER_PERMISSION, false);
            mHandledAutoRequestArg = savedInstanceState.getBoolean(STATE_HANDLED_AUTO_REQUEST_ARG, false);
        }

        Context context = getContext();
        if (context == null) return;

        PreferenceManager preferenceManager = getPreferenceManager();
        preferenceManager.setPreferenceDataStore(TermuxPreferencesDataStore.getInstance(context));

        setPreferencesFromResource(R.xml.termux_preferences, rootKey);

        PreferenceScreen screen = getPreferenceScreen();
        if (screen != null) {
            PreferenceCategory containerCategory = new PreferenceCategory(context, null);
            containerCategory.setTitle("Container Runtime");
            containerCategory.setOrder(-20);
            screen.addPreference(containerCategory);

            mDebianStatusPreference = new Preference(context);
            mDebianStatusPreference.setTitle("Debian Rootfs Status");
            containerCategory.addPreference(mDebianStatusPreference);
            refreshDebianStatusSummary(context);

            Preference importPref = new Preference(context);
            importPref.setTitle("Import Debian Rootfs...");
            importPref.setSummary("Select a .tar.zst, .tar.xz, .tar.gz, or .tar ARM64 rootfs archive via system file picker");
            importPref.setOnPreferenceClickListener(p -> {
                Context ctx = getContext();
                if (ctx == null) return true;
                Intent intent = new Intent(ctx, TermuxActivity.class);
                intent.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                intent.putExtra(TermuxActivity.EXTRA_TRIGGER_IMPORT_ROOTFS, true);
                ctx.startActivity(intent);
                if (getActivity() != null) {
                    getActivity().finish();
                }
                return true;
            });
            containerCategory.addPreference(importPref);

            if (VRootContainerManager.hasBundledSeedDebian(context)) {
                Preference resetSeedPref = new Preference(context);
                resetSeedPref.setTitle("Reset to Built-in Seed Debian");
                resetSeedPref.setSummary("Reinstall the bundled clean Debian 13 (arm64) seed environment offline");
                resetSeedPref.setOnPreferenceClickListener(p -> {
                    Context ctx = getContext();
                    if (ctx != null) {
                        confirmAndResetSeedDebian(ctx);
                    }
                    return true;
                });
                containerCategory.addPreference(resetSeedPref);
            }

            Preference rescuePref = new Preference(context);
            rescuePref.setTitle("Open Rescue Shell");
            rescuePref.setSummary("Start a built-in static rescue session for container maintenance");
            rescuePref.setOnPreferenceClickListener(p -> {
                Context ctx = getContext();
                if (ctx == null) return true;
                Intent intent = new Intent(ctx, TermuxActivity.class);
                intent.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                intent.putExtra(TermuxActivity.EXTRA_TRIGGER_RESCUE_SESSION, true);
                ctx.startActivity(intent);
                if (getActivity() != null) {
                    getActivity().finish();
                }
                return true;
            });
            containerCategory.addPreference(rescuePref);

            PreferenceCategory bgCategory = new PreferenceCategory(context, null);
            bgCategory.setTitle("Background");
            bgCategory.setOrder(-10);
            screen.addPreference(bgCategory);

            mFloatingOverlayPreference = new FloatingOverlaySwitchPreference(context);
            mFloatingOverlayPreference.setTitle("Background Floating Icon");
            mFloatingOverlayPreference.setSummaryOff(
                "Disabled. Show a compact floating vroot icon when vroot goes to background (independent of wakelock).");
            mFloatingOverlayPreference.setSummaryOn(
                "Enabled. Floating vroot icon appears in background to prevent freezing; tap it to return.");
            bgCategory.addPreference(mFloatingOverlayPreference);
            syncFloatingOverlaySwitchState(context);

            mBatteryOptimizationPreference = new Preference(context);
            mBatteryOptimizationPreference.setTitle("Battery Optimization");
            mBatteryOptimizationPreference.setOnPreferenceClickListener(p -> {
                Context ctx = getContext();
                if (ctx != null) {
                    openBatteryOptimizationSettings(ctx);
                }
                return true;
            });
            bgCategory.addPreference(mBatteryOptimizationPreference);
            refreshBatteryOptimizationSummary(context);

            PreferenceCategory aboutCategory = new PreferenceCategory(context, null);
            aboutCategory.setTitle("About");
            aboutCategory.setOrder(100);
            screen.addPreference(aboutCategory);

            Preference aboutPref = new Preference(context);
            String verName = "0.3.0";
            try {
                PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
                if (pi != null && pi.versionName != null) verName = pi.versionName;
            } catch (Exception ignored) {
            }
            String selinux = SELinuxUtils.getContext();
            aboutPref.setTitle("vroot " + verName);
            aboutPref.setSummary("Package: " + context.getPackageName()
                + " (targetSdk " + context.getApplicationInfo().targetSdkVersion + ")\nSELinux: "
                + (selinux != null ? selinux : "unknown"));
            aboutCategory.addPreference(aboutPref);

            Preference privacyPref = new Preference(context);
            privacyPref.setTitle("Privacy & Open-Source Licenses");
            privacyPref.setSummary("Offline-first, zero telemetry; GPLv3 (vroot-app) & MIT (vroot)");
            privacyPref.setOnPreferenceClickListener(p -> {
                Context ctx = getContext();
                if (ctx != null) {
                    showPrivacyAndLicensesDialog(ctx);
                }
                return true;
            });
            aboutCategory.addPreference(privacyPref);
        }
    }

    private void refreshBatteryOptimizationSummary(@NonNull Context context) {
        if (mBatteryOptimizationPreference == null) return;
        boolean unrestricted = PermissionUtils.checkIfBatteryOptimizationsDisabled(context);
        mBatteryOptimizationPreference.setSummary(unrestricted
            ? "Unrestricted (background terminal sessions protected from battery throttling)"
            : "Optimized — tap to open Android Battery settings and set vroot to Unrestricted for long sessions");
    }

    private void openBatteryOptimizationSettings(@NonNull Context context) {
        try {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (ActivityNotFoundException e) {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + context.getPackageName())));
            } catch (ActivityNotFoundException ex) {
                Logger.showToast(context, "Unable to open battery settings", true);
            }
        }
    }

    private void showPrivacyAndLicensesDialog(@NonNull Context context) {
        new AlertDialog.Builder(context)
            .setTitle("Privacy & Licenses")
            .setMessage(
                "Privacy:\n"
                + "vroot runs entirely on your device. It does not collect analytics, crash telemetry, "
                + "advertising IDs, or personal data. Network access occurs only when you run commands inside the terminal.\n\n"
                + "Open-Source Licenses:\n"
                + "• vroot-app (Android terminal host, derived from Termux): GNU GPLv3\n"
                + "• vroot (AArch64 user-space container runtime): MIT License\n"
                + "• Bundled rescue utilities: BusyBox (GPLv2), Zstandard (BSD-3-Clause)\n"
                + "• Fonts: JetBrains Mono, Noto Sans Symbols 2, Nerd Fonts Symbols (SIL OFL 1.1)\n\n"
                + "Source: https://github.com/qwerty123yucy/vroot-app"
            )
            .setPositiveButton(android.R.string.ok, null)
            .show();
    }

    private void refreshDebianStatusSummary(@NonNull Context context) {
        if (mDebianStatusPreference == null) return;
        boolean debReady = VRootContainerManager.isDebianInstalled(context);
        boolean hasSeed = VRootContainerManager.hasBundledSeedDebian(context);
        if (debReady) {
            mDebianStatusPreference.setSummary(
                "Installed (" + VRootContainerManager.getDebianRootfsDir(context).getAbsolutePath() + ")"
                + (hasSeed ? "\nBuilt-in Debian 13 (arm64) seed available for offline reset" : ""));
        } else {
            mDebianStatusPreference.setSummary(hasSeed
                ? "Built-in Debian 13 (arm64) seed ready (will initialize on next session)"
                : "Not installed (currently using built-in rescue shell)");
        }
    }

    private void confirmAndResetSeedDebian(@NonNull Context context) {
        Activity activity = getActivity();
        if (activity == null || activity.isFinishing()) return;
        new AlertDialog.Builder(activity)
            .setTitle("Reset to Built-in Seed Debian?")
            .setMessage("This will replace the current Debian rootfs with a fresh built-in Debian 13 (arm64) environment. "
                + "All custom packages and files inside /root will be replaced.")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Reset", (d, w) -> runSeedDebianReset(activity))
            .show();
    }

    private void runSeedDebianReset(@NonNull Activity activity) {
        int pad = ViewUtils.dpToPx(activity, 20);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, pad);

        TextView statusText = new TextView(activity);
        statusText.setText("Resetting to built-in Debian 13 (arm64)...");
        statusText.setTextSize(14f);
        box.addView(statusText);

        ProgressBar progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setIndeterminate(true);
        progressBar.setMax(100);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        barLp.topMargin = ViewUtils.dpToPx(activity, 12);
        barLp.gravity = Gravity.CENTER_HORIZONTAL;
        box.addView(progressBar, barLp);

        AlertDialog dlg = null;
        try {
            dlg = new AlertDialog.Builder(activity)
                .setTitle("Installing Seed Debian")
                .setView(box)
                .setCancelable(false)
                .create();
            dlg.show();
        } catch (WindowManager.BadTokenException ignored) {
        }
        final AlertDialog progressDialog = dlg;

        new Thread(() -> {
            try {
                VRootContainerManager.installBundledSeedDebian(activity, true, (done, total) ->
                    activity.runOnUiThread(() -> {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        if (total > 0) {
                            int pct = (int) Math.min(100L, Math.max(0L, (done * 100L) / total));
                            progressBar.setIndeterminate(false);
                            progressBar.setProgress(pct);
                        }
                        statusText.setText("Extracting built-in Debian 13 (arm64)...\n"
                            + VRootContainerManager.formatProgressSummary(done, total));
                    }));
                activity.runOnUiThread(() -> {
                    if (progressDialog != null && progressDialog.isShowing()) {
                        try { progressDialog.dismiss(); } catch (Exception ignored) {}
                    }
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        refreshDebianStatusSummary(activity);
                        Logger.showToast(activity, "Built-in Debian 13 (arm64) installed", false);
                        Intent intent = new Intent(activity, TermuxActivity.class);
                        intent.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                        intent.putExtra(TermuxActivity.EXTRA_TRIGGER_NEW_SESSION, true);
                        activity.startActivity(intent);
                        activity.finish();
                    }
                });
            } catch (Exception e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed to reset built-in seed Debian", e);
                activity.runOnUiThread(() -> {
                    if (progressDialog != null && progressDialog.isShowing()) {
                        try { progressDialog.dismiss(); } catch (Exception ignored) {}
                    }
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        new AlertDialog.Builder(activity)
                            .setTitle("Seed Debian Reset Failed")
                            .setMessage(String.valueOf(e.getMessage()))
                            .setPositiveButton(android.R.string.ok, null)
                            .show();
                    }
                });
            }
        }, "vroot-seed-reset").start();
    }

    @Override
    public void onResume() {
        super.onResume();
        Context context = getContext();
        if (context == null) return;

        refreshDebianStatusSummary(context);
        refreshBatteryOptimizationSummary(context);

        if (!mHandledAutoRequestArg) {
            Bundle args = getArguments();
            if (args != null && args.getBoolean(ARG_AUTO_REQUEST_FLOATING_OVERLAY, false)) {
                mHandledAutoRequestArg = true;
                args.remove(ARG_AUTO_REQUEST_FLOATING_OVERLAY);
                handleEnableFloatingOverlayRequest(context);
                return;
            }
        }

        if (mPendingEnableAfterPermission) {
            mPendingEnableAfterPermission = false;
            boolean granted = PermissionUtils.checkDisplayOverOtherAppsPermission(context);
            TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(context);
            if (prefs != null) {
                prefs.setFloatingOverlayEnabled(granted);
            }
            TermuxFloatingOverlayManager.getInstance(context).syncPreferenceAndPermission(context);
            if (granted) {
                Logger.showToast(context, "Background floating icon enabled", false);
            } else {
                Logger.showToast(context, "Display over other apps permission not granted", false);
            }
        }

        syncFloatingOverlaySwitchState(context);
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean(STATE_PENDING_ENABLE_AFTER_PERMISSION, mPendingEnableAfterPermission);
        outState.putBoolean(STATE_HANDLED_AUTO_REQUEST_ARG, mHandledAutoRequestArg);
    }

    private void syncFloatingOverlaySwitchState(@NonNull Context context) {
        if (mFloatingOverlayPreference == null) return;
        TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(context);
        boolean active = prefs != null
            && prefs.isFloatingOverlayEnabled()
            && PermissionUtils.checkDisplayOverOtherAppsPermission(context);
        mFloatingOverlayPreference.setChecked(active);
    }

    private void handleEnableFloatingOverlayRequest(@NonNull Context context) {
        TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(context);
        if (prefs == null) return;

        if (PermissionUtils.checkDisplayOverOtherAppsPermission(context)) {
            prefs.setFloatingOverlayEnabled(true);
            TermuxFloatingOverlayManager.getInstance(context).syncPreferenceAndPermission(context);
            syncFloatingOverlaySwitchState(context);
        } else {
            syncFloatingOverlaySwitchState(context);
            new AlertDialog.Builder(context)
                .setTitle("Display Over Other Apps")
                .setMessage("The optional floating vroot icon lets you switch back to active terminal sessions with one tap. "
                    + "Granting 'Display over other apps' is completely optional and can be revoked anytime.")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("Open Settings", (d, w) -> {
                    mPendingEnableAfterPermission = true;
                    Intent intent = new Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + context.getPackageName())
                    );
                    try {
                        startActivity(intent);
                    } catch (ActivityNotFoundException e) {
                        mPendingEnableAfterPermission = false;
                        Logger.logStackTraceWithMessage(LOG_TAG, "Failed to open overlay permission settings", e);
                        Logger.showToast(context, "Unable to open overlay permission settings", true);
                    }
                })
                .show();
        }
    }

    private final class FloatingOverlaySwitchPreference extends SwitchPreferenceCompat {
        FloatingOverlaySwitchPreference(@NonNull Context context) {
            super(context, null);
        }

        @Override
        protected void onClick() {
            Context context = getContext();
            if (context == null) return;
            TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(context);
            if (prefs == null) return;

            if (isChecked()) {
                prefs.setFloatingOverlayEnabled(false);
                setChecked(false);
                TermuxFloatingOverlayManager.getInstance(context).syncPreferenceAndPermission(context);
            } else {
                handleEnableFloatingOverlayRequest(context);
            }
        }
    }
}

class TermuxPreferencesDataStore extends PreferenceDataStore {

    private final Context mContext;
    private final TermuxAppSharedPreferences mPreferences;

    private static TermuxPreferencesDataStore mInstance;

    private TermuxPreferencesDataStore(Context context) {
        mContext = context;
        mPreferences = TermuxAppSharedPreferences.build(context, true);
    }

    public static synchronized TermuxPreferencesDataStore getInstance(Context context) {
        if (mInstance == null) {
            mInstance = new TermuxPreferencesDataStore(context);
        }
        return mInstance;
    }

}
