package com.termux.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.content.res.Configuration;
import android.content.res.TypedArray;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.view.ContextMenu;
import android.view.ContextMenu.ContextMenuInfo;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.RelativeLayout;
import android.widget.Space;
import android.widget.Toast;

import com.termux.R;
import com.termux.app.terminal.TermuxActivityRootView;
import com.termux.app.terminal.ThemeModeDrawable;
import com.termux.app.vroot.VRootContainerManager;
import com.termux.shared.activities.ReportActivity;
import com.termux.shared.models.ExecutionCommand;
import com.termux.shared.shell.TermuxSession;
import com.termux.shared.packages.PermissionUtils;
import com.termux.shared.data.DataUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_ACTIVITY;
import com.termux.app.activities.HelpActivity;
import com.termux.app.activities.SettingsActivity;
import com.termux.shared.settings.preferences.TermuxAppSharedPreferences;
import com.termux.app.terminal.TermuxSessionsListViewController;
import com.termux.app.terminal.io.TerminalToolbarViewPager;
import com.termux.app.terminal.TermuxTerminalSessionClient;
import com.termux.app.terminal.TermuxTerminalViewClient;
import com.termux.shared.terminal.io.extrakeys.ExtraKeysView;
import com.termux.app.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.interact.TextInputDialogUtils;
import com.termux.shared.view.BackNavigationUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.theme.TermuxThemeUtils;
import com.termux.shared.view.ViewUtils;
import com.termux.terminal.TerminalColors;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.app.utils.CrashUtils;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.viewpager.widget.ViewPager;

/**
 * A terminal emulator activity.
 * <p/>
 * See
 * <ul>
 * <li>http://www.mongrel-phones.com.au/default/how_to_make_a_local_service_and_bind_to_it_in_android</li>
 * <li>https://code.google.com/p/android/issues/detail?id=6426</li>
 * </ul>
 * about memory leaks.
 */
public final class TermuxActivity extends Activity implements ServiceConnection {

    /**
     * The connection to the {@link TermuxService}. Requested in {@link #onCreate(Bundle)} with a call to
     * {@link #bindService(Intent, ServiceConnection, int)}, and obtained and stored in
     * {@link #onServiceConnected(ComponentName, IBinder)}.
     */
    TermuxService mTermuxService;

    /**
     * The {@link TerminalView} shown in  {@link TermuxActivity} that displays the terminal.
     */
    TerminalView mTerminalView;

    /**
     *  The {@link TerminalViewClient} interface implementation to allow for communication between
     *  {@link TerminalView} and {@link TermuxActivity}.
     */
    TermuxTerminalViewClient mTermuxTerminalViewClient;

    /**
     *  The {@link TerminalSessionClient} interface implementation to allow for communication between
     *  {@link TerminalSession} and {@link TermuxActivity}.
     */
    TermuxTerminalSessionClient mTermuxTerminalSessionClient;

    /**
     * Termux app shared preferences manager.
     */
    private TermuxAppSharedPreferences mPreferences;

    /**
     * Termux app shared properties manager, loaded from termux.properties
     */
    private TermuxAppSharedProperties mProperties;

    /**
     * The root view of the {@link TermuxActivity}.
     */
    TermuxActivityRootView mTermuxActivityRootView;

    /**
     * The space at the bottom of {@link @mTermuxActivityRootView} of the {@link TermuxActivity}.
     */
    View mTermuxActivityBottomSpaceView;

    /**
     * The terminal extra keys view.
     */
    ExtraKeysView mExtraKeysView;

    /**
     * The termux sessions list controller.
     */
    TermuxSessionsListViewController mTermuxSessionListViewController;

    private DrawerLayout.DrawerListener mSessionsDrawerListener;
    private boolean mSessionsDrawerVisible = false;
    private boolean mSessionTitlesStale = false;

    private static boolean sLauncherShortcutsPublished = false;

    /**
     * The {@link TermuxActivity} broadcast receiver for various things like terminal style configuration changes.
     */
    private final BroadcastReceiver mTermuxActivityBroadcastReceiver = new TermuxActivityBroadcastReceiver();

    /**
     * The last toast shown, used cancel current toast before showing new in {@link #showToast(String, boolean)}.
     */
    Toast mLastToast;

    /**
     * If between onResume() and onStop(). Note that only one session is in the foreground of the terminal view at the
     * time, so if the session causing a change is not in the foreground it should probably be treated as background.
     */
    private boolean mIsVisible;

    /**
     * If onResume() was called after onCreate().
     */
    private boolean isOnResumeAfterOnCreate = false;

    /**
     * The {@link TermuxActivity} is in an invalid state and must not be run.
     */
    private boolean mIsInvalidState;

    private int mNavBarHeight;

    private int mTerminalToolbarDefaultHeight;

    private String mNightMode = TermuxThemeUtils.NIGHT_MODE_SYSTEM;
    private boolean mIsDarkTheme = true;
    private boolean mSystemBarsInitialized = false;
    private int mLastSystemBarBgColor;
    private int mLastSystemBarNavColor;
    private ImageButton mThemeToggleButton;
    private ThemeModeDrawable mThemeModeDrawable;

    private static final int COLOR_LIGHT_DRAWER_BG = 0xFFF3EDE0;
    private static final int COLOR_DARK_DRAWER_BG = 0xFF141414;
    private static final int COLOR_LIGHT_DRAWER_TEXT = 0xFF2C2925;
    private static final int COLOR_DARK_DRAWER_TEXT = 0xFFF2F2F2;
    private static final int COLOR_LIGHT_ICON_TINT = 0xFF3A352E;
    private static final int COLOR_DARK_ICON_TINT = 0xFFEAEAEA;
    private static final int COLOR_LIGHT_TOOLBAR_BG = 0xFFEDE6D6;
    private static final int COLOR_DARK_TOOLBAR_BG = 0xFF000000;
    private static final int COLOR_LIGHT_EXTRA_KEY_TEXT = 0xFF2C2925;
    private static final int COLOR_LIGHT_EXTRA_KEY_ACTIVE_TEXT = 0xFF0F766E;
    private static final int COLOR_LIGHT_EXTRA_KEY_ACTIVE_BG = 0xFFD8CEBA;
    private static final int COLOR_DARK_EXTRA_KEY_ACTIVE_BG = 0xFF4A4A4A;
    private static final int COLOR_LIGHT_INPUT_HINT = 0xFF7D756A;
    private static final int COLOR_DARK_INPUT_HINT = 0xFF9E9E9E;


    private static final int CONTEXT_MENU_SELECT_URL_ID = 0;
    private static final int CONTEXT_MENU_SHARE_TRANSCRIPT_ID = 1;
    private static final int CONTEXT_MENU_SHARE_SELECTED_TEXT = 10;
    private static final int CONTEXT_MENU_AUTOFILL_USERNAME = 11;
    private static final int CONTEXT_MENU_AUTOFILL_PASSWORD = 2;
    private static final int CONTEXT_MENU_RESET_TERMINAL_ID = 3;
    private static final int CONTEXT_MENU_KILL_PROCESS_ID = 4;
    private static final int CONTEXT_MENU_STYLING_ID = 5;
    private static final int CONTEXT_MENU_TOGGLE_KEEP_SCREEN_ON = 6;
    private static final int CONTEXT_MENU_HELP_ID = 7;
    private static final int CONTEXT_MENU_SETTINGS_ID = 8;
    private static final int CONTEXT_MENU_REPORT_ID = 9;
    private static final int CONTEXT_MENU_RESCUE_SESSION_ID = 12;

