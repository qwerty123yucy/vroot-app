package com.termux.shared.view;

import android.app.Activity;
import android.os.Build;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Android 13–16 (API 33–36) Predictive Back helper using only public Android SDK APIs.
 *
 * <p>On {@code targetSdkVersion >= 36}, Android enables Predictive Back by default and stops
 * invoking {@link Activity#onBackPressed()} unless an {@link OnBackInvokedCallback} is registered.
 */
public final class BackNavigationUtils {

    private BackNavigationUtils() {
    }

    /**
     * Registers a back handler at {@link OnBackInvokedDispatcher#PRIORITY_DEFAULT} on API 33+.
     *
     * @return An opaque registration token to pass to {@link #unregister(Activity, Object)},
     *         or {@code null} on API &lt; 33.
     */
    @Nullable
    public static Object register(@NonNull Activity activity, @NonNull Runnable onBack) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return null;
        }
        OnBackInvokedCallback callback = onBack::run;
        activity.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback);
        return callback;
    }

    /**
     * Unregisters a previously registered back callback token on API 33+ (idempotent).
     */
    public static void unregister(@NonNull Activity activity, @Nullable Object token) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !(token instanceof OnBackInvokedCallback)) {
            return;
        }
        try {
            activity.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) token);
        } catch (Exception ignored) {
        }
    }
}
