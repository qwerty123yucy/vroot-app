package com.termux.app.terminal;

import android.annotation.SuppressLint;
import android.content.res.ColorStateList;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.TermuxActivity;
import com.termux.shared.shell.TermuxSession;
import com.termux.terminal.TerminalSession;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class TermuxSessionsListViewController extends ArrayAdapter<TermuxSession>
    implements AdapterView.OnItemClickListener, AdapterView.OnItemLongClickListener {

    private static final long AUTO_REFRESH_INTERVAL_MS = 1000L;

    private static final int COLOR_DARK_PRIMARY = 0xFFF2F2F2;
    private static final int COLOR_DARK_SECONDARY = 0xFF9A9A9A;
    private static final int COLOR_DARK_ERROR = 0xFFFF6B6B;
    private static final int COLOR_DARK_SELECTED_BG = 0xFF242629;
    private static final int COLOR_DARK_RIPPLE = 0x28FFFFFF;

    private static final int COLOR_LIGHT_PRIMARY = 0xFF2C2925;
    private static final int COLOR_LIGHT_SECONDARY = 0xFF756D62;
    private static final int COLOR_LIGHT_ERROR = 0xFFB83227;
    private static final int COLOR_LIGHT_SELECTED_BG = 0xFFE4DCCB;
    private static final int COLOR_LIGHT_RIPPLE = 0x282C2925;

    final TermuxActivity mActivity;

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mInspectorExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "TermuxSessionInspector");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean mRefreshInFlight = new AtomicBoolean(false);
    private volatile boolean mPendingRefresh = false;
    private volatile boolean mDestroyed = false;
    private boolean mAutoRefreshEnabled = false;

    @NonNull
    private Map<String, SessionProcessInspector.SessionProcessInfo> mProcessInfoByHandle = Collections.emptyMap();

    private final Runnable mAutoRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mAutoRefreshEnabled || mDestroyed) return;
            refreshProcessInfoNow();
            mMainHandler.postDelayed(this, AUTO_REFRESH_INTERVAL_MS);
        }
    };

    private static final class RowViewHolder {
        final LinearLayout root;
        final TextView titleView;
        final TextView subtitleView;
        Boolean appliedDarkTheme;

        RowViewHolder(LinearLayout root, TextView titleView, TextView subtitleView) {
            this.root = root;
            this.titleView = titleView;
            this.subtitleView = subtitleView;
        }
    }

    public TermuxSessionsListViewController(TermuxActivity activity, List<TermuxSession> sessionList) {
        super(activity.getApplicationContext(), 0, sessionList);
        this.mActivity = activity;
    }

    /** Triggers an immediate off-UI-thread refresh of foreground commands for all running sessions. */
    public void refreshProcessInfoNow() {
        if (mDestroyed) return;
        if (!mRefreshInFlight.compareAndSet(false, true)) {
            mPendingRefresh = true;
            return;
        }

        final List<SessionProcessInspector.SessionTarget> targets = collectSessionTargets();
        if (targets.isEmpty()) {
            mRefreshInFlight.set(false);
            if (!mProcessInfoByHandle.isEmpty()) {
                mProcessInfoByHandle = Collections.emptyMap();
                notifyDataSetChanged();
            }
            return;
        }

        try {
            mInspectorExecutor.execute(() -> {
                Map<String, SessionProcessInspector.SessionProcessInfo> snapshot =
                    SessionProcessInspector.inspectBatch(targets);
                mMainHandler.post(() -> {
                    mRefreshInFlight.set(false);
                    if (mDestroyed) return;
                    if (!snapshot.equals(mProcessInfoByHandle)) {
                        mProcessInfoByHandle = snapshot;
                        notifyDataSetChanged();
                    }
                    if (mPendingRefresh) {
                        mPendingRefresh = false;
                        refreshProcessInfoNow();
                    }
                });
            });
        } catch (RuntimeException ignored) {
            // Executor already shut down during activity teardown.
            mRefreshInFlight.set(false);
        }
    }

    /** Starts lightweight periodic command refresh while the sessions drawer is visible. */
    public void startAutoRefresh() {
        if (mDestroyed) return;
        mAutoRefreshEnabled = true;
        mMainHandler.removeCallbacks(mAutoRefreshRunnable);
        refreshProcessInfoNow();
        mMainHandler.postDelayed(mAutoRefreshRunnable, AUTO_REFRESH_INTERVAL_MS);
    }

    /** Stops periodic command refresh when the drawer closes or the activity stops. */
    public void stopAutoRefresh() {
        mAutoRefreshEnabled = false;
        mPendingRefresh = false;
        mMainHandler.removeCallbacks(mAutoRefreshRunnable);
    }

    /** Releases background resources when the owning activity is destroyed. */
    public void destroy() {
        mDestroyed = true;
        stopAutoRefresh();
        mMainHandler.removeCallbacksAndMessages(null);
        mInspectorExecutor.shutdownNow();
    }

    @NonNull
    private List<SessionProcessInspector.SessionTarget> collectSessionTargets() {
        int count = getCount();
        if (count <= 0) return Collections.emptyList();
        List<SessionProcessInspector.SessionTarget> targets = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            TermuxSession termuxSession = getItem(i);
            if (termuxSession == null) continue;
            TerminalSession session = termuxSession.getTerminalSession();
            if (session == null || !session.isRunning()) continue;
            int pid = session.getPid();
            if (pid > 0) {
                targets.add(new SessionProcessInspector.SessionTarget(session.mHandle, pid));
            }
        }
        return targets;
    }

    private StateListDrawable createSessionRowBackground(boolean isDarkTheme) {
        int selectedColor = isDarkTheme ? COLOR_DARK_SELECTED_BG : COLOR_LIGHT_SELECTED_BG;
        int rippleColor = isDarkTheme ? COLOR_DARK_RIPPLE : COLOR_LIGHT_RIPPLE;
        StateListDrawable selector = new StateListDrawable();
        selector.addState(new int[]{android.R.attr.state_activated}, new ColorDrawable(selectedColor));
        RippleDrawable ripple = new RippleDrawable(
            ColorStateList.valueOf(rippleColor),
            new ColorDrawable(0x00000000),
            new ColorDrawable(0xFFFFFFFF));
        selector.addState(new int[]{}, ripple);
        return selector;
    }

    private RowViewHolder createRowView() {
        LinearLayout row = new LinearLayout(mActivity);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(52));
        row.setPadding(dp(12), dp(8), dp(12), dp(8));
        row.setLayoutParams(new AbsListView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView titleView = new TextView(mActivity);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleView.setIncludeFontPadding(false);
        titleView.setClickable(false);
        titleView.setFocusable(false);
        row.addView(titleView, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView subtitleView = new TextView(mActivity);
        subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        subtitleView.setSingleLine(true);
        subtitleView.setEllipsize(TextUtils.TruncateAt.END);
        subtitleView.setIncludeFontPadding(false);
        subtitleView.setClickable(false);
        subtitleView.setFocusable(false);
        LinearLayout.LayoutParams subtitleLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT);
        subtitleLp.topMargin = dp(3);
        row.addView(subtitleView, subtitleLp);

        RowViewHolder holder = new RowViewHolder(row, titleView, subtitleView);
        row.setTag(holder);
        return holder;
    }

    private int dp(int value) {
        return Math.round(value * mActivity.getResources().getDisplayMetrics().density);
    }

    private static void setStrikeThrough(@NonNull TextView view, boolean strike) {
        int flags = view.getPaintFlags();
        if (strike) {
            view.setPaintFlags(flags | Paint.STRIKE_THRU_TEXT_FLAG);
        } else {
            view.setPaintFlags(flags & ~Paint.STRIKE_THRU_TEXT_FLAG);
        }
    }

    @SuppressLint("SetTextI18n")
    @NonNull
    @Override
    public View getView(int position, @Nullable View convertView, @NonNull ViewGroup parent) {
        RowViewHolder holder;
        if (convertView != null && convertView.getTag() instanceof RowViewHolder) {
            holder = (RowViewHolder) convertView.getTag();
        } else {
            holder = createRowView();
        }

        boolean isDarkTheme = mActivity.isDarkTheme();
        if (holder.appliedDarkTheme == null || holder.appliedDarkTheme != isDarkTheme) {
            holder.root.setBackground(createSessionRowBackground(isDarkTheme));
            holder.appliedDarkTheme = isDarkTheme;
        }

        TermuxSession item = getItem(position);
        TerminalSession sessionAtRow = (item != null) ? item.getTerminalSession() : null;
        if (sessionAtRow == null) {
            holder.titleView.setText("null session");
            holder.titleView.setTextColor(isDarkTheme ? COLOR_DARK_PRIMARY : COLOR_LIGHT_PRIMARY);
            setStrikeThrough(holder.titleView, false);
            holder.subtitleView.setVisibility(View.GONE);
            holder.subtitleView.setText(null);
            return holder.root;
        }

        boolean sessionRunning = sessionAtRow.isRunning();
        int exitStatus = sessionRunning ? 0 : sessionAtRow.getExitStatus();
        boolean isErrorExit = !sessionRunning && exitStatus != 0;

        int defaultPrimary = isDarkTheme ? COLOR_DARK_PRIMARY : COLOR_LIGHT_PRIMARY;
        int defaultSecondary = isDarkTheme ? COLOR_DARK_SECONDARY : COLOR_LIGHT_SECONDARY;
        int errorColor = isDarkTheme ? COLOR_DARK_ERROR : COLOR_LIGHT_ERROR;

        int primaryColor = isErrorExit ? errorColor : defaultPrimary;
        int secondaryColor = isErrorExit ? errorColor : defaultSecondary;

        SessionProcessInspector.SessionProcessInfo processInfo = mProcessInfoByHandle.get(sessionAtRow.mHandle);
        SessionProcessInspector.SessionDisplayModel model = SessionProcessInspector.resolveDisplayModel(
            sessionAtRow.mSessionName,
            sessionAtRow.getTitle(),
            processInfo,
            sessionRunning,
            exitStatus
        );

        String numberPart = "[" + (position + 1) + "]";
        if (model.primaryText.isEmpty()) {
            SpannableString styled = new SpannableString(numberPart);
            styled.setSpan(new StyleSpan(Typeface.BOLD), 0, numberPart.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            holder.titleView.setText(styled);
        } else {
            String fullPrimary = numberPart + " " + model.primaryText;
            SpannableString styled = new SpannableString(fullPrimary);
            styled.setSpan(new ForegroundColorSpan(secondaryColor), 0, numberPart.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

            int bodyStart = numberPart.length() + 1;
            int bodyEnd = fullPrimary.length();
            if (model.primaryBold) {
                styled.setSpan(new StyleSpan(Typeface.BOLD), bodyStart, bodyEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (model.primaryMutedPrefixLength > 0 && bodyStart + model.primaryMutedPrefixLength <= bodyEnd) {
                styled.setSpan(new ForegroundColorSpan(secondaryColor),
                    bodyStart, bodyStart + model.primaryMutedPrefixLength, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (model.primaryMutedSuffixLength > 0 && bodyEnd - model.primaryMutedSuffixLength >= bodyStart) {
                styled.setSpan(new ForegroundColorSpan(secondaryColor),
                    bodyEnd - model.primaryMutedSuffixLength, bodyEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            holder.titleView.setText(styled);
        }

        holder.titleView.setTextColor(primaryColor);
        setStrikeThrough(holder.titleView, !sessionRunning);

        if (!TextUtils.isEmpty(model.secondaryText)) {
            holder.subtitleView.setText(model.secondaryText);
            holder.subtitleView.setTextColor(secondaryColor);
            setStrikeThrough(holder.subtitleView, !sessionRunning);
            holder.subtitleView.setVisibility(View.VISIBLE);
        } else {
            holder.subtitleView.setVisibility(View.GONE);
            holder.subtitleView.setText(null);
            setStrikeThrough(holder.subtitleView, false);
        }

        return holder.root;
    }

    @Override
    public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
        TermuxSession clickedSession = getItem(position);
        if (clickedSession == null) return;
        mActivity.getTermuxTerminalSessionClient().setCurrentSession(clickedSession.getTerminalSession());
        mActivity.getDrawer().closeDrawers();
    }

    @Override
    public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
        final TermuxSession selectedSession = getItem(position);
        if (selectedSession == null) return false;
        mActivity.getTermuxTerminalSessionClient().renameSession(selectedSession.getTerminalSession());
        return true;
    }

}