    public static final String EXTRA_TRIGGER_IMPORT_ROOTFS = "com.vroot.app.extra.TRIGGER_IMPORT_ROOTFS";
    public static final String EXTRA_TRIGGER_RESCUE_SESSION = "com.vroot.app.extra.TRIGGER_RESCUE_SESSION";
    public static final String EXTRA_TRIGGER_NEW_SESSION = "com.vroot.app.extra.TRIGGER_NEW_SESSION";

    private static final java.util.concurrent.atomic.AtomicBoolean sPendingConfirmedSeedReset =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * Requests an in-process confirmed reset to the bundled seed Debian environment and brings
     * {@link TermuxActivity} to the front. External Intents cannot trigger a container reset.
     */
    public static void requestConfirmedSeedDebianReset(@NonNull Activity fromActivity) {
        sPendingConfirmedSeedReset.set(true);
        try {
            Intent intent = new Intent(fromActivity, TermuxActivity.class);
            intent.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            fromActivity.startActivity(intent);
            fromActivity.finish();
        } catch (RuntimeException e) {
            sPendingConfirmedSeedReset.set(false);
            throw e;
        }
    }

    private static final int REQUEST_IMPORT_ROOTFS_ARCHIVE = 4101;
    private static final int REQUEST_POST_NOTIFICATIONS = 4102;
    private static final int RECEIVER_NOT_EXPORTED_FLAG = 0x4;
    private static boolean sRequestedPostNotifications = false;
    private Uri mPendingImportUri = null;
    private boolean mPendingRescueSession = false;
    private boolean mPendingNewSession = false;
    private boolean mPendingSeedReset = false;
    private Object mBackCallbackToken = null;

    private static final String ARG_TERMINAL_TOOLBAR_TEXT_INPUT = "terminal_toolbar_text_input";

    private static final String LOG_TAG = "TermuxActivity";

