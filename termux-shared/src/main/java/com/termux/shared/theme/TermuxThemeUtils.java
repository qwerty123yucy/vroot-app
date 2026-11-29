package com.termux.shared.theme;

import android.content.Context;
import android.content.res.Configuration;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.settings.properties.SharedProperties;
import com.termux.shared.settings.properties.TermuxPropertyConstants;

import java.io.File;
import java.util.Locale;
import java.util.Properties;

/**
 * Shared day/night theme resolution and state holder for Termux activities, dialogs, and shell env.
 */
public final class TermuxThemeUtils {

    public static final String NIGHT_MODE_SYSTEM = "system";
    public static final String NIGHT_MODE_DARK = "dark";
    public static final String NIGHT_MODE_LIGHT = "light";

    private static volatile boolean sDarkThemeInitialized = false;
    private static volatile boolean sDarkThemeActive = true;

    private TermuxThemeUtils() {}

    @Nullable
    public static String normalizeNightMode(@Nullable String raw) {
        if (raw == null) return null;
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) return null;
        switch (value) {
            case "system":
            case "auto":
                return NIGHT_MODE_SYSTEM;
            case "true":
            case "dark":
            case "night":
                return NIGHT_MODE_DARK;
            case "false":
            case "light":
            case "day":
                return NIGHT_MODE_LIGHT;
            default:
                return null;
        }
    }

    public static boolean isSystemNightModeEnabled(@Nullable Context context) {
        if (context == null || context.getResources() == null) return true;
        return (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
            == Configuration.UI_MODE_NIGHT_YES;
    }

    @NonNull
    public static String resolveNightMode(@Nullable String prefMode, @Nullable String propNightMode,
                                          @Nullable String propUseBlackUi) {
        String normalized = normalizeNightMode(prefMode);
        if (normalized != null) return normalized;
        normalized = normalizeNightMode(propNightMode);
        if (normalized != null) return normalized;
        normalized = normalizeNightMode(propUseBlackUi);
        if (normalized != null) return normalized;
        return NIGHT_MODE_SYSTEM;
    }

    @NonNull
    public static String resolveNightModeFromContext(@NonNull Context context) {
        String prefMode = null;
        TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(context);
        if (prefs != null) {
            prefMode = prefs.getNightMode();
        }
        String propNightMode = null;
        String propUseBlackUi = null;
        if (normalizeNightMode(prefMode) == null) {
            File propsFile = TermuxPropertyConstants.getTermuxPropertiesFile();
            if (propsFile != null) {
                Properties props = SharedProperties.getPropertiesFromFile(context, propsFile);
                if (props != null) {
                    propNightMode = props.getProperty(TermuxPropertyConstants.KEY_NIGHT_MODE);
                    propUseBlackUi = props.getProperty(TermuxPropertyConstants.KEY_USE_BLACK_UI);
                }
            }
        }
        return resolveNightMode(prefMode, propNightMode, propUseBlackUi);
    }

    public static boolean shouldUseDarkTheme(@Nullable Context context, @Nullable String mode) {
        String normalized = normalizeNightMode(mode);
        if (NIGHT_MODE_DARK.equals(normalized)) return true;
        if (NIGHT_MODE_LIGHT.equals(normalized)) return false;
        return isSystemNightModeEnabled(context);
    }

    public static void setDarkThemeActive(boolean isDark) {
        sDarkThemeActive = isDark;
        sDarkThemeInitialized = true;
    }

    public static boolean isDarkThemeActive() {
        return sDarkThemeActive;
    }

    public static boolean isDarkThemeActive(@Nullable Context context) {
        if (sDarkThemeInitialized) return sDarkThemeActive;
        if (context == null) return true;
        return shouldUseDarkTheme(context, resolveNightModeFromContext(context));
    }

    public static int getAlertDialogThemeResId(boolean isDark) {
        return isDark
            ? android.R.style.Theme_Material_Dialog_Alert
            : android.R.style.Theme_Material_Light_Dialog_Alert;
    }

    /**
     * Symmetric 3-state cycle guaranteeing that the first tap from {@link #NIGHT_MODE_SYSTEM}
     * immediately flips the visible appearance (Day <-> Night) while visiting all 3 states.
     */
    @NonNull
    public static String getNextCycleNightMode(@Nullable String currentMode, boolean systemIsDark) {
        String normalized = normalizeNightMode(currentMode);
        if (normalized == null || NIGHT_MODE_SYSTEM.equals(normalized)) {
            return systemIsDark ? NIGHT_MODE_LIGHT : NIGHT_MODE_DARK;
        }
        if (NIGHT_MODE_LIGHT.equals(normalized)) {
            return systemIsDark ? NIGHT_MODE_DARK : NIGHT_MODE_SYSTEM;
        }
        return systemIsDark ? NIGHT_MODE_SYSTEM : NIGHT_MODE_LIGHT;
    }

}
