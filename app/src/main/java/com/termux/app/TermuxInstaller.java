package com.termux.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.termux.R;
import com.termux.app.vroot.VRootContainerManager;
import com.termux.shared.logger.Logger;
import com.termux.shared.view.ViewUtils;

/**
 * Standalone initializer for {@code vroot}:
 * <ul>
 *   <li>Unpacks the 1.3 MB built-in rescue rootfs via pure Java I/O (~0.1 s).</li>
 *   <li>When bundled with a seed Debian archive ({@code assets/debian-seed-arm64.tar.zst}) and no
 *       Debian rootfs exists yet, streams it directly into {@code libvroot.so --strict-id0 -l}
 *       with a live progress dialog and lands directly in Debian.</li>
 * </ul>
 */
final class TermuxInstaller {

    private static final String LOG_TAG = "VRootInstaller";

    static void setupBootstrapIfNeeded(final Activity activity, final Runnable whenDone) {
        final boolean needRescue = !VRootContainerManager.isRescueInstalled(activity);
        final boolean needSeedDebian = VRootContainerManager.needsSeedDebianInstall(activity);

        if (!needRescue && !needSeedDebian) {
            whenDone.run();
            return;
        }

        final AlertDialog progressDialog;
        final ProgressBar progressBar;
        final TextView statusText;

        if (needSeedDebian) {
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

            AlertDialog dlg = null;
            try {
                dlg = new AlertDialog.Builder(activity)
                    .setTitle("Setting up vroot")
                    .setView(box)
                    .setCancelable(false)
                    .create();
                dlg.show();
            } catch (WindowManager.BadTokenException ignored) {
            }
            progressDialog = dlg;
        } else {
            progressDialog = null;
            progressBar = null;
            statusText = null;
        }

        new Thread(() -> {
            try {
                VRootContainerManager.ensureInitialized(activity);
                if (needSeedDebian) {
                    VRootContainerManager.installBundledSeedDebian(activity, false, (done, total) -> {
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
                activity.runOnUiThread(() -> {
                    dismissQuietly(progressDialog);
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        whenDone.run();
                    }
                });
            } catch (final Exception e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed to initialize vroot environment", e);
                activity.runOnUiThread(() -> {
                    dismissQuietly(progressDialog);
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    try {
                        AlertDialog.Builder b = new AlertDialog.Builder(activity)
                            .setTitle("vroot Initialization Error")
                            .setMessage(String.valueOf(e.getMessage()))
                            .setNegativeButton(R.string.bootstrap_error_abort, (d, w) -> {
                                d.dismiss();
                                activity.finish();
                            })
                            .setPositiveButton(R.string.bootstrap_error_try_again, (d, w) -> {
                                d.dismiss();
                                setupBootstrapIfNeeded(activity, whenDone);
                            });
                        if (VRootContainerManager.isRescueInstalled(activity)) {
                            b.setNeutralButton("Open Rescue Shell", (d, w) -> {
                                d.dismiss();
                                whenDone.run();
                            });
                        }
                        b.show();
                    } catch (WindowManager.BadTokenException ignored) {
                    }
                });
            }
        }, "vroot-init").start();
    }

    private static void dismissQuietly(AlertDialog dialog) {
        if (dialog == null) return;
        try {
            if (dialog.isShowing()) dialog.dismiss();
        } catch (Exception ignored) {
        }
    }

    static void setupStorageSymlinks(final Context context) {
        // Standalone vroot uses Storage Access Framework (SAF) and DocumentsProvider instead of legacy storage symlinks.
    }
}
