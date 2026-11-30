package com.termux.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.view.WindowManager;

import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.vroot.VRootContainerManager;
import com.termux.shared.logger.Logger;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight standalone initializer for {@code vroot} (replaces Termux's 30 MB Bionic bootstrap).
 * Unpacks only the 1.3 MB rescue rootfs on first launch via pure Java file I/O.
 */
final class TermuxInstaller {

    private static final String LOG_TAG = "VRootInstaller";
    private static final AtomicBoolean sRunning = new AtomicBoolean(false);
    @Nullable
    private static AlertDialog sActiveDialog;

    static void setupBootstrapIfNeeded(final Activity activity, final Runnable whenDone) {
        if (VRootContainerManager.isRescueInstalled(activity)) {
            whenDone.run();
            return;
        }
        if (!sRunning.compareAndSet(false, true)) {
            return;
        }

        new Thread(() -> {
            try {
                VRootContainerManager.ensureInitialized(activity);
                sRunning.set(false);
                activity.runOnUiThread(() -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        whenDone.run();
                    }
                });
            } catch (final Exception e) {
                sRunning.set(false);
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed to initialize vroot rescue environment", e);
                activity.runOnUiThread(() -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    try {
                        dismissActiveDialog();
                        sActiveDialog = new AlertDialog.Builder(activity)
                            .setTitle("vroot Initialization Error")
                            .setMessage(String.valueOf(e.getMessage()))
                            .setNegativeButton(R.string.bootstrap_error_abort, (d, w) -> {
                                d.dismiss();
                                activity.finish();
                            })
                            .setPositiveButton(R.string.bootstrap_error_try_again, (d, w) -> {
                                d.dismiss();
                                setupBootstrapIfNeeded(activity, whenDone);
                            })
                            .show();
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