    @Override
    public void onCreate(Bundle savedInstanceState) {

        Logger.logDebug(LOG_TAG, "onCreate");
        isOnResumeAfterOnCreate = true;

        // Check if a crash happened on last run of the app and show a
        // notification with the crash details if it did
        CrashUtils.notifyAppCrashOnLastRun(this, LOG_TAG);

        // Delete ReportInfo serialized object files from cache older than 14 days
        ReportActivity.deleteReportInfoFilesOlderThanXDays(this, 14, false);

        // Load termux shared properties
        mProperties = new TermuxAppSharedProperties(this);

        TermuxAppSharedPreferences earlyPrefs = TermuxAppSharedPreferences.build(this);
        mNightMode = resolveEffectiveNightMode(earlyPrefs);
        mIsDarkTheme = TermuxThemeUtils.shouldUseDarkTheme(this, mNightMode);
        TermuxThemeUtils.setDarkThemeActive(mIsDarkTheme);
        setActivityTheme();

        super.onCreate(savedInstanceState);

        setContentView(R.layout.activity_termux);

        // Load termux shared preferences
        // This will also fail if TermuxConstants.TERMUX_PACKAGE_NAME does not equal applicationId
        mPreferences = TermuxAppSharedPreferences.build(this, true);
        if (mPreferences == null) {
            // An AlertDialog should have shown to kill the app, so we don't continue running activity code
            mIsInvalidState = true;
            return;
        }

        mNightMode = resolveEffectiveNightMode(mPreferences);
        mIsDarkTheme = TermuxThemeUtils.shouldUseDarkTheme(this, mNightMode);
        TermuxThemeUtils.setDarkThemeActive(mIsDarkTheme);

        setMargins();

        mTermuxActivityRootView = findViewById(R.id.activity_termux_root_view);
        mTermuxActivityRootView.setActivity(this);
        mTermuxActivityBottomSpaceView = findViewById(R.id.activity_termux_bottom_space_view);
        mTermuxActivityRootView.setOnApplyWindowInsetsListener(new TermuxActivityRootView.WindowInsetsListener());

        View content = findViewById(android.R.id.content);
        content.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                mNavBarHeight = insets.getInsets(WindowInsets.Type.systemBars()).bottom;
            } else {
                mNavBarHeight = insets.getSystemWindowInsetBottom();
            }
            return insets;
        });

        mBackCallbackToken = BackNavigationUtils.register(this, this::handleBackNavigation);

        if (mProperties.isUsingFullScreen()) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        }

        setTermuxTerminalViewAndClients();

        setTerminalToolbarView(savedInstanceState);

        setSettingsButtonView();

        setThemeToggleButtonView();

        setNewSessionButtonView();

        setToggleKeyboardView();

        applyTheme(false);

        registerForContextMenu(mTerminalView);

        // Start the {@link TermuxService} and make it run regardless of who is bound to it
        Intent serviceIntent = new Intent(this, TermuxService.class);
        startService(serviceIntent);

        // Attempt to bind to the service, this will call the {@link #onServiceConnected(ComponentName, IBinder)}
        // callback if it succeeds.
        if (!bindService(serviceIntent, this, 0))
            throw new RuntimeException("bindService() failed");

        // Send the {@link TermuxConstants#BROADCAST_TERMUX_OPENED} broadcast to notify apps that Termux
        // app has been opened.
        TermuxUtils.sendTermuxOpenedBroadcast(this);
    }

    @Override
    public void onStart() {
        super.onStart();

        Logger.logDebug(LOG_TAG, "onStart");

        if (mIsInvalidState) return;

        mIsVisible = true;

        refreshThemeIfNeeded(getResources().getConfiguration(), true);

        if (mTermuxTerminalSessionClient != null)
            mTermuxTerminalSessionClient.onStart();

        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onStart();

        if (mPreferences.isTerminalMarginAdjustmentEnabled())
            addTermuxActivityRootViewGlobalLayoutListener();

        registerTermuxActivityBroadcastReceiver();
    }

    @Override
    public void onResume() {
        super.onResume();

        Logger.logVerbose(LOG_TAG, "onResume");

        if (mIsInvalidState) return;

        if (mTermuxTerminalSessionClient != null)
            mTermuxTerminalSessionClient.onResume();

        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onResume();

        isOnResumeAfterOnCreate = false;

        registerLauncherShortcutsIfSupported();
        consumePendingImportIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        consumePendingImportIntent(intent);
    }

    private void registerLauncherShortcutsIfSupported() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1 || sLauncherShortcutsPublished) return;
        try {
            ShortcutManager sm = getSystemService(ShortcutManager.class);
            if (sm == null) return;

            Intent newSessionIntent = new Intent(Intent.ACTION_VIEW, null, this, TermuxActivity.class);
            newSessionIntent.putExtra(EXTRA_TRIGGER_NEW_SESSION, true);
            ShortcutInfo newSessionShortcut = new ShortcutInfo.Builder(this, "vroot_new_session")
                .setShortLabel("New Session")
                .setLongLabel("New Session")
                .setIcon(Icon.createWithResource(this, R.drawable.ic_new_session))
                .setIntent(newSessionIntent)
                .build();

            Intent rescueIntent = new Intent(Intent.ACTION_VIEW, null, this, TermuxActivity.class);
            rescueIntent.putExtra(EXTRA_TRIGGER_RESCUE_SESSION, true);
            ShortcutInfo rescueShortcut = new ShortcutInfo.Builder(this, "vroot_rescue_shell")
                .setShortLabel("Rescue Shell")
                .setLongLabel("Rescue Shell")
                .setIcon(Icon.createWithResource(this, R.drawable.ic_new_session))
                .setIntent(rescueIntent)
                .build();

            java.util.List<ShortcutInfo> list = new java.util.ArrayList<>(2);
            list.add(newSessionShortcut);
            list.add(rescueShortcut);
            sm.setDynamicShortcuts(list);
            sLauncherShortcutsPublished = true;
        } catch (Exception e) {
            Logger.logWarn(LOG_TAG, "Failed to register launcher shortcuts: " + e.getMessage());
        }
    }

    private void consumePendingImportIntent(@Nullable Intent intent) {
        if (sPendingConfirmedSeedReset.getAndSet(false)) {
            if (mTermuxService != null && mTermuxTerminalSessionClient != null) {
                triggerSeedDebianReset();
            } else {
                mPendingSeedReset = true;
            }
            return;
        }
        if (intent == null) return;
        boolean fromHistory = (intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0;

        boolean wantImport = !fromHistory && intent.getBooleanExtra(EXTRA_TRIGGER_IMPORT_ROOTFS, false);
        boolean wantRescue = !fromHistory && intent.getBooleanExtra(EXTRA_TRIGGER_RESCUE_SESSION, false);
        boolean wantNew = !fromHistory && intent.getBooleanExtra(EXTRA_TRIGGER_NEW_SESSION, false);

        intent.removeExtra(EXTRA_TRIGGER_IMPORT_ROOTFS);
        intent.removeExtra(EXTRA_TRIGGER_RESCUE_SESSION);
        intent.removeExtra(EXTRA_TRIGGER_NEW_SESSION);

        if (wantImport) {
            launchRootfsArchivePicker();
        }
        if (wantRescue) {
            if (mTermuxService != null && mTermuxTerminalSessionClient != null) {
                mTermuxTerminalSessionClient.addNewVRootModeSession(
                    VRootContainerManager.SessionMode.RESCUE, "rescue");
                getDrawer().closeDrawers();
            } else {
                mPendingRescueSession = true;
            }
        } else if (wantNew) {
            if (mTermuxService != null && mTermuxTerminalSessionClient != null) {
                mTermuxTerminalSessionClient.addNewSession(false, null);
                getDrawer().closeDrawers();
            } else {
                mPendingNewSession = true;
            }
        }
    }

    @Override
    protected void onStop() {
        super.onStop();

        Logger.logDebug(LOG_TAG, "onStop");

        if (mIsInvalidState) return;

        mIsVisible = false;

        if (mTermuxTerminalSessionClient != null)
            mTermuxTerminalSessionClient.onStop();

        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onStop();

        removeTermuxActivityRootViewGlobalLayoutListener();

        unregisterTermuxActivityBroadcastReceiever();
        mSessionsDrawerVisible = false;
        if (mTermuxSessionListViewController != null)
            mTermuxSessionListViewController.stopAutoRefresh();
        getDrawer().closeDrawers();
    }

    @Override
    public void onDestroy() {
        TermuxInstaller.dismissActiveDialog();
        BackNavigationUtils.unregister(this, mBackCallbackToken);
        mBackCallbackToken = null;
        super.onDestroy();

        Logger.logDebug(LOG_TAG, "onDestroy");

        if (mIsInvalidState) return;

        DrawerLayout drawer = getDrawer();
        if (drawer != null && mSessionsDrawerListener != null) {
            drawer.removeDrawerListener(mSessionsDrawerListener);
            mSessionsDrawerListener = null;
        }
        if (mTermuxSessionListViewController != null) {
            mTermuxSessionListViewController.destroy();
            mTermuxSessionListViewController = null;
        }

        if (mTermuxService != null) {
            // Do not leave service and session clients with references to activity.
            mTermuxService.unsetTermuxTerminalSessionClient();
            mTermuxService = null;
        }

        try {
            unbindService(this);
        } catch (Exception e) {
            // ignore.
        }
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle savedInstanceState) {
        super.onSaveInstanceState(savedInstanceState);
        saveTerminalToolbarTextInput(savedInstanceState);
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (mIsInvalidState) return;
        refreshThemeIfNeeded(newConfig, true);
    }





    /**
     * Part of the {@link ServiceConnection} interface. The service is bound with
     * {@link #bindService(Intent, ServiceConnection, int)} in {@link #onCreate(Bundle)} which will cause a call to this
     * callback method.
     */
    @Override
    public void onServiceConnected(ComponentName componentName, IBinder service) {

        Logger.logDebug(LOG_TAG, "onServiceConnected");

        mTermuxService = ((TermuxService.LocalBinder) service).service;

        setTermuxSessionsListView();

        if (mTermuxService.isTermuxSessionsEmpty()) {
            if (mIsVisible) {
                requestPostNotificationsIfNeeded();
                TermuxInstaller.setupBootstrapIfNeeded(TermuxActivity.this, () -> {
                    if (mTermuxService == null) return; // Activity might have been destroyed.
                    try {
                        if (mPendingRescueSession) {
                            mPendingRescueSession = false;
                            mPendingNewSession = false;
                            mTermuxTerminalSessionClient.addNewVRootModeSession(
                                VRootContainerManager.SessionMode.RESCUE, "rescue");
                        } else {
                            mPendingNewSession = false;
                            Bundle bundle = getIntent().getExtras();
                            boolean launchFailsafe = false;
                            if (bundle != null) {
                                launchFailsafe = bundle.getBoolean(TERMUX_ACTIVITY.EXTRA_FAILSAFE_SESSION, false);
                            }
                            mTermuxTerminalSessionClient.addNewSession(launchFailsafe, null);
                        }
                    } catch (WindowManager.BadTokenException e) {
                        // Activity finished - ignore.
                    }
                });
            } else {
                // The service connected while not in foreground - just bail out.
                finishActivityIfNotFinishing();
            }
        } else {
            if (mPendingRescueSession) {
                mPendingRescueSession = false;
                mPendingNewSession = false;
                mTermuxTerminalSessionClient.addNewVRootModeSession(
                    VRootContainerManager.SessionMode.RESCUE, "rescue");
            } else if (mPendingNewSession) {
                mPendingNewSession = false;
                mTermuxTerminalSessionClient.addNewSession(false, null);
            } else {
                Intent i = getIntent();
                if (i != null && Intent.ACTION_RUN.equals(i.getAction())) {
                    boolean isFailSafe = i.getBooleanExtra(TERMUX_ACTIVITY.EXTRA_FAILSAFE_SESSION, false);
                    mTermuxTerminalSessionClient.addNewSession(isFailSafe, null);
                } else {
                    mTermuxTerminalSessionClient.setCurrentSession(mTermuxTerminalSessionClient.getCurrentStoredSessionOrLast());
                }
            }
        }

        // Update the {@link TerminalSession} and {@link TerminalEmulator} clients.
        mTermuxService.setTermuxTerminalSessionClient(mTermuxTerminalSessionClient);

        // Sync active palette to all bound sessions (including sessions restored from background).
        mTermuxTerminalSessionClient.checkForColors(false);
        termuxSessionListNotifyUpdated();
        if (mTermuxSessionListViewController != null) {
            mTermuxSessionListViewController.refreshProcessInfoNow();
        }

        if (mPendingSeedReset) {
            mPendingSeedReset = false;
            triggerSeedDebianReset();
        }
        if (mPendingImportUri != null) {
            Uri pending = mPendingImportUri;
            mPendingImportUri = null;
            startRootfsImportFromUri(pending);
        }
    }

    private void triggerSeedDebianReset() {
        if (VRootContainerManager.isContainerMutationRunning()) {
            showToast("A container import or reset is already in progress", true);
            return;
        }
        stopActiveDebianSessions();
        getDrawer().closeDrawers();
        TermuxInstaller.resetToSeedDebian(this, () -> {
            if (mTermuxService == null || mTermuxTerminalSessionClient == null) return;
            mTermuxTerminalSessionClient.addNewSession(false, null);
            getDrawer().closeDrawers();
            showToast("Built-in Debian 13 (arm64) installed", false);
        });
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {

        Logger.logDebug(LOG_TAG, "onServiceDisconnected");

        // Respect being stopped from the {@link TermuxService} notification action.
        finishActivityIfNotFinishing();
    }





    public boolean isDarkTheme() {
        return mIsDarkTheme;
    }

    private String resolveEffectiveNightMode(@Nullable TermuxAppSharedPreferences prefs) {
        String prefMode = prefs != null ? prefs.getNightMode() : null;
        String propNightMode = mProperties != null ? mProperties.getRawNightModeProperty() : null;
        String propBlackUi = mProperties != null ? mProperties.getRawUseBlackUIProperty() : null;
        return TermuxThemeUtils.resolveNightMode(prefMode, propNightMode, propBlackUi);
    }

    private boolean resolveIsDarkForConfig(@Nullable Configuration config) {
        if (TermuxThemeUtils.NIGHT_MODE_DARK.equals(mNightMode)) return true;
        if (TermuxThemeUtils.NIGHT_MODE_LIGHT.equals(mNightMode)) return false;
        if (config != null) {
            return (config.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        }
        return TermuxThemeUtils.isSystemNightModeEnabled(this);
    }

    private void refreshThemeIfNeeded(@Nullable Configuration config, boolean notifyMode2031) {
        boolean newIsDark = resolveIsDarkForConfig(config);
        if (newIsDark != mIsDarkTheme) {
            mIsDarkTheme = newIsDark;
            applyTheme(notifyMode2031);
        }
    }

    private void applyTheme(boolean notifyMode2031) {
        TermuxThemeUtils.setDarkThemeActive(mIsDarkTheme);
        setActivityTheme();
        setDrawerTheme();
        applyTerminalToolbarTheme();
        if (mTermuxTerminalSessionClient != null) {
            mTermuxTerminalSessionClient.checkForColors(notifyMode2031);
        }
    }

    private void setActivityTheme() {
        if (mIsDarkTheme) {
            this.setTheme(R.style.Theme_Termux_Black);
        } else {
            this.setTheme(R.style.Theme_Termux);
        }
    }

    private void setDrawerTheme() {
        View leftDrawer = findViewById(R.id.left_drawer);
        if (leftDrawer != null) {
            leftDrawer.setBackgroundColor(mIsDarkTheme ? COLOR_DARK_DRAWER_BG : COLOR_LIGHT_DRAWER_BG);
        }

        int iconTint = mIsDarkTheme ? COLOR_DARK_ICON_TINT : COLOR_LIGHT_ICON_TINT;
        ImageButton settingsButton = findViewById(R.id.settings_button);
        if (settingsButton != null) {
            settingsButton.setColorFilter(iconTint);
        }
        if (mThemeModeDrawable != null) {
            mThemeModeDrawable.setMode(mNightMode);
            mThemeModeDrawable.setTintColor(iconTint);
        }
        if (mThemeToggleButton != null) {
            mThemeToggleButton.setContentDescription(getThemeModeToastLabel());
        }

        int buttonTextColor = mIsDarkTheme ? COLOR_DARK_DRAWER_TEXT : COLOR_LIGHT_DRAWER_TEXT;
        Button toggleKeyboardButton = findViewById(R.id.toggle_keyboard_button);
        if (toggleKeyboardButton != null) {
            toggleKeyboardButton.setTextColor(buttonTextColor);
        }
        Button newSessionButton = findViewById(R.id.new_session_button);
        if (newSessionButton != null) {
            newSessionButton.setTextColor(buttonTextColor);
        }

        termuxSessionListNotifyUpdated();
    }

    private void applyTerminalToolbarTheme() {
        ViewPager toolbar = getTerminalToolbarViewPager();
        if (toolbar != null) {
            toolbar.setBackgroundColor(mIsDarkTheme ? COLOR_DARK_TOOLBAR_BG : COLOR_LIGHT_TOOLBAR_BG);
            EditText input = toolbar.findViewById(R.id.terminal_toolbar_text_input);
            applyTerminalToolbarTextInputTheme(input);
        }
        if (mExtraKeysView != null) {
            applyExtraKeysTheme(mExtraKeysView, true);
        }
    }

    public void applyExtraKeysTheme(@Nullable ExtraKeysView extraKeysView, boolean repaintExisting) {
        if (extraKeysView == null) return;
        int textColor = mIsDarkTheme ? ExtraKeysView.DEFAULT_BUTTON_TEXT_COLOR : COLOR_LIGHT_EXTRA_KEY_TEXT;
        int activeTextColor = mIsDarkTheme ? ExtraKeysView.DEFAULT_BUTTON_ACTIVE_TEXT_COLOR : COLOR_LIGHT_EXTRA_KEY_ACTIVE_TEXT;
        int bgColor = ExtraKeysView.DEFAULT_BUTTON_BACKGROUND_COLOR;
        int activeBgColor = mIsDarkTheme ? COLOR_DARK_EXTRA_KEY_ACTIVE_BG : COLOR_LIGHT_EXTRA_KEY_ACTIVE_BG;
        if (repaintExisting) {
            extraKeysView.applyButtonColors(textColor, activeTextColor, bgColor, activeBgColor);
            com.termux.app.terminal.io.TermuxTerminalExtraKeys.syncScrollKeyState(this);
        } else {
            extraKeysView.setButtonColors(textColor, activeTextColor, bgColor, activeBgColor);
        }
    }

    public void applyTerminalToolbarTextInputTheme(@Nullable EditText editText) {
        if (editText == null) return;
        editText.setTextColor(mIsDarkTheme ? Color.WHITE : COLOR_LIGHT_EXTRA_KEY_TEXT);
        editText.setHintTextColor(mIsDarkTheme ? COLOR_DARK_INPUT_HINT : COLOR_LIGHT_INPUT_HINT);
    }

    @SuppressWarnings("deprecation")
    public void updateSystemBarsAndScrollbarForBackground(int bgColor) {
        Window window = getWindow();
        if (window == null) return;

        boolean isLightBg = TerminalColors.isLightColor(bgColor);
        ViewPager toolbar = getTerminalToolbarViewPager();
        int navBgColor = (toolbar != null && toolbar.getVisibility() == View.VISIBLE)
            ? (mIsDarkTheme ? COLOR_DARK_TOOLBAR_BG : COLOR_LIGHT_TOOLBAR_BG)
            : bgColor;
        if (mSystemBarsInitialized && bgColor == mLastSystemBarBgColor && navBgColor == mLastSystemBarNavColor) {
            return;
        }
        mSystemBarsInitialized = true;
        mLastSystemBarBgColor = bgColor;
        mLastSystemBarNavColor = navBgColor;
        boolean isLightNav = TerminalColors.isLightColor(navBgColor);

        if (mTermuxActivityRootView != null) {
            mTermuxActivityRootView.setBackgroundColor(bgColor);
        }

        window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
            | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.setStatusBarColor(bgColor);
        window.setNavigationBarColor(navBgColor);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.setStatusBarContrastEnforced(false);
            window.setNavigationBarContrastEnforced(false);
        }

        applySystemBarsAppearance(window, isLightBg, isLightNav);
        View decor = window.getDecorView();
        if (!decor.isAttachedToWindow()) {
            decor.post(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    applySystemBarsAppearance(window, isLightBg, isLightNav);
                }
            });
        }

        if (mTerminalView != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            GradientDrawable thumb = new GradientDrawable();
            thumb.setColor(isLightBg ? 0x552C2925 : 0x66FFFFFF);
            int widthPx = Math.max(1, Math.round(4f * getResources().getDisplayMetrics().density));
            thumb.setSize(widthPx, -1);
            mTerminalView.setVerticalScrollbarThumbDrawable(thumb);
        }
    }

    @SuppressWarnings("deprecation")
    private void applySystemBarsAppearance(@NonNull Window window, boolean isLightStatus, boolean isLightNav) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                int appearance = (isLightStatus ? WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS : 0)
                    | (isLightNav ? WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS : 0);
                controller.setSystemBarsAppearance(appearance,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
            }
        } else {
            View decor = window.getDecorView();
            int flags = decor.getSystemUiVisibility();
            if (isLightStatus) flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            else flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (isLightNav) flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                else flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            decor.setSystemUiVisibility(flags);
        }
    }

    private String getThemeModeToastLabel() {
        if (TermuxThemeUtils.NIGHT_MODE_LIGHT.equals(mNightMode)) {
            return "Theme: Day";
        } else if (TermuxThemeUtils.NIGHT_MODE_DARK.equals(mNightMode)) {
            return "Theme: Night";
        } else {
            return "Theme: Auto (" + (mIsDarkTheme ? "Night" : "Day") + ")";
        }
    }

    private void setMargins() {
        RelativeLayout relativeLayout = findViewById(R.id.activity_termux_root_relative_layout);
        int marginHorizontal = mProperties.getTerminalMarginHorizontal();
        int marginVertical = mProperties.getTerminalMarginVertical();
        ViewUtils.setLayoutMarginsInDp(relativeLayout, marginHorizontal, marginVertical, marginHorizontal, marginVertical);
    }



    public void addTermuxActivityRootViewGlobalLayoutListener() {
        getTermuxActivityRootView().getViewTreeObserver().addOnGlobalLayoutListener(getTermuxActivityRootView());
    }

    public void removeTermuxActivityRootViewGlobalLayoutListener() {
        if (getTermuxActivityRootView() != null)
            getTermuxActivityRootView().getViewTreeObserver().removeOnGlobalLayoutListener(getTermuxActivityRootView());
    }



    private void setTermuxTerminalViewAndClients() {
        // Set termux terminal view and session clients
        mTermuxTerminalSessionClient = new TermuxTerminalSessionClient(this);
        mTermuxTerminalViewClient = new TermuxTerminalViewClient(this, mTermuxTerminalSessionClient);

        // Set termux terminal view
        mTerminalView = findViewById(R.id.terminal_view);
        mTerminalView.setTerminalViewClient(mTermuxTerminalViewClient);

        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onCreate();

        if (mTermuxTerminalSessionClient != null)
            mTermuxTerminalSessionClient.onCreate();
    }

    private void setTermuxSessionsListView() {
        if (mTermuxSessionListViewController != null) {
            mTermuxSessionListViewController.destroy();
        }
        ListView termuxSessionsListView = findViewById(R.id.terminal_sessions_list);
        mTermuxSessionListViewController = new TermuxSessionsListViewController(this, mTermuxService.getTermuxSessions());
        termuxSessionsListView.setAdapter(mTermuxSessionListViewController);
        termuxSessionsListView.setOnItemClickListener(mTermuxSessionListViewController);
        termuxSessionsListView.setOnItemLongClickListener(mTermuxSessionListViewController);

        DrawerLayout drawer = getDrawer();
        if (drawer != null) {
            if (mSessionsDrawerListener != null) {
                drawer.removeDrawerListener(mSessionsDrawerListener);
            }
            View leftDrawer = findViewById(R.id.left_drawer);
            mSessionsDrawerVisible = leftDrawer != null && drawer.isDrawerVisible(leftDrawer);
            if (mSessionsDrawerVisible) {
                mTermuxSessionListViewController.startAutoRefresh();
            }
            mSessionsDrawerListener = new DrawerLayout.SimpleDrawerListener() {
                @Override
                public void onDrawerSlide(@NonNull View drawerView, float slideOffset) {
                    if (slideOffset > 0f && !mSessionsDrawerVisible) {
                        mSessionsDrawerVisible = true;
                        flushDeferredSessionTitles();
                        if (mTermuxSessionListViewController != null) {
                            mTermuxSessionListViewController.refreshProcessInfoNow();
                        }
                    } else if (slideOffset == 0f && mSessionsDrawerVisible) {
                        mSessionsDrawerVisible = false;
                        if (mTermuxSessionListViewController != null) {
                            mTermuxSessionListViewController.stopAutoRefresh();
                        }
                    }
                }

                @Override
                public void onDrawerOpened(@NonNull View drawerView) {
                    mSessionsDrawerVisible = true;
                    flushDeferredSessionTitles();
                    if (mTermuxSessionListViewController != null) {
                        mTermuxSessionListViewController.startAutoRefresh();
                    }
                }

                @Override
                public void onDrawerClosed(@NonNull View drawerView) {
                    mSessionsDrawerVisible = false;
                    if (mTermuxSessionListViewController != null) {
                        mTermuxSessionListViewController.stopAutoRefresh();
                    }
                }
            };
            drawer.addDrawerListener(mSessionsDrawerListener);
        }
    }



    private void setTerminalToolbarView(Bundle savedInstanceState) {
        final ViewPager terminalToolbarViewPager = getTerminalToolbarViewPager();
        if (mPreferences.shouldShowTerminalToolbar()) terminalToolbarViewPager.setVisibility(View.VISIBLE);

        ViewGroup.LayoutParams layoutParams = terminalToolbarViewPager.getLayoutParams();
        mTerminalToolbarDefaultHeight = layoutParams.height;

        setTerminalToolbarHeight();

        String savedTextInput = null;
        if (savedInstanceState != null)
            savedTextInput = savedInstanceState.getString(ARG_TERMINAL_TOOLBAR_TEXT_INPUT);

        terminalToolbarViewPager.setAdapter(new TerminalToolbarViewPager.PageAdapter(this, savedTextInput));
        terminalToolbarViewPager.addOnPageChangeListener(new TerminalToolbarViewPager.OnPageChangeListener(this, terminalToolbarViewPager));
    }

    private void setTerminalToolbarHeight() {
        final ViewPager terminalToolbarViewPager = getTerminalToolbarViewPager();
        if (terminalToolbarViewPager == null) return;

        ViewGroup.LayoutParams layoutParams = terminalToolbarViewPager.getLayoutParams();
        layoutParams.height = (int) Math.round(mTerminalToolbarDefaultHeight *
            (mProperties.getExtraKeysInfo() == null ? 0 : mProperties.getExtraKeysInfo().getMatrix().length) *
            mProperties.getTerminalToolbarHeightScaleFactor());
        terminalToolbarViewPager.setLayoutParams(layoutParams);
        if (mTerminalView != null) mTerminalView.onToolbarGeometryChanged();
    }

    public void toggleTerminalToolbar() {
        final ViewPager terminalToolbarViewPager = getTerminalToolbarViewPager();
        if (terminalToolbarViewPager == null) return;

        final boolean showNow = mPreferences.toogleShowTerminalToolbar();
        Logger.showToast(this, (showNow ? getString(R.string.msg_enabling_terminal_toolbar) : getString(R.string.msg_disabling_terminal_toolbar)), true);
        terminalToolbarViewPager.setVisibility(showNow ? View.VISIBLE : View.GONE);
        if (mTerminalView != null) mTerminalView.onToolbarGeometryChanged();
        if (mTermuxTerminalSessionClient != null) mTermuxTerminalSessionClient.updateBackgroundColor();
        if (showNow && isTerminalToolbarTextInputViewSelected()) {
            // Focus the text input view if just revealed.
            findViewById(R.id.terminal_toolbar_text_input).requestFocus();
        }
    }

    private void saveTerminalToolbarTextInput(Bundle savedInstanceState) {
        if (savedInstanceState == null) return;

        final EditText textInputView =  findViewById(R.id.terminal_toolbar_text_input);
        if (textInputView != null) {
            String textInput = textInputView.getText().toString();
            if (!textInput.isEmpty()) savedInstanceState.putString(ARG_TERMINAL_TOOLBAR_TEXT_INPUT, textInput);
        }
    }



    private void setSettingsButtonView() {
        ImageButton settingsButton = findViewById(R.id.settings_button);
        settingsButton.setOnClickListener(v -> {
            startActivity(new Intent(this, SettingsActivity.class));
        });
    }

    private void setThemeToggleButtonView() {
        ImageButton settingsButton = findViewById(R.id.settings_button);
        if (settingsButton == null || !(settingsButton.getParent() instanceof LinearLayout)) return;

        LinearLayout header = (LinearLayout) settingsButton.getParent();
        Space spacer = new Space(this);
        header.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        int sizePx = Math.round(40f * getResources().getDisplayMetrics().density);
        mThemeModeDrawable = new ThemeModeDrawable();
        mThemeToggleButton = new ImageButton(this);
        mThemeToggleButton.setImageDrawable(mThemeModeDrawable);
        mThemeToggleButton.setScaleType(ImageButton.ScaleType.FIT_CENTER);
        mThemeToggleButton.setPadding(0, 0, 0, 0);

        TypedArray ta = obtainStyledAttributes(new int[]{android.R.attr.selectableItemBackgroundBorderless});
        int bgRes = ta.getResourceId(0, 0);
        ta.recycle();
        if (bgRes != 0) {
            mThemeToggleButton.setBackgroundResource(bgRes);
        } else {
            mThemeToggleButton.setBackground(null);
        }

        mThemeToggleButton.setOnClickListener(v -> {
            boolean systemIsDark = TermuxThemeUtils.isSystemNightModeEnabled(this);
            mNightMode = TermuxThemeUtils.getNextCycleNightMode(mNightMode, systemIsDark);
            if (mPreferences != null) {
                mPreferences.setNightMode(mNightMode);
            }
            mIsDarkTheme = resolveIsDarkForConfig(getResources().getConfiguration());
            applyTheme(true);
            showToast(getThemeModeToastLabel(), false);
        });

        mThemeToggleButton.setOnLongClickListener(v -> {
            mNightMode = TermuxThemeUtils.NIGHT_MODE_SYSTEM;
            if (mPreferences != null) {
                mPreferences.setNightMode(mNightMode);
            }
            mIsDarkTheme = resolveIsDarkForConfig(getResources().getConfiguration());
            applyTheme(true);
            showToast(getThemeModeToastLabel(), false);
            return true;
        });

        header.addView(mThemeToggleButton, new LinearLayout.LayoutParams(sizePx, sizePx));
    }

    private void setNewSessionButtonView() {
        View newSessionButton = findViewById(R.id.new_session_button);
        newSessionButton.setOnClickListener(v -> mTermuxTerminalSessionClient.addNewSession(false, null));
        newSessionButton.setOnLongClickListener(v -> {
            String[] items = new String[]{
                "Named Session...",
                "Rescue Shell (vroot)",
                "Host Shell (/system/bin/sh)"
            };
            new AlertDialog.Builder(TermuxActivity.this, TermuxThemeUtils.getAlertDialogThemeResId(mIsDarkTheme))
                .setTitle("New Session")
                .setItems(items, (dialog, which) -> {
                    if (which == 0) {
                        TextInputDialogUtils.textInput(TermuxActivity.this, R.string.title_create_named_session, null,
                            R.string.action_create_named_session_confirm,
                            text -> mTermuxTerminalSessionClient.addNewSession(false, text),
                            -1, null, -1, null, null);
                    } else if (which == 1) {
                        mTermuxTerminalSessionClient.addNewVRootModeSession(
                            VRootContainerManager.SessionMode.RESCUE, "rescue");
                    } else if (which == 2) {
                        mTermuxTerminalSessionClient.addNewSession(true, "host");
                    }
                })
                .show();
            return true;
        });
    }

    private void setToggleKeyboardView() {
        findViewById(R.id.toggle_keyboard_button).setOnClickListener(v -> {
            mTermuxTerminalViewClient.onToggleSoftKeyboardRequest();
            getDrawer().closeDrawers();
        });

        findViewById(R.id.toggle_keyboard_button).setOnLongClickListener(v -> {
            toggleTerminalToolbar();
            return true;
        });
    }





    @SuppressLint("RtlHardcoded")
    private void handleBackNavigation() {
        if (mTerminalView != null && mTerminalView.isSelectingText()) {
            mTerminalView.stopTextSelectionMode();
        } else if (getDrawer().isDrawerOpen(Gravity.LEFT)) {
            getDrawer().closeDrawers();
        } else {
            getDrawer().openDrawer(Gravity.LEFT);
        }
    }

    @SuppressLint("RtlHardcoded")
    @Override
    public void onBackPressed() {
        handleBackNavigation();
    }

    public void finishActivityIfNotFinishing() {
        // prevent duplicate calls to finish() if called from multiple places
        if (!TermuxActivity.this.isFinishing()) {
            finish();
        }
    }

    /** Show a toast and dismiss the last one if still visible. */
    public void showToast(String text, boolean longDuration) {
        if (text == null || text.isEmpty()) return;
        if (mLastToast != null) mLastToast.cancel();
        mLastToast = Toast.makeText(TermuxActivity.this, text, longDuration ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT);
        mLastToast.show();
    }



    @Override
    public void onCreateContextMenu(ContextMenu menu, View v, ContextMenuInfo menuInfo) {
        TerminalSession currentSession = getCurrentSession();
        if (currentSession == null) return;

        boolean autoFillEnabled = mTerminalView.isAutoFillEnabled();

        menu.add(Menu.NONE, CONTEXT_MENU_SELECT_URL_ID, Menu.NONE, R.string.action_select_url);
        menu.add(Menu.NONE, CONTEXT_MENU_SHARE_TRANSCRIPT_ID, Menu.NONE, R.string.action_share_transcript);
        if (!DataUtils.isNullOrEmpty(mTerminalView.getStoredSelectedText()))
            menu.add(Menu.NONE, CONTEXT_MENU_SHARE_SELECTED_TEXT, Menu.NONE, R.string.action_share_selected_text);
        if (autoFillEnabled)
            menu.add(Menu.NONE, CONTEXT_MENU_AUTOFILL_USERNAME, Menu.NONE, R.string.action_autofill_username);
        if (autoFillEnabled)
            menu.add(Menu.NONE, CONTEXT_MENU_AUTOFILL_PASSWORD, Menu.NONE, R.string.action_autofill_password);
        menu.add(Menu.NONE, CONTEXT_MENU_RESET_TERMINAL_ID, Menu.NONE, R.string.action_reset_terminal);
        menu.add(Menu.NONE, CONTEXT_MENU_KILL_PROCESS_ID, Menu.NONE, getResources().getString(R.string.action_kill_process, getCurrentSession().getPid())).setEnabled(currentSession.isRunning());
        menu.add(Menu.NONE, CONTEXT_MENU_RESCUE_SESSION_ID, Menu.NONE, "Rescue Shell");
        menu.add(Menu.NONE, CONTEXT_MENU_STYLING_ID, Menu.NONE, "Import Debian Rootfs");
        menu.add(Menu.NONE, CONTEXT_MENU_TOGGLE_KEEP_SCREEN_ON, Menu.NONE, R.string.action_toggle_keep_screen_on).setCheckable(true).setChecked(mPreferences.shouldKeepScreenOn());
        menu.add(Menu.NONE, CONTEXT_MENU_HELP_ID, Menu.NONE, R.string.action_open_help);
        menu.add(Menu.NONE, CONTEXT_MENU_SETTINGS_ID, Menu.NONE, R.string.action_open_settings);
        menu.add(Menu.NONE, CONTEXT_MENU_REPORT_ID, Menu.NONE, R.string.action_report_issue);
    }

    /** Hook system menu to show context menu instead. */
    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        mTerminalView.showContextMenu();
        return false;
    }

    @Override
    public boolean onContextItemSelected(MenuItem item) {
        TerminalSession session = getCurrentSession();

        switch (item.getItemId()) {
            case CONTEXT_MENU_SELECT_URL_ID:
                mTermuxTerminalViewClient.showUrlSelection();
                return true;
            case CONTEXT_MENU_SHARE_TRANSCRIPT_ID:
                mTermuxTerminalViewClient.shareSessionTranscript();
                return true;
            case CONTEXT_MENU_SHARE_SELECTED_TEXT:
                mTermuxTerminalViewClient.shareSelectedText();
                return true;
            case CONTEXT_MENU_AUTOFILL_USERNAME:
                mTerminalView.requestAutoFillUsername();
                return true;
            case CONTEXT_MENU_AUTOFILL_PASSWORD:
                mTerminalView.requestAutoFillPassword();
                return true;
            case CONTEXT_MENU_RESET_TERMINAL_ID:
                onResetTerminalSession(session);
                return true;
            case CONTEXT_MENU_KILL_PROCESS_ID:
                showKillSessionDialog(session);
                return true;
            case CONTEXT_MENU_RESCUE_SESSION_ID:
                if (mTermuxTerminalSessionClient != null) {
                    mTermuxTerminalSessionClient.addNewVRootModeSession(
                        VRootContainerManager.SessionMode.RESCUE, "rescue");
                }
                return true;
            case CONTEXT_MENU_STYLING_ID:
                showStylingDialog();
                return true;
            case CONTEXT_MENU_TOGGLE_KEEP_SCREEN_ON:
                toggleKeepScreenOn();
                return true;
            case CONTEXT_MENU_HELP_ID:
                startActivity(new Intent(this, HelpActivity.class));
                return true;
            case CONTEXT_MENU_SETTINGS_ID:
                startActivity(new Intent(this, SettingsActivity.class));
                return true;
            case CONTEXT_MENU_REPORT_ID:
                mTermuxTerminalViewClient.reportIssueFromTranscript();
                return true;
            default:
                return super.onContextItemSelected(item);
        }
    }

    @Override
    public void onContextMenuClosed(Menu menu) {
        super.onContextMenuClosed(menu);
        // onContextMenuClosed() is triggered twice if back button is pressed to dismiss instead of tap for some reason
        mTerminalView.onContextMenuClosed(menu);
    }

    private void showKillSessionDialog(TerminalSession session) {
        if (session == null) return;

        final AlertDialog.Builder b = new AlertDialog.Builder(this, TermuxThemeUtils.getAlertDialogThemeResId(mIsDarkTheme));
        b.setIcon(android.R.drawable.ic_dialog_alert);
        b.setMessage(R.string.title_confirm_kill_process);
        b.setPositiveButton(android.R.string.yes, (dialog, id) -> {
            dialog.dismiss();
            session.finishIfRunning();
        });
        b.setNegativeButton(android.R.string.no, null);
        b.show();
    }

    private void onResetTerminalSession(TerminalSession session) {
        if (session != null) {
            session.reset();
            showToast(getResources().getString(R.string.msg_terminal_reset), true);

            if (mTermuxTerminalSessionClient != null)
                mTermuxTerminalSessionClient.onResetTerminalSession();
        }
    }

    private void showStylingDialog() {
        launchRootfsArchivePicker();
    }

    public void launchRootfsArchivePicker() {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        picker.setType("*/*");
        try {
            startActivityForResult(picker, REQUEST_IMPORT_ROOTFS_ARCHIVE);
        } catch (ActivityNotFoundException e) {
            showToast("System file picker not available", true);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_IMPORT_ROOTFS_ARCHIVE && resultCode == RESULT_OK && data != null) {
            Uri uri = data.getData();
            if (uri != null) {
                startRootfsImportFromUri(uri);
            }
        }
    }

    private void stopActiveDebianSessions() {
        if (mTermuxService == null) return;
        String debianRootfsPath = VRootContainerManager.getDebianRootfsDir(this).getAbsolutePath();
        java.util.List<TermuxSession> snapshot = new java.util.ArrayList<>(mTermuxService.getTermuxSessions());
        for (TermuxSession ts : snapshot) {
            if (ts == null) continue;
            if (VRootContainerManager.isDebianSessionCommand(ts.getExecutionCommand(), debianRootfsPath)) {
                TerminalSession session = ts.getTerminalSession();
                if (session != null) {
                    session.finishIfRunning();
                    mTermuxService.removeTermuxSession(session);
                }
            }
        }
    }

    private void startRootfsImportFromUri(@NonNull Uri archiveUri) {
        if (mTermuxService == null || mTermuxTerminalSessionClient == null) {
            mPendingImportUri = archiveUri;
            return;
        }
        if (VRootContainerManager.isContainerMutationRunning()) {
            showToast("A container import or reset is already in progress", true);
            return;
        }
        try {
            stopActiveDebianSessions();
            ExecutionCommand cmd = VRootContainerManager.startSafImportCommand(
                this, TermuxService.getNextExecutionId(), archiveUri);
            TermuxSession importSession = mTermuxService.createTermuxSession(cmd, "import");
            if (importSession != null) {
                VRootContainerManager.registerActiveImportSession(importSession.getTerminalSession());
                mTermuxTerminalSessionClient.setCurrentSession(importSession.getTerminalSession());
                getDrawer().closeDrawers();
            }
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to start rootfs import", e);
            showToast("Import error: " + e.getMessage(), true);
        }
    }

    private void requestPostNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT < 33 || sRequestedPostNotifications) return;
        sRequestedPostNotifications = true;
        final String perm = "android.permission.POST_NOTIFICATIONS";
        if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{perm}, REQUEST_POST_NOTIFICATIONS);
        }
    }
    private void toggleKeepScreenOn() {
        if (mTerminalView.getKeepScreenOn()) {
            mTerminalView.setKeepScreenOn(false);
            mPreferences.setKeepScreenOn(false);
        } else {
            mTerminalView.setKeepScreenOn(true);
            mPreferences.setKeepScreenOn(true);
        }
    }



    public int getNavBarHeight() {
        return mNavBarHeight;
    }

    public TermuxActivityRootView getTermuxActivityRootView() {
        return mTermuxActivityRootView;
    }

    public View getTermuxActivityBottomSpaceView() {
        return mTermuxActivityBottomSpaceView;
    }

    public ExtraKeysView getExtraKeysView() {
        return mExtraKeysView;
    }

    public void setExtraKeysView(ExtraKeysView extraKeysView) {
        mExtraKeysView = extraKeysView;
    }

    public DrawerLayout getDrawer() {
        return (DrawerLayout) findViewById(R.id.drawer_layout);
    }

    public ViewPager getTerminalToolbarViewPager() {
        return (ViewPager) findViewById(R.id.terminal_toolbar_view_pager);
    }

    public boolean isTerminalViewSelected() {
        return getTerminalToolbarViewPager().getCurrentItem() == 0;
    }

    public boolean isTerminalToolbarTextInputViewSelected() {
        return getTerminalToolbarViewPager().getCurrentItem() == 1;
    }

    public void termuxSessionListNotifyUpdated() {
        mSessionTitlesStale = false;
        if (mTermuxSessionListViewController != null) {
            mTermuxSessionListViewController.notifyDataSetChanged();
        }
    }

    /** Title changes leave the row count intact, so the hidden drawer list can catch up when shown. */
    public void termuxSessionListNotifyTitleChanged() {
        if (mSessionsDrawerVisible) {
            termuxSessionListNotifyUpdated();
        } else {
            mSessionTitlesStale = true;
        }
    }

    private void flushDeferredSessionTitles() {
        if (mSessionTitlesStale) termuxSessionListNotifyUpdated();
    }

    public boolean isVisible() {
        return mIsVisible;
    }

    public boolean isOnResumeAfterOnCreate() {
        return isOnResumeAfterOnCreate;
    }

    public TermuxService getTermuxService() {
        return mTermuxService;
    }

    public TerminalView getTerminalView() {
        return mTerminalView;
    }

    public TermuxTerminalViewClient getTermuxTerminalViewClient() {
        return mTermuxTerminalViewClient;
    }

    public TermuxTerminalSessionClient getTermuxTerminalSessionClient() {
        return mTermuxTerminalSessionClient;
    }

    @Nullable
    public TerminalSession getCurrentSession() {
        if (mTerminalView != null)
            return mTerminalView.getCurrentSession();
        else
            return null;
    }

    public TermuxAppSharedPreferences getPreferences() {
        return mPreferences;
    }

    public TermuxAppSharedProperties getProperties() {
        return mProperties;
    }

    public static void updateTermuxActivityStyling(Context context) {
        Intent stylingIntent = new Intent(TERMUX_ACTIVITY.ACTION_RELOAD_STYLE);
        stylingIntent.setPackage(context.getPackageName());
        context.sendBroadcast(stylingIntent);
    }

    private void registerTermuxActivityBroadcastReceiver() {
        IntentFilter intentFilter = new IntentFilter();
        intentFilter.addAction(TERMUX_ACTIVITY.ACTION_RELOAD_STYLE);

        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(mTermuxActivityBroadcastReceiver, intentFilter, RECEIVER_NOT_EXPORTED_FLAG);
        } else {
            registerReceiver(mTermuxActivityBroadcastReceiver, intentFilter);
        }
    }

    private void unregisterTermuxActivityBroadcastReceiever() {
        unregisterReceiver(mTermuxActivityBroadcastReceiver);
    }

    class TermuxActivityBroadcastReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;

            if (mIsVisible) {
                if (TERMUX_ACTIVITY.ACTION_RELOAD_STYLE.equals(intent.getAction())) {
                    Logger.logDebug(LOG_TAG, "Received intent to reload styling");
                    reloadActivityStyling();
                }
            }
        }
    }

    private void reloadActivityStyling() {
        if (mProperties != null) {
            mProperties.loadTermuxPropertiesFromDisk();

            String propMode = TermuxThemeUtils.normalizeNightMode(mProperties.getRawNightModeProperty());
            if (propMode != null && mPreferences != null) {
                mPreferences.setNightMode(propMode);
            }
            mNightMode = resolveEffectiveNightMode(mPreferences);
            mIsDarkTheme = resolveIsDarkForConfig(getResources().getConfiguration());
            TermuxThemeUtils.setDarkThemeActive(mIsDarkTheme);
            setActivityTheme();
            setDrawerTheme();
            applyTerminalToolbarTheme();

            if (mExtraKeysView != null) {
                mExtraKeysView.setButtonTextAllCaps(mProperties.shouldExtraKeysTextBeAllCaps());
                applyExtraKeysTheme(mExtraKeysView, false);
                mExtraKeysView.reload(mProperties.getExtraKeysInfo());
                com.termux.app.terminal.io.TermuxTerminalExtraKeys.syncScrollKeyState(this);
            }
        }

        setMargins();
        setTerminalToolbarHeight();

        if (mTermuxTerminalSessionClient != null)
            mTermuxTerminalSessionClient.onReload();

        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onReload();

        if (mTermuxService != null)
            mTermuxService.setTerminalTranscriptRows();
    }



    public static void startTermuxActivity(@NonNull final Context context) {
        context.startActivity(newInstance(context));
    }

    public static Intent newInstance(@NonNull final Context context) {
        Intent intent = new Intent(context, TermuxActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return intent;
    }

}
