package com.termux.terminal;

/** Current terminal colors (if different from default). */
public final class TerminalColors {

    /** Static data - a bit ugly but ok for now. */
    public static final TerminalColorScheme COLOR_SCHEME = new TerminalColorScheme();

    /** Precomputed sRGB [0..255] -> linear luminance table for WCAG contrast calculation. */
    private static final float[] SRGB_TO_LINEAR = new float[256];

    static {
        for (int i = 0; i < 256; i++) {
            double c = i / 255.0;
            SRGB_TO_LINEAR[i] = (float) (c <= 0.03928 ? (c / 12.92) : Math.pow((c + 0.055) / 1.055, 2.4));
        }
    }

    /** Perceived brightness threshold (0..255) separating dark and light backgrounds. */
    public static final int LIGHT_BRIGHTNESS_THRESHOLD = 130;

    /**
     * The current terminal colors, which are normally set from the color theme, but may be set dynamically with the OSC
     * 4 control sequence.
     */
    public final int[] mCurrentColors = new int[TextStyle.NUM_INDEXED_COLORS];

    /** Create a new instance with default colors from the theme. */
    public TerminalColors() {
        reset();
    }

    /** Reset a particular indexed color with the default color from the color theme. */
    public void reset(int index) {
        mCurrentColors[index] = COLOR_SCHEME.mDefaultColors[index];
    }

    /** Reset all indexed colors with the default color from the color theme. */
    public void reset() {
        System.arraycopy(COLOR_SCHEME.mDefaultColors, 0, mCurrentColors, 0, TextStyle.NUM_INDEXED_COLORS);
    }

    /**
     * Parse color according to http://manpages.ubuntu.com/manpages/intrepid/man3/XQueryColor.3.html
     * <p/>
     * Highest bit is set if successful, so return value is 0xFF${R}${G}${B}. Return 0 if failed.
     */
    public static int parse(String c) {
        if (c == null || c.isEmpty()) return 0;
        try {
            int skipInitial, skipBetween;
            if (c.charAt(0) == '#') {
                // #RGB, #RRGGBB, #RRRGGGBBB or #RRRRGGGGBBBB. Most significant bits.
                skipInitial = 1;
                skipBetween = 0;
            } else if (c.startsWith("rgb:")) {
                // rgb:<red>/<green>/<blue> where <red>, <green>, <blue> := h | hh | hhh | hhhh. Scaled.
                skipInitial = 4;
                skipBetween = 1;
            } else {
                return 0;
            }
            int charsForColors = c.length() - skipInitial - 2 * skipBetween;
            if (charsForColors % 3 != 0) return 0; // Unequal lengths.
            int componentLength = charsForColors / 3;
            double mult = 255 / (Math.pow(2, componentLength * 4) - 1);

            int currentPosition = skipInitial;
            String rString = c.substring(currentPosition, currentPosition + componentLength);
            currentPosition += componentLength + skipBetween;
            String gString = c.substring(currentPosition, currentPosition + componentLength);
            currentPosition += componentLength + skipBetween;
            String bString = c.substring(currentPosition, currentPosition + componentLength);

            int r = (int) (Integer.parseInt(rString, 16) * mult);
            int g = (int) (Integer.parseInt(gString, 16) * mult);
            int b = (int) (Integer.parseInt(bString, 16) * mult);
            return 0xFF << 24 | r << 16 | g << 8 | b;
        } catch (NumberFormatException | IndexOutOfBoundsException e) {
            return 0;
        }
    }

    /** Try parse a color from a text parameter and into a specified index. */
    public void tryParseColor(int intoIndex, String textParameter) {
        int c = parse(textParameter);
        if (c != 0) mCurrentColors[intoIndex] = c;
    }

    /**
     * Get the perceived brightness of the color based on its RGB components.
     *
     * https://www.nbdtech.com/Blog/archive/2008/04/27/Calculating-the-Perceived-Brightness-of-a-Color.aspx
     * http://alienryderflex.com/hsp.html
     *
     * @param color The color code int.
     * @return Returns value between 0-255.
     */
    public static int getPerceivedBrightnessOfColor(int color) {
        int r = (color >>> 16) & 0xFF;
        int g = (color >>> 8) & 0xFF;
        int b = color & 0xFF;
        return (int) Math.floor(Math.sqrt(r * r * 0.241 + g * g * 0.691 + b * b * 0.068));
    }

