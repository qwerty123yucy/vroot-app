package com.termux.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.view.WindowManager;

import com.termux.R;
import com.termux.app.vroot.VRootContainerManager;
import com.termux.shared.logger.Logger;

/**
 * Lightweight standalone initializer for {@code vroot} (replaces Termux's 30 MB Bionic bootstrap).
 * Unpacks only the 1.3 MB rescue rootfs on first launch via pure Java file I/O.
 */
final class TermuxInstaller {

    private static final String LOG_TAG = "VRootInstaller";

    static void setupBootstrapIfNeeded(final Activity activity, final Runnable whenDone) {
        if (VRootContainerManager.isRescueInstalled(activity)) {
            whenDone.run();
            return;
        }

        new Thread(() -> {
            try {
                VRootContainerManager.ensureInitialized(activity);
                activity.runOnUiThread(whenDone);
            } catch (final Exception e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed to initialize vroot rescue environment", e);
                activity.runOnUiThread(() -> {
                    try {
                        new AlertDialog.Builder(activity)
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

    static void setupStorageSymlinks(final Context context) {
        // Standalone vroot uses Storage Access Framework (SAF) and DocumentsProvider instead of legacy storage symlinks.
    }
}
