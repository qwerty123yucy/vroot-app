package com.termux.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.vroot.VRootContainerManager;
import com.termux.shared.logger.Logger;
import com.termux.shared.view.ViewUtils;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Standalone initializer and optional seed-rootfs provisioner for {@code vroot}:
 * <ul>
 *   <li>Unpacks the 1.3 MB built-in rescue rootfs via pure Java I/O (~0.1 s).</li>
 *   <li>When bundled with a seed Debian archive ({@code assets/debian-seed-arm64.tar.zst}) and no
 *       Debian rootfs exists yet (or when an explicit offline reset is requested), streams it
 *       directly into {@code libvroot.so --strict-id0 -l} with a live progress dialog attached to
 *       {@link TermuxActivity} (rotation/foldable safe, dismissed cleanly in {@code onDestroy}).</li>
 * </ul>
 */
final class TermuxInstaller {

    private static final String LOG_TAG = "VRootInstaller";
    private static final AtomicBoolean sRunning = new AtomicBoolean(false);
    @Nullable
    private static AlertDialog sActiveDialog;

    static void setupBootstrapIfNeeded(final Activity activity, final Runnable whenDone) {
        final boolean needRescue = !VRootContainerManager.isRescueInstalled(activity);
        final boolean needSeedDebian = VRootContainerManager.needsSeedDebianInstall(activity);

        if (!needRescue && !needSeedDebian) {
            whenDone.run();
            return;
        }

        runProvisioning(activity, needSeedDebian, false, "Setting up vroot", whenDone, true);
    }

    static void resetToSeedDebian(final Activity activity, final Runnable onSuccess) {
        runProvisioning(activity, true, true, "Resetting Seed Debian", onSuccess, false);
    }

    private static void runProvisioning(final Activity activity,
                                        final boolean installSeedDebian,
                                        final boolean forceOverwrite,
                                        final String dialogTitle,
                                        final Runnable whenDone,
                                        final boolean fatalOnAbort) {
        if (!sRunning.compareAndSet(false, true)) {
            return;
        }

        final ProgressBar progressBar;
        final TextView statusText;

        dismissActiveDialog();
        if (installSeedDebian) {
            int pad = ViewUtils.dpToPx(activity, 20);
            LinearLayout box = new LinearLayout(activity);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(pad, pad, pad, pad);

            statusText = new TextView(activity);
            statusText.setText("Preparing built-in Debian 13 (arm64)...");
            statusText.setTextSize(14f);
            box.addView(statusText);

            progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
            progressBar.setIndeterminate(true);
            progressBar.setMax(100);
            LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            barLp.topMargin = ViewUtils.dpToPx(activity, 12);
            barLp.gravity = Gravity.CENTER_HORIZONTAL;
            box.addView(progressBar, barLp);

            try {
                AlertDialog dlg = new AlertDialog.Builder(activity)
                    .setTitle(dialogTitle)
                    .setView(box)
                    .setCancelable(false)
                    .create();
                dlg.show();
                sActiveDialog = dlg;
            } catch (WindowManager.BadTokenException ignored) {
            }
        } else {
            progressBar = null;
            statusText = null;
        }

        new Thread(() -> {
            try {
                VRootContainerManager.ensureInitialized(activity);
                if (installSeedDebian) {
                    VRootContainerManager.installBundledSeedDebian(activity, forceOverwrite, (done, total) -> {
                        if (progressBar == null || statusText == null) return;
                        activity.runOnUiThread(() -> {
                            if (activity.isFinishing() || activity.isDestroyed()) return;
                            if (total > 0) {
                                int pct = (int) Math.min(100L, Math.max(0L, (done * 100L) / total));
                                progressBar.setIndeterminate(false);
                                progressBar.setProgress(pct);
                            }
                            statusText.setText("Extracting built-in Debian 13 (arm64)...\n"
                                + VRootContainerManager.formatProgressSummary(done, total));
                        });
                    });
                }
                sRunning.set(false);
                activity.runOnUiThread(() -> {
                    dismissActiveDialog();
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        whenDone.run();
                    }
                });
            } catch (final Exception e) {
                sRunning.set(false);
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed to provision vroot environment", e);
                activity.runOnUiThread(() -> {
                    dismissActiveDialog();
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    try {
                        AlertDialog.Builder b = new AlertDialog.Builder(activity)
                            .setTitle("vroot Initialization Error")
                            .setMessage(String.valueOf(e.getMessage()))
                            .setNegativeButton(fatalOnAbort ? R.string.bootstrap_error_abort : android.R.string.cancel, (d, w) -> {
                                d.dismiss();
                                if (fatalOnAbort) {
                                    activity.finish();
                                }
                            })
                            .setPositiveButton(R.string.bootstrap_error_try_again, (d, w) -> {
                                d.dismiss();
                                runProvisioning(activity, installSeedDebian, forceOverwrite, dialogTitle, whenDone, fatalOnAbort);
                            });
                        if (fatalOnAbort && VRootContainerManager.isRescueInstalled(activity)) {
                            b.setNeutralButton("Open Rescue Shell", (d, w) -> {
                                d.dismiss();
                                whenDone.run();
                            });
                        }
                        sActiveDialog = b.show();
                    } catch (WindowManager.BadTokenException ignored) {
                    }
                });
            }
        }, "vroot-init").start();
    }

    static void dismissActiveDialog() {
        AlertDialog dlg = sActiveDialog;
        sActiveDialog = null;
        if (dlg != null) {
            try {
                if (dlg.isShowing()) dlg.dismiss();
            } catch (Exception ignored) {
            }
        }
    }

    static void setupStorageSymlinks(final Context context) {
        // Standalone vroot uses Storage Access Framework (SAF) and DocumentsProvider instead of legacy storage symlinks.
    }
}
