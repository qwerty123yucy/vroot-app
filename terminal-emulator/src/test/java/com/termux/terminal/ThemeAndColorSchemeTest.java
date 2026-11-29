package com.termux.terminal;

import java.util.Properties;

public class ThemeAndColorSchemeTest extends TerminalTestCase {

    @Override
    protected void tearDown() throws Exception {
        TerminalColors.COLOR_SCHEME.updateWith(new Properties(), true);
        super.tearDown();
    }

    public void testWarmPaperLightSchemeDefaultsAndReadability() {
        TerminalColorScheme scheme = new TerminalColorScheme();
        scheme.updateWith(new Properties(), false);

        int bg = scheme.mDefaultColors[TextStyle.COLOR_INDEX_BACKGROUND];
        int fg = scheme.mDefaultColors[TextStyle.COLOR_INDEX_FOREGROUND];
        int cursor = scheme.mDefaultColors[TextStyle.COLOR_INDEX_CURSOR];

        assertEquals(TerminalColorScheme.DEFAULT_LIGHT_BACKGROUND, bg);
        assertEquals(TerminalColorScheme.DEFAULT_LIGHT_FOREGROUND, fg);
        assertEquals(TerminalColorScheme.DEFAULT_LIGHT_CURSOR, cursor);
        assertTrue("Warm Paper bg must be light", TerminalColors.isLightColor(bg));
        assertFalse("Warm Paper fg must be dark", TerminalColors.isLightColor(fg));
        assertTrue("Primary fg/bg contrast should exceed WCAG AAA (7:1)",
            TerminalColors.getContrastRatio(fg, bg) > 10.0f);

        // ANSI colors 0..6 and 8..14 must all have comfortable readability on Warm Paper background.
        for (int i = 0; i <= 14; i++) {
            if (i == 7) continue; // ANSI 7 (white/linen) is a light surface color by convention
            float ratio = TerminalColors.getContrastRatio(scheme.mDefaultColors[i], bg);
            assertTrue("ANSI color " + i + " contrast too low: " + ratio, ratio >= 4.4f);
        }

        // ANSI 15 (bright white) stays warm white for colored badges (distinct from paper bg).
        assertFalse("ANSI 15 should remain distinct from Warm Paper bg",
            scheme.mDefaultColors[15] == bg);
        assertTrue("ANSI 15 on ANSI 4 blue badge should have crisp contrast",
            TerminalColors.getContrastRatio(scheme.mDefaultColors[15], scheme.mDefaultColors[4]) >= 5.0f);
    }

    public void testAutoCursorColorOnDarkAndLightBackgrounds() {
        TerminalColorScheme scheme = new TerminalColorScheme();

        // Switch from light back to pure black (#000000) without explicit cursor property.
        scheme.updateWith(new Properties(), false);
        assertEquals(TerminalColorScheme.DEFAULT_LIGHT_CURSOR, scheme.mDefaultColors[TextStyle.COLOR_INDEX_CURSOR]);

        Properties blackBgProps = new Properties();
        blackBgProps.setProperty("background", "#000000");
        scheme.updateWith(blackBgProps, false);
        assertEquals(0xFFFFFFFF, scheme.mDefaultColors[TextStyle.COLOR_INDEX_CURSOR]);

        // Explicit cursor color overrides auto selection.
        Properties explicitCursor = new Properties();
        explicitCursor.setProperty("background", "#FAF6EE");
        explicitCursor.setProperty("cursor", "#FF5500");
        scheme.updateWith(explicitCursor, false);
        assertEquals(0xFFFF5500, scheme.mDefaultColors[TextStyle.COLOR_INDEX_CURSOR]);
    }

    public void testDimColorBlendingForDarkAndLightModes() {
        // On pure black, blendColor(fg, black, 2/3) dims toward black.
        int dimOnBlack = TerminalColors.blendColor(0xFFFFFFFF, 0xFF000000, 2f / 3f);
        int rBlack = (dimOnBlack >>> 16) & 0xFF;
        assertTrue("Dim white on black should be ~170, got " + rBlack, rBlack >= 169 && rBlack <= 171);

        // On warm paper light bg, dim ink must move LIGHTER (closer to bg), never darker.
        int bg = TerminalColorScheme.DEFAULT_LIGHT_BACKGROUND;
        int fg = TerminalColorScheme.DEFAULT_LIGHT_FOREGROUND;
        int dimOnLight = TerminalColors.blendColor(fg, bg, 2f / 3f);
        assertTrue("Dim on light must be brighter than normal fg",
            TerminalColors.getPerceivedBrightnessOfColor(dimOnLight) > TerminalColors.getPerceivedBrightnessOfColor(fg));
        assertTrue("Dim on light must remain readable (>= 4.0:1)",
            TerminalColors.getContrastRatio(dimOnLight, bg) >= 4.0f);
    }

