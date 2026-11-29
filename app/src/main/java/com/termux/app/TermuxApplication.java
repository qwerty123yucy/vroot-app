package com.termux.app;

import android.app.Application;

import com.termux.app.overlay.TermuxFloatingOverlayManager;
import com.termux.shared.crash.TermuxCrashUtils;
import com.termux.shared.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.logger.Logger;
import com.termux.shared.theme.TermuxThemeUtils;


public class TermuxApplication extends Application {
    public void onCreate() {
        super.onCreate();

        // Set crash handler for the app
        TermuxCrashUtils.setCrashHandler(this);

        // Set log level for the app
        setLogLevel();

        // Initialize app-wide day/night mode early for all activities and shell environments
        String nightMode = TermuxThemeUtils.resolveNightModeFromContext(this);
        TermuxThemeUtils.setDarkThemeActive(TermuxThemeUtils.shouldUseDarkTheme(this, nightMode));

        // Track foreground activities for the optional background floating Termux icon
        TermuxFloatingOverlayManager.init(this);
    }

    private void setLogLevel() {
        // Load the log level from shared preferences and set it to the {@link Logger.CURRENT_LOG_LEVEL}
        TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(getApplicationContext());
        if (preferences == null) return;
        preferences.setLogLevel(null, preferences.getLogLevel());
        Logger.logDebug("Starting Application");
    }
}

