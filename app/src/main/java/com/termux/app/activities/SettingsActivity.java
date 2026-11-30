package com.termux.app.activities;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;

import com.termux.R;
import com.termux.app.fragments.settings.TermuxPreferencesFragment;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.theme.TermuxThemeUtils;
import com.termux.shared.view.BackNavigationUtils;
import com.termux.shared.view.ViewUtils;

public class SettingsActivity extends AppCompatActivity implements
    PreferenceFragmentCompat.OnPreferenceStartFragmentCallback {

    private static final String DEFAULT_TITLE = "vroot Settings";
    private static final String STATE_CURRENT_TITLE = "state_current_title";

    private CharSequence mCurrentTitle = DEFAULT_TITLE;
    private Object mBackCallbackToken;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        String nightMode = TermuxThemeUtils.resolveNightModeFromContext(this);
        boolean isDark = TermuxThemeUtils.shouldUseDarkTheme(this, nightMode);
        setTheme(isDark ? R.style.Theme_AppCompat_NoActionBar : R.style.Theme_AppCompat_Light_NoActionBar);

        super.onCreate(savedInstanceState);

        int barColor = isDark ? 0xFF1F1F1F : 0xFF3A352E;
        int pageBgColor = isDark ? 0xFF121212 : 0xFFFAF6EE;

        LinearLayout rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        rootLayout.setBackgroundColor(pageBgColor);

        View topAppBar = getLayoutInflater().inflate(R.layout.partial_toolbar, rootLayout, false);
        topAppBar.setBackgroundColor(barColor);
        rootLayout.addView(topAppBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout contentFrame = new FrameLayout(this);
        contentFrame.setId(R.id.settings);
        contentFrame.setBackgroundColor(pageBgColor);
        rootLayout.addView(contentFrame, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(rootLayout);

        Toolbar toolbar = topAppBar.findViewById(R.id.toolbar);
        if (toolbar != null) {
            toolbar.setBackgroundColor(barColor);
            setSupportActionBar(toolbar);
        }

        ViewUtils.applyStandardEdgeToEdgeInsets(this, rootLayout, topAppBar, contentFrame, 0, 0, isDark, barColor, pageBgColor);

        if (savedInstanceState != null) {
            CharSequence savedTitle = savedInstanceState.getCharSequence(STATE_CURRENT_TITLE);
            if (savedTitle != null && savedTitle.length() > 0) {
                mCurrentTitle = savedTitle;
            }
        } else {
            Intent intent = getIntent();
            boolean fromHistory = intent != null && (intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0;
            boolean requestFloating = intent != null && !fromHistory
                && intent.getBooleanExtra(TermuxConstants.TERMUX_APP.EXTRA_REQUEST_FLOATING_OVERLAY, false);
            if (intent != null) {
                intent.removeExtra(TermuxConstants.TERMUX_APP.EXTRA_REQUEST_FLOATING_OVERLAY);
            }

            TermuxPreferencesFragment fragment = new TermuxPreferencesFragment();
            if (requestFloating) {
                Bundle args = new Bundle();
                args.putBoolean(TermuxPreferencesFragment.ARG_AUTO_REQUEST_FLOATING_OVERLAY, true);
                fragment.setArguments(args);
            }
            getSupportFragmentManager()
                .beginTransaction()
                .replace(R.id.settings, fragment)
                .commit();
        }

        ActionBar actionBar = getSupportActionBar();
        if (actionBar != null) {
            actionBar.setTitle(mCurrentTitle);
            actionBar.setDisplayHomeAsUpEnabled(true);
            actionBar.setDisplayShowHomeEnabled(true);
        }

        updatePredictiveBackRegistration(getSupportFragmentManager().getBackStackEntryCount() > 0);
    }

    @Override
    protected void onDestroy() {
        BackNavigationUtils.unregister(this, mBackCallbackToken);
        mBackCallbackToken = null;
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putCharSequence(STATE_CURRENT_TITLE, mCurrentTitle);
    }

    @Override
    public boolean onPreferenceStartFragment(@NonNull PreferenceFragmentCompat caller, @NonNull Preference pref) {
        String fragmentClass = pref.getFragment();
        if (fragmentClass == null || fragmentClass.isEmpty()) return false;

        Bundle args = pref.getExtras();
        Fragment fragment = getSupportFragmentManager().getFragmentFactory().instantiate(
            getClassLoader(), fragmentClass);
        fragment.setArguments(args);
        fragment.setTargetFragment(caller, 0);

        String subTitle = pref.getTitle() != null ? pref.getTitle().toString() : DEFAULT_TITLE;
        mCurrentTitle = subTitle;
        ActionBar ab = getSupportActionBar();
        if (ab != null) {
            ab.setTitle(mCurrentTitle);
        }
        getSupportFragmentManager()
            .beginTransaction()
            .replace(R.id.settings, fragment)
            .addToBackStack(subTitle)
            .commit();
        updatePredictiveBackRegistration(true);
        return true;
    }

    private void popSubFragmentOrFinish() {
        FragmentManager fm = getSupportFragmentManager();
        if (fm.getBackStackEntryCount() > 0) {
            fm.popBackStackImmediate();
            syncTitleWithBackStack(fm);
            updatePredictiveBackRegistration(fm.getBackStackEntryCount() > 0);
            return;
        }
        finish();
    }

    private void updatePredictiveBackRegistration(boolean hasSubFragment) {
        if (hasSubFragment && mBackCallbackToken == null) {
            mBackCallbackToken = BackNavigationUtils.register(this, this::popSubFragmentOrFinish);
        } else if (!hasSubFragment && mBackCallbackToken != null) {
            BackNavigationUtils.unregister(this, mBackCallbackToken);
            mBackCallbackToken = null;
        }
    }

    @Override
    public void onBackPressed() {
        FragmentManager fm = getSupportFragmentManager();
        if (fm.getBackStackEntryCount() > 0) {
            fm.popBackStackImmediate();
            syncTitleWithBackStack(fm);
            updatePredictiveBackRegistration(fm.getBackStackEntryCount() > 0);
            return;
        }
        super.onBackPressed();
    }

    @Override
    public boolean onSupportNavigateUp() {
        FragmentManager fm = getSupportFragmentManager();
        if (fm.getBackStackEntryCount() > 0 && fm.popBackStackImmediate()) {
            syncTitleWithBackStack(fm);
            updatePredictiveBackRegistration(fm.getBackStackEntryCount() > 0);
            return true;
        }
        finish();
        return true;
    }

    private void syncTitleWithBackStack(@NonNull FragmentManager fm) {
        if (fm.getBackStackEntryCount() == 0) {
            mCurrentTitle = DEFAULT_TITLE;
        }
        ActionBar ab = getSupportActionBar();
        if (ab != null) {
            ab.setTitle(mCurrentTitle);
        }
    }

    @NonNull
    public static Intent newFloatingOverlayRequestIntent(@NonNull Context context) {
        Intent intent = new Intent(context, SettingsActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        intent.putExtra(TermuxConstants.TERMUX_APP.EXTRA_REQUEST_FLOATING_OVERLAY, true);
        return intent;
    }
}