    public void testMinimumContrastProtection() {
        int lightBg = TerminalColorScheme.DEFAULT_LIGHT_BACKGROUND;
        int darkBg = 0xFF000000;

        // Exact fg == bg must stay untouched by default (preserves solid fills / powerline blocks).
        assertEquals(lightBg, TerminalColors.ensureMinimumContrast(lightBg, lightBg, 4.5f));
        assertEquals(0xFF336699, TerminalColors.ensureMinimumContrast(0xFF336699, 0xFF336699, 4.5f));

        // When allowSameRgb=true (distinct semantic indices resolving to same RGB), rescue activates.
        int rescuedSame = TerminalColors.ensureMinimumContrast(lightBg, lightBg, 2.4f, true);
        assertTrue("Distinct semantic indices with matching RGB should be rescued",
            TerminalColors.getContrastRatio(rescuedSame, lightBg) >= 2.4f);

        // Subtle dark-mode UI gray (#555555 on #000000, CR ~2.82) must stay untouched at default 2.4f.
        assertEquals(0xFF555555, TerminalColors.ensureMinimumContrast(0xFF555555, darkBg, 2.4f));

        // Disabled when <= 1.0f.
        assertEquals(0xFFE0E0E0, TerminalColors.ensureMinimumContrast(0xFFE0E0E0, lightBg, 1.0f));

        // Already-sufficient contrast is untouched.
        int normalInk = TerminalColorScheme.DEFAULT_LIGHT_FOREGROUND;
        assertEquals(normalInk, TerminalColors.ensureMinimumContrast(normalInk, lightBg, 3.0f));

        // Unreadable dark-mode TrueColor text (#D8D8D8) on Warm Paper is rescued to >= 3.0:1.
        int rescuedLight = TerminalColors.ensureMinimumContrast(0xFFD8D8D8, lightBg, 3.0f);
        assertTrue("Rescued light-bg text must meet 3.0:1, got " + TerminalColors.getContrastRatio(rescuedLight, lightBg),
            TerminalColors.getContrastRatio(rescuedLight, lightBg) >= 3.0f);
        assertTrue("Should not over-darken excessively",
            TerminalColors.getContrastRatio(rescuedLight, lightBg) < 4.5f);

        // Unreadable light-mode dark text (#202020) on pure black is rescued to >= 3.0:1.
        int rescuedDark = TerminalColors.ensureMinimumContrast(0xFF202020, darkBg, 3.0f);
        assertTrue("Rescued dark-bg text must meet 3.0:1, got " + TerminalColors.getContrastRatio(rescuedDark, darkBg),
            TerminalColors.getContrastRatio(rescuedDark, darkBg) >= 3.0f);
    }

    public void testMode2031AndDsr996ColorSchemeReporting() {
        TerminalColors.COLOR_SCHEME.updateWith(new Properties(), true);
        withTerminalSized(10, 4);

        // Initially Mode 2031 is reset (DECRQM -> 2).
        enterString("\033[?2031$p");
        assertEquals("\033[?2031;2$y", mOutput.getOutputAndClear());

        // DSR 996 query in dark mode -> CSI ? 997 ; 1 n.
        enterString("\033[?996n");
        assertEquals("\033[?997;1n", mOutput.getOutputAndClear());

        // Without Mode 2031 enabled, switching scheme emits nothing unsolicited.
        TerminalColors.COLOR_SCHEME.updateWith(new Properties(), false);
        mTerminal.mColors.reset();
        mTerminal.notifyColorSchemeChanged();
        assertEquals("", mOutput.getOutputAndClear());

        // DSR 996 query in light mode -> CSI ? 997 ; 2 n.
        enterString("\033[?996n");
        assertEquals("\033[?997;2n", mOutput.getOutputAndClear());

        // Enable Mode 2031 -> DECRQM reports set (1), no spurious report on enable.
        enterString("\033[?2031h");
        assertEquals("", mOutput.getOutputAndClear());
        enterString("\033[?2031$p");
        assertEquals("\033[?2031;1$y", mOutput.getOutputAndClear());

        // Redundant notification while still light emits nothing.
        mTerminal.notifyColorSchemeChanged();
        assertEquals("", mOutput.getOutputAndClear());

        // Flip to dark -> emits unsolicited CSI ? 997 ; 1 n.
        TerminalColors.COLOR_SCHEME.updateWith(new Properties(), true);
        mTerminal.mColors.reset();
        mTerminal.notifyColorSchemeChanged();
        assertEquals("\033[?997;1n", mOutput.getOutputAndClear());

        // Flip back to light -> emits unsolicited CSI ? 997 ; 2 n.
        TerminalColors.COLOR_SCHEME.updateWith(new Properties(), false);
        mTerminal.mColors.reset();
        mTerminal.notifyColorSchemeChanged();
        assertEquals("\033[?997;2n", mOutput.getOutputAndClear());

        // Disable Mode 2031 -> DECRQM reports reset (2) and further flips stay silent.
        enterString("\033[?2031l");
        enterString("\033[?2031$p");
        assertEquals("\033[?2031;2$y", mOutput.getOutputAndClear());

        TerminalColors.COLOR_SCHEME.updateWith(new Properties(), true);
        mTerminal.mColors.reset();
        mTerminal.notifyColorSchemeChanged();
        assertEquals("", mOutput.getOutputAndClear());

        // Re-enable and verify RIS (ESC c) resets Mode 2031.
        enterString("\033[?2031h\033c\033[?2031$p");
        assertEquals("\033[?2031;2$y", mOutput.getOutputAndClear());
    }
}