    /** Returns true if the color is perceptually light (suitable for dark text/icons). */
    public static boolean isLightColor(int color) {
        return getPerceivedBrightnessOfColor(color) >= LIGHT_BRIGHTNESS_THRESHOLD;
    }

    /**
     * Linearly blend {@code fg} toward {@code bg} with weight {@code fgWeight} in [0, 1].
     * On pure black background with {@code fgWeight = 2/3}, this matches the classic
     * xterm/VTE {@code rgb * 2 / 3} dim calculation while also fading naturally on light backgrounds.
     */
    public static int blendColor(int fg, int bg, float fgWeight) {
        if (fgWeight <= 0f) return bg | 0xFF000000;
        if (fgWeight >= 1f) return fg | 0xFF000000;
        float bgWeight = 1f - fgWeight;
        int r = Math.round(((fg >>> 16) & 0xFF) * fgWeight + ((bg >>> 16) & 0xFF) * bgWeight);
        int g = Math.round(((fg >>> 8) & 0xFF) * fgWeight + ((bg >>> 8) & 0xFF) * bgWeight);
        int b = Math.round((fg & 0xFF) * fgWeight + (bg & 0xFF) * bgWeight);
        return 0xFF000000 | (clampByte(r) << 16) | (clampByte(g) << 8) | clampByte(b);
    }

    /** WCAG 2.x relative luminance in [0, 1]. */
    public static float getRelativeLuminance(int color) {
        return 0.2126f * SRGB_TO_LINEAR[(color >>> 16) & 0xFF]
            + 0.7152f * SRGB_TO_LINEAR[(color >>> 8) & 0xFF]
            + 0.0722f * SRGB_TO_LINEAR[color & 0xFF];
    }

    /** WCAG 2.x contrast ratio in [1, 21]. */
    public static float getContrastRatio(int color1, int color2) {
        float l1 = getRelativeLuminance(color1);
        float l2 = getRelativeLuminance(color2);
        return contrastFromLuminance(l1, l2);
    }

    private static float contrastFromLuminance(float l1, float l2) {
        float lighter = Math.max(l1, l2);
        float darker = Math.min(l1, l2);
        return (lighter + 0.05f) / (darker + 0.05f);
    }

    /**
     * Adjusts {@code fg} toward black or white if its WCAG contrast against {@code bg} is below
     * {@code minContrastRatio}, while leaving exact {@code fg == bg} cells untouched (preserving
     * intentional solid blocks/separators) and leaving already-readable colors unchanged.
     */
    public static int ensureMinimumContrast(int fg, int bg, float minContrastRatio) {
        return ensureMinimumContrast(fg, bg, minContrastRatio, false);
    }

    /**
     * Same as {@link #ensureMinimumContrast(int, int, float)}, except when {@code allowSameRgb}
     * is {@code true} (distinct semantic color indices that happened to resolve to the same RGB),
     * identical RGB pairs are still rescued.
     */
    public static int ensureMinimumContrast(int fg, int bg, float minContrastRatio, boolean allowSameRgb) {
        if (minContrastRatio <= 1.0f) return fg;
        if (!allowSameRgb && (fg & 0x00FFFFFF) == (bg & 0x00FFFFFF)) return fg;

        float bgLum = getRelativeLuminance(bg);
        float fgLum = getRelativeLuminance(fg);
        if (contrastFromLuminance(fgLum, bgLum) >= minContrastRatio) return fg;

        // Pick the higher-contrast anchor (pure white vs pure black) relative to bg.
        float contrastWithWhite = contrastFromLuminance(1.0f, bgLum);
        float contrastWithBlack = contrastFromLuminance(0.0f, bgLum);
        int target = (contrastWithBlack >= contrastWithWhite) ? 0xFF000000 : 0xFFFFFFFF;
        float maxPossible = Math.max(contrastWithWhite, contrastWithBlack);
        if (maxPossible <= minContrastRatio) return target;

        // Binary search minimal blend t in [0, 1] from fg toward target to reach minContrastRatio
        // while preserving as much original hue as possible.
        float lo = 0f;
        float hi = 1f;
        int best = target;
        for (int i = 0; i < 8; i++) {
            float mid = (lo + hi) * 0.5f;
            int candidate = blendColor(target, fg, mid);
            float ratio = contrastFromLuminance(getRelativeLuminance(candidate), bgLum);
            if (ratio >= minContrastRatio) {
                best = candidate;
                hi = mid;
            } else {
                lo = mid;
            }
        }
        return best;
    }

    private static int clampByte(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

}
