package com.termux.app.activities;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.termux.app.vroot.VRootContainerManager;
import com.termux.shared.theme.TermuxThemeUtils;
import com.termux.shared.view.ViewUtils;

/** Self-contained offline documentation viewer for standalone vroot. */
public final class HelpActivity extends Activity {

    private WebView mWebView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        boolean isDark = TermuxThemeUtils.shouldUseDarkTheme(this, TermuxThemeUtils.resolveNightModeFromContext(this));
        setTheme(isDark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);

        super.onCreate(savedInstanceState);

        int barColor = isDark ? 0xFF1F1F1F : 0xFF3A352E;
        int pageBgColor = isDark ? 0xFF141414 : 0xFFFAF6EE;

        LinearLayout rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        rootLayout.setBackgroundColor(pageBgColor);

        LinearLayout topAppBar = new LinearLayout(this);
        topAppBar.setOrientation(LinearLayout.VERTICAL);
        topAppBar.setBackgroundColor(barColor);

        LinearLayout toolbarRow = new LinearLayout(this);
        toolbarRow.setOrientation(LinearLayout.HORIZONTAL);
        toolbarRow.setGravity(Gravity.CENTER_VERTICAL);
        int rowHeightPx = ViewUtils.dpToPx(this, 56);

        TextView backBtn = new TextView(this);
        backBtn.setText("\u2190");
        backBtn.setTextColor(0xFFFFFFFF);
        backBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
        backBtn.setGravity(Gravity.CENTER);
        int btnSizePx = ViewUtils.dpToPx(this, 48);
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(btnSizePx, btnSizePx);
        backLp.leftMargin = ViewUtils.dpToPx(this, 4);
        backBtn.setOnClickListener(v -> finish());
        toolbarRow.addView(backBtn, backLp);

        TextView titleView = new TextView(this);
        titleView.setText("vroot Help");
        titleView.setTextColor(0xFFFFFFFF);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.leftMargin = ViewUtils.dpToPx(this, 8);
        toolbarRow.addView(titleView, titleLp);

