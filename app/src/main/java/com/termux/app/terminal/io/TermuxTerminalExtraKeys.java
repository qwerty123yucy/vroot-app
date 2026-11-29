package com.termux.app.terminal.io;

import android.annotation.SuppressLint;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;

import androidx.annotation.NonNull;
import androidx.drawerlayout.widget.DrawerLayout;

import com.termux.app.TermuxActivity;
import com.termux.app.terminal.TermuxTerminalSessionClient;
import com.termux.app.terminal.TermuxTerminalViewClient;
import com.termux.shared.terminal.io.TerminalExtraKeys;
import com.termux.shared.terminal.io.extrakeys.ExtraKeysView;
import com.termux.view.TerminalView;

public class TermuxTerminalExtraKeys extends TerminalExtraKeys {


    TermuxTerminalViewClient mTermuxTerminalViewClient;
    TermuxTerminalSessionClient mTermuxTerminalSessionClient;

    public TermuxTerminalExtraKeys(@NonNull TerminalView terminalView,
                                   TermuxTerminalViewClient termuxTerminalViewClient,
                                   TermuxTerminalSessionClient termuxTerminalSessionClient) {
        super(terminalView);
        mTermuxTerminalViewClient = termuxTerminalViewClient;
        mTermuxTerminalSessionClient = termuxTerminalSessionClient;
    }

    @SuppressLint("RtlHardcoded")
    @Override
    public void onTerminalExtraKeyButtonClick(View view, String key, boolean ctrlDown, boolean altDown, boolean shiftDown, boolean fnDown) {
        if ("KEYBOARD".equals(key)) {
            if(mTermuxTerminalViewClient != null)
                mTermuxTerminalViewClient.onToggleSoftKeyboardRequest();
        } else if ("DRAWER".equals(key)) {
            DrawerLayout drawerLayout = mTermuxTerminalViewClient.getActivity().getDrawer();
            if (drawerLayout.isDrawerOpen(Gravity.LEFT))
                drawerLayout.closeDrawer(Gravity.LEFT);
            else
                drawerLayout.openDrawer(Gravity.LEFT);
        } else if ("PASTE".equals(key)) {
            if(mTermuxTerminalSessionClient != null)
                mTermuxTerminalSessionClient.onPasteTextFromClipboard(null);
        } else if ("SCROLL".equals(key)) {
            TermuxActivity activity = mTermuxTerminalViewClient != null ? mTermuxTerminalViewClient.getActivity() : null;
            TerminalView terminalView = activity != null ? activity.getTerminalView() : null;
            if (terminalView != null && terminalView.mEmulator != null) {
                terminalView.mEmulator.toggleAutoScrollDisabled();
                if (!terminalView.mEmulator.isAutoScrollDisabled()) {
                    terminalView.setTopRow(terminalView.mEmulator.getMaxTopRow());
                }
                terminalView.invalidate();
                syncScrollKeyState(activity);
            }
        } else {
            super.onTerminalExtraKeyButtonClick(view, key, ctrlDown, altDown, shiftDown, fnDown);
        }
    }

    public static void syncScrollKeyState(TermuxActivity activity) {
        if (activity == null) return;
        ExtraKeysView extraKeysView = activity.getExtraKeysView();
        if (extraKeysView == null) return;
        View scrollView = extraKeysView.findViewWithTag("SCROLL");
        if (!(scrollView instanceof Button)) return;
        TerminalView terminalView = activity.getTerminalView();
        boolean locked = terminalView != null && terminalView.mEmulator != null
            && terminalView.mEmulator.isAutoScrollDisabled();
        ((Button) scrollView).setTextColor(locked
            ? extraKeysView.getButtonActiveTextColor()
            : extraKeysView.getButtonTextColor());
    }

}