        topAppBar.addView(toolbarRow, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, rowHeightPx));
        rootLayout.addView(topAppBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mWebView = new WebView(this);
        mWebView.setBackgroundColor(pageBgColor);
        WebSettings settings = mWebView.getSettings();
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        settings.setJavaScriptEnabled(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            settings.setForceDark(WebSettings.FORCE_DARK_OFF);
        }
        mWebView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return true;
            }
        });

        rootLayout.addView(mWebView, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(rootLayout);

        ViewUtils.applyStandardEdgeToEdgeInsets(this, rootLayout, topAppBar, mWebView, 0, 0, isDark, barColor, pageBgColor);
        mWebView.clearCache(true);
        boolean hasSeedDebian = VRootContainerManager.hasBundledSeedDebian(this);
        mWebView.loadDataWithBaseURL("https://vroot.local/", buildHelpHtml(isDark, hasSeedDebian), "text/html", "UTF-8", null);
    }

    public static String buildHelpHtml(boolean isDark) {
        return buildHelpHtml(isDark, false);
    }

    public static String buildHelpHtml(boolean isDark, boolean hasSeedDebian) {
        String bg = isDark ? "#141414" : "#FAF6EE";
        String fg = isDark ? "#E6E6E6" : "#221F1B";
        String muted = isDark ? "#9CA3AF" : "#5C554C";
        String card = isDark ? "#1E1E1E" : "#F1ECE1";
        String border = isDark ? "#2E2E2E" : "#DDD5C5";
        String accent = isDark ? "#5EEAD4" : "#0F766E";
        String codeBg = isDark ? "#0D1117" : "#E7E0D2";

        return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<style>"
            + "body{margin:0;padding:16px 16px 32px;background:" + bg + ";color:" + fg
            + ";font-family:sans-serif;font-size:14.5px;line-height:1.58;word-break:break-word;}"
            + "h2{margin:18px 0 8px;font-size:16px;color:" + accent + ";}"
            + "h2:first-child{margin-top:2px;}"
            + ".card{background:" + card + ";border:1px solid " + border + ";border-radius:10px;padding:12px 14px;margin:10px 0;}"
            + "p{margin:6px 0;} ul,ol{margin:6px 0;padding-left:20px;} li{margin:4px 0;}"
            + "code{background:" + codeBg + ";padding:1px 5px;border-radius:4px;font-family:monospace;font-size:13px;}"
            + "pre{background:" + codeBg + ";padding:10px 12px;border-radius:8px;white-space:pre-wrap;word-break:break-word;margin:8px 0;font-family:monospace;font-size:12.5px;line-height:1.45;}"
            + ".muted{color:" + muted + ";font-size:13px;}"
            + "</style></head><body>"
            + "<h2>1. Runtime Overview</h2>"
            + "<div class='card'><p><b>vroot</b> (<code>com.vroot.app</code>, <code>targetSdkVersion=36</code>) runs ARM64 Linux containers via <code>libvroot.so</code> (<code>apk_data_file</code>), user-space ELF loading, and <code>SECCOMP_RET_TRAP</code> syscall virtualization.</p>"
            + (hasSeedDebian
                ? "<p><b>Built-in Seed Debian 13 (trixie, arm64):</b> This build bundles a minimal Debian rootfs with <code>apt</code>, <code>dpkg</code>, <code>bash</code>, <code>ca-certificates</code>, <code>curl</code>, <code>nano</code>, <code>less</code>, and <code>procps</code>. Run <code>apt update &amp;&amp; apt install ...</code> anytime, or reset offline via <b>Settings &rarr; Reset to Built-in Seed Debian</b>.</p>"
                : "")
            + "</div>"
            + "<h2>2. Packaging &amp; Importing Debian</h2>"
            + "<div class='card'><p>Supported formats: <code>.tar.zst</code>, <code>.tar.xz</code>, <code>.tar.gz</code>, <code>.tar</code>.</p>"
            + "<p><b>Option A (from Termux host):</b></p>"
            + "<pre>proot-distro backup debian | zstd -1 -T0 -o /sdcard/Download/debian-rootfs.tar.zst</pre>"
            + "<p><b>Option B (inside an existing Linux rootfs):</b></p>"
            + "<pre>tar --one-file-system --numeric-owner \\\n  --exclude='./proc/*' --exclude='./sys/*' \\\n  --exclude='./dev/*' --exclude='./tmp/*' \\\n  --exclude='./host-rootfs/*' \\\n  -cf - -C / . | zstd -1 -T0 -o /root/debian-rootfs.tar.zst</pre>"
            + "<p>Then in <b>vroot</b>, long-press the terminal (or open <b>Settings &rarr; Import Debian Rootfs</b>) and select the archive in the system file picker. Open a new session once import finishes.</p></div>"
            + "<h2>3. Session Modes &amp; Rescue CLI</h2>"
            + "<div class='card'><ul>"
            + "<li><b>Tap NEW</b>: Launches <code>debian</code> if installed, otherwise built-in <code>rescue</code>.</li>"
            + "<li><b>Long-press NEW</b>: Choose <i>Named Session</i>, <i>Rescue Shell</i>, or <i>Host Shell</i> (<code>/system/bin/sh</code>).</li>"
            + "<li>Inside <code>rescue</code>: run <code>vroot-ctl status</code> or <code>vroot-ctl remove-debian</code>.</li>"
            + "</ul></div>"
            + "<h2>4. Appearance &amp; Key Customization</h2>"
            + "<div class='card'><p>Configuration files live under <code>/data/user/0/com.vroot.app/files/home/.termux/</code> (also accessible via the system Files app under <b>vroot</b>):</p>"
            + "<ul><li><code>termux.properties</code> (extra-keys, keyboard behavior)</li>"
            + "<li><code>colors.properties</code> &amp; <code>font.ttf</code></li></ul>"
            + "<p class='muted'>Reload changes anytime via <code>am broadcast -p com.vroot.app -a com.termux.app.reload_style</code> or by restarting vroot.</p></div>"
            + "<h2>5. Privacy &amp; Licenses</h2>"
            + "<div class='card'><p><b>Zero Telemetry:</b> vroot collects no analytics, identifiers, or personal data. All files and container state remain locally inside the app sandbox.</p>"
            + "<p class='muted'>vroot-app is licensed under GNU GPLv3 (derived from Termux); the vroot container runtime is licensed under MIT.</p></div>"
            + "</body></html>";
    }

    @Override
    public void onBackPressed() {
        if (mWebView != null && mWebView.canGoBack()) {
            mWebView.goBack();
        } else {
            super.onBackPressed();
        }
    }
}
