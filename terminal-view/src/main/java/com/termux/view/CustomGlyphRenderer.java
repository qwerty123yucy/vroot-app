package com.termux.view;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;

import com.termux.terminal.TerminalColors;
import com.termux.terminal.WcWidth;

/**
 * Pixel-aligned procedural renderer for terminal geometric glyphs:
 * <ul>
 *   <li>{@code U+2500..U+257F}: Box Drawing (light/heavy/double lines, corners, junctions, dashes, arcs, diagonals)</li>
 *   <li>{@code U+2580..U+259F}: Block Elements (eighths, halves, full block, shades, quadrants)</li>
 *   <li>{@code U+2800..U+28FF}: Braille Patterns (2x4 dot matrices)</li>
 *   <li>{@code U+E0B0..U+E0BF}: Powerline dividers, rounded caps, corner triangles, and slash separators</li>
 * </ul>
 * <p>
 * Adjacent cells share exact integer pixel endpoints ({@link #columnEdgePx(int, float)} and
 * {@link #rowTopPx(float, int)} / {@link #rowBottomPx(float)}), eliminating fractional-scaling
 * rounding gaps and subpixel alpha-blending seams without altering {@code mFontWidth} text layout.
 */
public final class CustomGlyphRenderer {

    /** Allocation-free primitive receiver used by both hardware {@link Canvas} and JVM pixel tests. */
    public interface PrimitiveSink {
        void fillRect(int left, int top, int right, int bottom, int color);
        void fillCircle(float cx, float cy, float radius, int color);
        void strokeLine(float x1, float y1, float x2, float y2, float strokeWidth, int color);
        void strokeArc(float ovalLeft, float ovalTop, float ovalRight, float ovalBottom,
                       float startAngle, float sweepAngle, float strokeWidth, int color);
        void strokeRoundedCorner(float startX, float startY, float tan1X, float tan1Y,
                                 float ovalLeft, float ovalTop, float ovalRight, float ovalBottom,
                                 float startAngle, float sweepAngle, float endX, float endY,
                                 float strokeWidth, int color);
        void fillTriangle(float x0, float y0, float x1, float y1, float x2, float y2, int color);
        void fillHalfCircle(int cellLeft, int cellTop, int cellRight, int cellBottom,
                            boolean rightConvex, int color);
    }

    private static final int ARM_NONE = 0;
    private static final int ARM_LIGHT = 1;
    private static final int ARM_HEAVY = 2;
    private static final int ARM_DOUBLE = 3;

    /**
     * Packed 4-direction arm weights for {@code U+2500..U+257F}:
     * {@code (up << 6) | (right << 4) | (down << 2) | left}, where {@code 0=none, 1=light, 2=heavy, 3=double}.
     * Zero entries correspond to dashed, arc, or diagonal codepoints handled by dedicated routines.
     */
    static final byte[] BOX_ARMS = new byte[] {
        (byte) 0x11, (byte) 0x22, (byte) 0x44, (byte) 0x88, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00, // U+2500..U+2507 ─━│┃┄┅┆┇
        (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x14, (byte) 0x24, (byte) 0x18, (byte) 0x28, // U+2508..U+250F ┈┉┊┋┌┍┎┏
        (byte) 0x05, (byte) 0x06, (byte) 0x09, (byte) 0x0A, (byte) 0x50, (byte) 0x60, (byte) 0x90, (byte) 0xA0, // U+2510..U+2517 ┐┑┒┓└┕┖┗
        (byte) 0x41, (byte) 0x42, (byte) 0x81, (byte) 0x82, (byte) 0x54, (byte) 0x64, (byte) 0x94, (byte) 0x58, // U+2518..U+251F ┘┙┚┛├┝┞┟
        (byte) 0x98, (byte) 0xA4, (byte) 0x68, (byte) 0xA8, (byte) 0x45, (byte) 0x46, (byte) 0x85, (byte) 0x49, // U+2520..U+2527 ┠┡┢┣┤┥┦┧
        (byte) 0x89, (byte) 0x86, (byte) 0x4A, (byte) 0x8A, (byte) 0x15, (byte) 0x16, (byte) 0x25, (byte) 0x26, // U+2528..U+252F ┨┩┪┫┬┭┮┯
        (byte) 0x19, (byte) 0x1A, (byte) 0x29, (byte) 0x2A, (byte) 0x51, (byte) 0x52, (byte) 0x61, (byte) 0x62, // U+2530..U+2537 ┰┱┲┳┴┵┶┷
        (byte) 0x91, (byte) 0x92, (byte) 0xA1, (byte) 0xA2, (byte) 0x55, (byte) 0x56, (byte) 0x65, (byte) 0x66, // U+2538..U+253F ┸┹┺┻┼┽┾┿
        (byte) 0x95, (byte) 0x59, (byte) 0x99, (byte) 0x96, (byte) 0xA5, (byte) 0x5A, (byte) 0x69, (byte) 0xA6, // U+2540..U+2547 ╀╁╂╃╄╅╆╇
        (byte) 0x6A, (byte) 0x9A, (byte) 0xA9, (byte) 0xAA, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00, // U+2548..U+254F ╈╉╊╋╌╍╎╏
        (byte) 0x33, (byte) 0xCC, (byte) 0x34, (byte) 0x1C, (byte) 0x3C, (byte) 0x07, (byte) 0x0D, (byte) 0x0F, // U+2550..U+2557 ═║╒╓╔╕╖╗
        (byte) 0x70, (byte) 0xD0, (byte) 0xF0, (byte) 0x43, (byte) 0xC1, (byte) 0xC3, (byte) 0x74, (byte) 0xDC, // U+2558..U+255F ╘╙╚╛╜╝╞╟
        (byte) 0xFC, (byte) 0x47, (byte) 0xCD, (byte) 0xCF, (byte) 0x37, (byte) 0x1D, (byte) 0x3F, (byte) 0x73, // U+2560..U+2567 ╠╡╢╣╤╥╦╧
        (byte) 0xD1, (byte) 0xF3, (byte) 0x77, (byte) 0xDD, (byte) 0xFF, (byte) 0x00, (byte) 0x00, (byte) 0x00, // U+2568..U+256F ╨╩╪╫╬╭╮╯
        (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x01, (byte) 0x40, (byte) 0x10, (byte) 0x04, // U+2570..U+2577 ╰╱╲╳╴╵╶╷
        (byte) 0x02, (byte) 0x80, (byte) 0x20, (byte) 0x08, (byte) 0x21, (byte) 0x48, (byte) 0x12, (byte) 0x84  // U+2578..U+257F ╸╹╺╻╼╽╾╿
    };

    /** 4-bit quadrant masks ({@code UL=1, UR=2, LL=4, LR=8}) for {@code U+2596..U+259F} (▖▗▘▙▚▛▜▝▞▟). */
    private static final byte[] QUADRANT_MASKS = new byte[] {
        4, 8, 1, 13, 9, 7, 11, 2, 6, 14
    };

    /** ISO/TR 11548-1 bit positions for Braille dots: left col rows 0..3, right col rows 0..3. */
    private static final int[] BRAILLE_LEFT_BITS = new int[] { 0x01, 0x02, 0x04, 0x40 };
    private static final int[] BRAILLE_RIGHT_BITS = new int[] { 0x08, 0x10, 0x20, 0x80 };

    private CanvasSink mCanvasSink;

    public static boolean isCustomGlyph(int codePoint) {
        return (codePoint >= 0x2500 && codePoint <= 0x259F)
            || (codePoint >= 0x2800 && codePoint <= 0x28FF)
            || (codePoint >= 0xE0B0 && codePoint <= 0xE0BF);
    }

    /** Integer X pixel boundary for the left edge of {@code column}. */
    public static int columnEdgePx(int column, float fontWidth) {
        return Math.round(column * fontWidth);
    }

    /** Integer Y pixel boundary for the bottom edge of a row ending at {@code y}. */
    public static int rowBottomPx(float y) {
        return Math.round(y);
    }

    /** Integer Y pixel boundary for the top edge of a row ending at {@code y}. */
    public static int rowTopPx(float y, int lineSpacing) {
        return Math.round(y) - lineSpacing;
    }

    /** Nominal light box-drawing stroke width in pixels, uniform across all columns for a given font width. */
    public static int lightStrokePx(float fontWidth) {
        return Math.max(1, Math.round(fontWidth / 6.0f));
    }

    public void drawRun(Canvas canvas, char[] text, int startCharIndex, int runWidthChars,
                        int startColumn, float fontWidth, int rowTop, int rowBottom,
                        int foreColor, int backColor) {
        if (mCanvasSink == null) {
            mCanvasSink = new CanvasSink();
        }
        mCanvasSink.bind(canvas);
        try {
            emitRun(mCanvasSink, text, startCharIndex, runWidthChars, startColumn, fontWidth,
                rowTop, rowBottom, foreColor, backColor);
        } finally {
            mCanvasSink.unbind();
        }
    }

    public static void emitRun(PrimitiveSink sink, char[] text, int startCharIndex, int runWidthChars,
                               int startColumn, float fontWidth, int rowTop, int rowBottom,
                               int foreColor, int backColor) {
        if (runWidthChars <= 0 || rowBottom <= rowTop) return;
        final int endIndex = startCharIndex + runWidthChars;
        final int lightStroke = lightStrokePx(fontWidth);
        int idx = startCharIndex;
        int col = startColumn;

        while (idx < endIndex) {
            int cp = Character.codePointAt(text, idx, endIndex);
            int charCount = Character.charCount(cp);
            int w = WcWidth.width(cp);
            if (w <= 0) {
                idx += charCount;
                continue;
            }

            if (cp == 0x2588) {
                // Coalesce contiguous full blocks (█) into a single gapless integer rectangle.
                int spanCols = w;
                idx += charCount;
                while (idx < endIndex) {
                    int nextCp = Character.codePointAt(text, idx, endIndex);
                    int nextCount = Character.charCount(nextCp);
                    int nextW = WcWidth.width(nextCp);
                    if (nextW <= 0) {
                        idx += nextCount;
                    } else if (nextCp == 0x2588) {
                        spanCols += nextW;
                        idx += nextCount;
                    } else {
                        break;
                    }
                }
                int x0 = columnEdgePx(col, fontWidth);
                int x1 = columnEdgePx(col + spanCols, fontWidth);
                if (x1 > x0) {
                    sink.fillRect(x0, rowTop, x1, rowBottom, foreColor);
                }
                col += spanCols;
                continue;
            }

            int x0 = columnEdgePx(col, fontWidth);
            int x1 = columnEdgePx(col + w, fontWidth);
            if (x1 > x0) {
                emitGlyph(sink, cp, x0, rowTop, x1, rowBottom, lightStroke, foreColor, backColor);
            }
            col += w;
            idx += charCount;
        }
    }

    public static void emitGlyph(PrimitiveSink sink, int cp, int x0, int y0, int x1, int y1,
                                 int lightStroke, int foreColor, int backColor) {
        if (x1 <= x0 || y1 <= y0) return;
        if (cp >= 0x2580 && cp <= 0x259F) {
            emitBlockElement(sink, cp, x0, y0, x1, y1, foreColor, backColor);
        } else if (cp >= 0x2500 && cp <= 0x257F) {
            emitBoxDrawing(sink, cp, x0, y0, x1, y1, lightStroke, foreColor);
        } else if (cp >= 0x2800 && cp <= 0x28FF) {
            emitBraille(sink, cp - 0x2800, x0, y0, x1, y1, foreColor);
        } else if (cp >= 0xE0B0 && cp <= 0xE0BF) {
            emitPowerline(sink, cp, x0, y0, x1, y1, lightStroke, foreColor);
        }
    }

    private static int splitEighth(int origin, int span, int eighth) {
        if (eighth <= 0) return origin;
        if (eighth >= 8) return origin + span;
        int offset = Math.round(span * (eighth / 8.0f));
        if (span >= 2) {
            if (offset < 1) offset = 1;
            else if (offset > span - 1) offset = span - 1;
        }
        return origin + offset;
    }

    private static void emitBlockElement(PrimitiveSink sink, int cp, int x0, int y0, int x1, int y1,
                                         int foreColor, int backColor) {
        final int w = x1 - x0;
        final int h = y1 - y0;

        if (cp == 0x2580) { // ▀ UPPER HALF BLOCK
            sink.fillRect(x0, y0, x1, splitEighth(y0, h, 4), foreColor);
        } else if (cp >= 0x2581 && cp <= 0x2587) { // ▁..▇ LOWER 1/8..7/8 BLOCK
            int k = cp - 0x2580;
            sink.fillRect(x0, splitEighth(y0, h, 8 - k), x1, y1, foreColor);
        } else if (cp == 0x2588) { // █ FULL BLOCK
            sink.fillRect(x0, y0, x1, y1, foreColor);
        } else if (cp >= 0x2589 && cp <= 0x258F) { // ▉..▏ LEFT 7/8..1/8 BLOCK
            int k = 0x2590 - cp;
            sink.fillRect(x0, y0, splitEighth(x0, w, k), y1, foreColor);
        } else if (cp == 0x2590) { // ▐ RIGHT HALF BLOCK
            sink.fillRect(splitEighth(x0, w, 4), y0, x1, y1, foreColor);
        } else if (cp >= 0x2591 && cp <= 0x2593) { // ░▒▓ LIGHT / MEDIUM / DARK SHADE
            float weight = (cp == 0x2591) ? 0.25f : (cp == 0x2592) ? 0.50f : 0.75f;
            sink.fillRect(x0, y0, x1, y1, TerminalColors.blendColor(foreColor, backColor, weight));
        } else if (cp == 0x2594) { // ▔ UPPER ONE EIGHTH BLOCK
            sink.fillRect(x0, y0, x1, splitEighth(y0, h, 1), foreColor);
        } else if (cp == 0x2595) { // ▕ RIGHT ONE EIGHTH BLOCK
            sink.fillRect(splitEighth(x0, w, 7), y0, x1, y1, foreColor);
        } else { // U+2596..U+259F ▖..▟ QUADRANTS
            int mask = QUADRANT_MASKS[cp - 0x2596] & 0x0F;
            int xm = splitEighth(x0, w, 4);
            int ym = splitEighth(y0, h, 4);
            if ((mask & 0x03) == 0x03) {
                sink.fillRect(x0, y0, x1, ym, foreColor);
            } else {
                if ((mask & 0x01) != 0) sink.fillRect(x0, y0, xm, ym, foreColor);
                if ((mask & 0x02) != 0) sink.fillRect(xm, y0, x1, ym, foreColor);
            }
            if ((mask & 0x0C) == 0x0C) {
                sink.fillRect(x0, ym, x1, y1, foreColor);
            } else {
                if ((mask & 0x04) != 0) sink.fillRect(x0, ym, xm, y1, foreColor);
                if ((mask & 0x08) != 0) sink.fillRect(xm, ym, x1, y1, foreColor);
            }
        }
    }

    private static void emitBoxDrawing(PrimitiveSink sink, int cp, int x0, int y0, int x1, int y1,
                                       int nominalLight, int color) {
        final int w = x1 - x0;
        final int h = y1 - y0;
        final int minDim = Math.min(w, h);
        final int light = Math.max(1, Math.min(nominalLight, minDim));
        final int heavy = Math.max(light, Math.min(Math.max(light + 1, light * 2), minDim));

        int arms = BOX_ARMS[cp - 0x2500] & 0xFF;
        if (arms != 0) {
            int up = (arms >>> 6) & 0x03;
            int right = (arms >>> 4) & 0x03;
            int down = (arms >>> 2) & 0x03;
            int left = arms & 0x03;
            if (up == ARM_DOUBLE || right == ARM_DOUBLE || down == ARM_DOUBLE || left == ARM_DOUBLE) {
                emitDoubleBoxArms(sink, x0, y0, x1, y1, w, h, light, up, right, down, left, color);
            } else {
                emitSingleBoxArms(sink, x0, y0, x1, y1, w, h, light, heavy, up, right, down, left, color);
            }
            return;
        }

        // Dashed lines: U+2504..U+250B (3/4 dashes) and U+254C..U+254F (2 dashes)
        if ((cp >= 0x2504 && cp <= 0x250B) || (cp >= 0x254C && cp <= 0x254F)) {
            final int segments;
            final int base;
            if (cp >= 0x254C) {
                segments = 2;
                base = cp - 0x254C;
            } else if (cp >= 0x2508) {
                segments = 4;
                base = cp - 0x2508;
            } else {
                segments = 3;
                base = cp - 0x2504;
            }
            boolean isHeavy = (base & 1) != 0;
            boolean vertical = (base & 2) != 0;
            int thickness = isHeavy ? heavy : light;
            emitDashedLine(sink, x0, y0, w, h, segments, thickness, vertical, color);
            return;
        }

        // Rounded corners: U+256D..U+2570 (╭╮╯╰)
        if (cp >= 0x256D && cp <= 0x2570) {
            emitArcCorner(sink, cp, x0, y0, x1, y1, w, h, light, color);
            return;
        }

        // Diagonals: U+2571..U+2573 (╱╲╳)
        if (cp == 0x2571 || cp == 0x2573) {
            sink.strokeLine(x1, y0, x0, y1, light, color);
        }
        if (cp == 0x2572 || cp == 0x2573) {
            sink.strokeLine(x0, y0, x1, y1, light, color);
        }
    }

    private static void emitSingleBoxArms(PrimitiveSink sink, int x0, int y0, int x1, int y1,
                                          int w, int h, int light, int heavy,
                                          int up, int right, int down, int left, int color) {
        int hL0 = y0 + (h - light) / 2, hL1 = hL0 + light;
        int hH0 = y0 + (h - heavy) / 2, hH1 = hH0 + heavy;
        int vL0 = x0 + (w - light) / 2, vL1 = vL0 + light;
        int vH0 = x0 + (w - heavy) / 2, vH1 = vH0 + heavy;

        boolean vHasHeavy = (up == ARM_HEAVY || down == ARM_HEAVY);
        boolean hHasHeavy = (left == ARM_HEAVY || right == ARM_HEAVY);
        int jx0 = vHasHeavy ? vH0 : vL0;
        int jx1 = vHasHeavy ? vH1 : vL1;
        int jy0 = hHasHeavy ? hH0 : hL0;
        int jy1 = hHasHeavy ? hH1 : hL1;

        if (left != ARM_NONE && left == right) {
            int hy0 = (left == ARM_HEAVY) ? hH0 : hL0;
            int hy1 = (left == ARM_HEAVY) ? hH1 : hL1;
            sink.fillRect(x0, hy0, x1, hy1, color);
        } else {
            if (left != ARM_NONE) {
                int hy0 = (left == ARM_HEAVY) ? hH0 : hL0;
                int hy1 = (left == ARM_HEAVY) ? hH1 : hL1;
                sink.fillRect(x0, hy0, jx1, hy1, color);
            }
            if (right != ARM_NONE) {
                int hy0 = (right == ARM_HEAVY) ? hH0 : hL0;
                int hy1 = (right == ARM_HEAVY) ? hH1 : hL1;
                sink.fillRect(jx0, hy0, x1, hy1, color);
            }
        }

        if (up != ARM_NONE && up == down) {
            int vx0 = (up == ARM_HEAVY) ? vH0 : vL0;
            int vx1 = (up == ARM_HEAVY) ? vH1 : vL1;
            sink.fillRect(vx0, y0, vx1, y1, color);
        } else {
            if (up != ARM_NONE) {
                int vx0 = (up == ARM_HEAVY) ? vH0 : vL0;
                int vx1 = (up == ARM_HEAVY) ? vH1 : vL1;
                sink.fillRect(vx0, y0, vx1, jy1, color);
            }
            if (down != ARM_NONE) {
                int vx0 = (down == ARM_HEAVY) ? vH0 : vL0;
                int vx1 = (down == ARM_HEAVY) ? vH1 : vL1;
                sink.fillRect(vx0, jy0, vx1, y1, color);
            }
        }
    }

    private static void emitDoubleBoxArms(PrimitiveSink sink, int x0, int y0, int x1, int y1,
                                          int w, int h, int light,
                                          int up, int right, int down, int left, int color) {
        int dStroke = light;
        int gap = Math.max(1, light);
        int minDim = Math.min(w, h);
        if (2 * dStroke + gap > minDim) {
            gap = 1;
            if (2 * dStroke + gap > minDim) {
                dStroke = Math.max(1, (minDim - 1) / 2);
                if (2 * dStroke + gap > minDim) gap = 0;
            }
        }
        int span = 2 * dStroke + gap;

        int ht0 = y0 + (h - span) / 2, ht1 = ht0 + dStroke;
        int hb0 = ht1 + gap, hb1 = hb0 + dStroke;
        int vl0 = x0 + (w - span) / 2, vl1 = vl0 + dStroke;
        int vr0 = vl1 + gap, vr1 = vr0 + dStroke;

        int hL0 = y0 + (h - light) / 2, hL1 = hL0 + light;
        int vL0 = x0 + (w - light) / 2, vL1 = vL0 + light;

        // Horizontal arms
        if (left == ARM_DOUBLE && right == ARM_DOUBLE) {
            if (up == ARM_DOUBLE) {
                sink.fillRect(x0, ht0, vl1, ht1, color);
                sink.fillRect(vr0, ht0, x1, ht1, color);
            } else {
                sink.fillRect(x0, ht0, x1, ht1, color);
            }
            if (down == ARM_DOUBLE) {
                sink.fillRect(x0, hb0, vl1, hb1, color);
                sink.fillRect(vr0, hb0, x1, hb1, color);
            } else {
                sink.fillRect(x0, hb0, x1, hb1, color);
            }
        } else if (right == ARM_DOUBLE) {
            if (up == ARM_DOUBLE || down == ARM_DOUBLE) {
                sink.fillRect(up == ARM_DOUBLE ? vr0 : vl0, ht0, x1, ht1, color);
                sink.fillRect(down == ARM_DOUBLE ? vr0 : vl0, hb0, x1, hb1, color);
            } else {
                sink.fillRect(vL0, ht0, x1, ht1, color);
                sink.fillRect(vL0, hb0, x1, hb1, color);
            }
        } else if (left == ARM_DOUBLE) {
            if (up == ARM_DOUBLE || down == ARM_DOUBLE) {
                sink.fillRect(x0, ht0, up == ARM_DOUBLE ? vl1 : vr1, ht1, color);
                sink.fillRect(x0, hb0, down == ARM_DOUBLE ? vl1 : vr1, hb1, color);
            } else {
                sink.fillRect(x0, ht0, vL1, ht1, color);
                sink.fillRect(x0, hb0, vL1, hb1, color);
            }
        } else if (left == ARM_LIGHT && right == ARM_LIGHT) {
            sink.fillRect(x0, hL0, x1, hL1, color);
        } else if (right == ARM_LIGHT) {
            int startX = (up == ARM_DOUBLE && down == ARM_DOUBLE) ? vr0 : vl0;
            sink.fillRect(startX, hL0, x1, hL1, color);
        } else if (left == ARM_LIGHT) {
            int endX = (up == ARM_DOUBLE && down == ARM_DOUBLE) ? vl1 : vr1;
            sink.fillRect(x0, hL0, endX, hL1, color);
        }

        // Vertical arms
        if (up == ARM_DOUBLE && down == ARM_DOUBLE) {
            if (left == ARM_DOUBLE) {
                sink.fillRect(vl0, y0, vl1, ht1, color);
                sink.fillRect(vl0, hb0, vl1, y1, color);
            } else {
                sink.fillRect(vl0, y0, vl1, y1, color);
            }
            if (right == ARM_DOUBLE) {
                sink.fillRect(vr0, y0, vr1, ht1, color);
                sink.fillRect(vr0, hb0, vr1, y1, color);
            } else {
                sink.fillRect(vr0, y0, vr1, y1, color);
            }
        } else if (down == ARM_DOUBLE) {
            if (left == ARM_DOUBLE || right == ARM_DOUBLE) {
                sink.fillRect(vl0, left == ARM_DOUBLE ? hb0 : ht0, vl1, y1, color);
                sink.fillRect(vr0, right == ARM_DOUBLE ? hb0 : ht0, vr1, y1, color);
            } else {
                sink.fillRect(vl0, hL0, vl1, y1, color);
                sink.fillRect(vr0, hL0, vr1, y1, color);
            }
        } else if (up == ARM_DOUBLE) {
            if (left == ARM_DOUBLE || right == ARM_DOUBLE) {
                sink.fillRect(vl0, y0, vl1, left == ARM_DOUBLE ? ht1 : hb1, color);
                sink.fillRect(vr0, y0, vr1, right == ARM_DOUBLE ? ht1 : hb1, color);
            } else {
                sink.fillRect(vl0, y0, vl1, hL1, color);
                sink.fillRect(vr0, y0, vr1, hL1, color);
            }
        } else if (up == ARM_LIGHT && down == ARM_LIGHT) {
            sink.fillRect(vL0, y0, vL1, y1, color);
        } else if (down == ARM_LIGHT) {
            int startY = (left == ARM_DOUBLE && right == ARM_DOUBLE) ? hb0 : ht0;
            sink.fillRect(vL0, startY, vL1, y1, color);
        } else if (up == ARM_LIGHT) {
            int endY = (left == ARM_DOUBLE && right == ARM_DOUBLE) ? ht1 : hb1;
            sink.fillRect(vL0, y0, vL1, endY, color);
        }
    }

    private static void emitDashedLine(PrimitiveSink sink, int x0, int y0, int w, int h,
                                       int segments, int thickness, boolean vertical, int color) {
        int totalLen = vertical ? h : w;
        int cross0 = vertical ? (x0 + (w - thickness) / 2) : (y0 + (h - thickness) / 2);
        int cross1 = cross0 + thickness;

        for (int i = 0; i < segments; i++) {
            int slotStart = Math.round(i * totalLen / (float) segments);
            int slotEnd = Math.round((i + 1) * totalLen / (float) segments);
            int slotLen = slotEnd - slotStart;
            if (slotLen <= 0) continue;
            int dashLen = (slotLen <= 1) ? 1 : Math.max(1, Math.min(slotLen - 1, Math.round(slotLen * 0.65f)));
            int pad = (slotLen - dashLen) / 2;
            int d0 = slotStart + pad;
            int d1 = d0 + dashLen;
            if (vertical) {
                sink.fillRect(cross0, y0 + d0, cross1, y0 + d1, color);
            } else {
                sink.fillRect(x0 + d0, cross0, x0 + d1, cross1, color);
            }
        }
    }

    private static void emitArcCorner(PrimitiveSink sink, int cp, int x0, int y0, int x1, int y1,
                                      int w, int h, int light, int color) {
        int v0 = x0 + (w - light) / 2, v1 = v0 + light;
        int h0 = y0 + (h - light) / 2, h1 = h0 + light;
        float cx = (v0 + v1) * 0.5f;
        float cy = (h0 + h1) * 0.5f;
        float margin = (Math.min(w, h) >= 8) ? 2.0f : 0.0f;
        float maxRx = Math.min(cx - x0, x1 - cx) - margin;
        float maxRy = Math.min(cy - y0, y1 - cy) - margin;
        float r = Math.max(1.0f, Math.min(maxRx, maxRy));

        switch (cp) {
            case 0x256D: // ╭ DOWN AND RIGHT: (cx, y1) -> (cx, cy+r) -> arc(180..270) -> (x1, cy)
                sink.strokeRoundedCorner(cx, y1, cx, cy + r,
                    cx, cy, cx + 2f * r, cy + 2f * r, 180f, 90f, x1, cy, light, color);
                break;
            case 0x256E: // ╮ DOWN AND LEFT: (x0, cy) -> (cx-r, cy) -> arc(270..360) -> (cx, y1)
                sink.strokeRoundedCorner(x0, cy, cx - r, cy,
                    cx - 2f * r, cy, cx, cy + 2f * r, 270f, 90f, cx, y1, light, color);
                break;
            case 0x256F: // ╯ UP AND LEFT: (cx, y0) -> (cx, cy-r) -> arc(0..90) -> (x0, cy)
                sink.strokeRoundedCorner(cx, y0, cx, cy - r,
                    cx - 2f * r, cy - 2f * r, cx, cy, 0f, 90f, x0, cy, light, color);
                break;
            case 0x2570: // ╰ UP AND RIGHT: (x1, cy) -> (cx+r, cy) -> arc(90..180) -> (cx, y0)
                sink.strokeRoundedCorner(x1, cy, cx + r, cy,
                    cx, cy - 2f * r, cx + 2f * r, cy, 90f, 90f, cx, y0, light, color);
                break;
        }
    }

    private static void emitBraille(PrimitiveSink sink, int mask, int x0, int y0, int x1, int y1, int color) {
        if (mask == 0) return;
        float w = x1 - x0;
        float h = y1 - y0;
        float cxLeft = x0 + w * 0.25f;
        float cxRight = x0 + w * 0.75f;
        float radius = Math.max(0.75f, Math.min(w * 0.18f, h * 0.09f));

        for (int row = 0; row < 4; row++) {
            float cy = y0 + h * (row + 0.5f) * 0.25f;
            if ((mask & BRAILLE_LEFT_BITS[row]) != 0) {
                sink.fillCircle(cxLeft, cy, radius, color);
            }
            if ((mask & BRAILLE_RIGHT_BITS[row]) != 0) {
                sink.fillCircle(cxRight, cy, radius, color);
            }
        }
    }

    private static void emitPowerline(PrimitiveSink sink, int cp, int x0, int y0, int x1, int y1,
                                      int nominalLight, int color) {
        float w = x1 - x0;
        float h = y1 - y0;
        float yMid = (y0 + y1) * 0.5f;
        float sw = Math.max(1f, Math.min(nominalLight, Math.min(w, h) * 0.5f));
        float halfSw = sw * 0.5f;

        switch (cp) {
            case 0xE0B0: //  Left hard divider (solid right-pointing triangle anchored at x0)
                sink.fillTriangle(x0, y0, x1, yMid, x0, y1, color);
                break;
            case 0xE0B1: { //  Left soft divider (thin '>' chevron)
                float tipX = Math.max(x0 + halfSw, x1 - halfSw);
                sink.strokeLine(x0, y0, tipX, yMid, sw, color);
                sink.strokeLine(tipX, yMid, x0, y1, sw, color);
                break;
            }
            case 0xE0B2: //  Right hard divider (solid left-pointing triangle anchored at x1)
                sink.fillTriangle(x1, y0, x0, yMid, x1, y1, color);
                break;
            case 0xE0B3: { //  Right soft divider (thin '<' chevron)
                float tipX = Math.min(x1 - halfSw, x0 + halfSw);
                sink.strokeLine(x1, y0, tipX, yMid, sw, color);
                sink.strokeLine(tipX, yMid, x1, y1, sw, color);
                break;
            }
            case 0xE0B4: //  Right half-circle thick (anchored at x0, convex right)
                sink.fillHalfCircle(x0, y0, x1, y1, true, color);
                break;
            case 0xE0B5: { //  Right half-circle thin
                float rx = Math.max(0.5f, w - halfSw);
                sink.strokeArc(x0 - rx, y0 + halfSw, x0 + rx, y1 - halfSw, -90f, 180f, sw, color);
                break;
            }
            case 0xE0B6: //  Left half-circle thick (anchored at x1, convex left)
                sink.fillHalfCircle(x0, y0, x1, y1, false, color);
                break;
            case 0xE0B7: { //  Left half-circle thin
                float rx = Math.max(0.5f, w - halfSw);
                sink.strokeArc(x1 - rx, y0 + halfSw, x1 + rx, y1 - halfSw, 90f, 180f, sw, color);
                break;
            }
            case 0xE0B8: //  Lower-left solid triangle
                sink.fillTriangle(x0, y0, x1, y1, x0, y1, color);
                break;
            case 0xE0B9: //  Backslash separator
            case 0xE0BF: //  Backslash separator
                sink.strokeLine(x0, y0, x1, y1, sw, color);
                break;
            case 0xE0BA: //  Lower-right solid triangle
                sink.fillTriangle(x1, y0, x1, y1, x0, y1, color);
                break;
            case 0xE0BB: //  Forwardslash separator
            case 0xE0BD: //  Forwardslash separator
                sink.strokeLine(x0, y1, x1, y0, sw, color);
                break;
            case 0xE0BC: //  Upper-left solid triangle
                sink.fillTriangle(x0, y0, x1, y0, x0, y1, color);
                break;
            case 0xE0BE: //  Upper-right solid triangle
                sink.fillTriangle(x0, y0, x1, y0, x1, y1, color);
                break;
        }
    }

    private static final class CanvasSink implements PrimitiveSink {
        private final Paint mFillPaint = new Paint();
        private final Paint mSmoothPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path mPath = new Path();
        private final RectF mRectF = new RectF();
        private Canvas mCanvas;

        CanvasSink() {
            mFillPaint.setAntiAlias(false);
            mFillPaint.setStyle(Paint.Style.FILL);
            mSmoothPaint.setStrokeCap(Paint.Cap.BUTT);
            mSmoothPaint.setStrokeJoin(Paint.Join.MITER);
        }

        void bind(Canvas canvas) {
            mCanvas = canvas;
        }

        void unbind() {
            mCanvas = null;
        }

        @Override
        public void fillRect(int left, int top, int right, int bottom, int color) {
            mFillPaint.setColor(color);
            mCanvas.drawRect(left, top, right, bottom, mFillPaint);
        }

        @Override
        public void fillCircle(float cx, float cy, float radius, int color) {
            mSmoothPaint.setStyle(Paint.Style.FILL);
            mSmoothPaint.setColor(color);
            mCanvas.drawCircle(cx, cy, radius, mSmoothPaint);
        }

        @Override
        public void strokeLine(float x1, float y1, float x2, float y2, float strokeWidth, int color) {
            mSmoothPaint.setStyle(Paint.Style.STROKE);
            mSmoothPaint.setStrokeWidth(strokeWidth);
            mSmoothPaint.setColor(color);
            mCanvas.drawLine(x1, y1, x2, y2, mSmoothPaint);
        }

        @Override
        public void strokeArc(float ovalLeft, float ovalTop, float ovalRight, float ovalBottom,
                              float startAngle, float sweepAngle, float strokeWidth, int color) {
            mSmoothPaint.setStyle(Paint.Style.STROKE);
            mSmoothPaint.setStrokeWidth(strokeWidth);
            mSmoothPaint.setColor(color);
            mRectF.set(ovalLeft, ovalTop, ovalRight, ovalBottom);
            mCanvas.drawArc(mRectF, startAngle, sweepAngle, false, mSmoothPaint);
        }

        @Override
        public void strokeRoundedCorner(float startX, float startY, float tan1X, float tan1Y,
                                        float ovalLeft, float ovalTop, float ovalRight, float ovalBottom,
                                        float startAngle, float sweepAngle, float endX, float endY,
                                        float strokeWidth, int color) {
            mSmoothPaint.setStyle(Paint.Style.STROKE);
            mSmoothPaint.setStrokeWidth(strokeWidth);
            mSmoothPaint.setColor(color);
            mRectF.set(ovalLeft, ovalTop, ovalRight, ovalBottom);
            mPath.reset();
            mPath.moveTo(startX, startY);
            mPath.lineTo(tan1X, tan1Y);
            mPath.arcTo(mRectF, startAngle, sweepAngle, false);
            mPath.lineTo(endX, endY);
            mCanvas.drawPath(mPath, mSmoothPaint);
        }

        @Override
        public void fillTriangle(float x0, float y0, float x1, float y1, float x2, float y2, int color) {
            mSmoothPaint.setStyle(Paint.Style.FILL);
            mSmoothPaint.setColor(color);
            mPath.reset();
            mPath.moveTo(x0, y0);
            mPath.lineTo(x1, y1);
            mPath.lineTo(x2, y2);
            mPath.close();
            mCanvas.drawPath(mPath, mSmoothPaint);
        }

        @Override
        public void fillHalfCircle(int cellLeft, int cellTop, int cellRight, int cellBottom,
                                   boolean rightConvex, int color) {
            mSmoothPaint.setStyle(Paint.Style.FILL);
            mSmoothPaint.setColor(color);
            int w = cellRight - cellLeft;
            mPath.reset();
            if (rightConvex) {
                mRectF.set(cellLeft - w, cellTop, cellRight, cellBottom);
                mPath.moveTo(cellLeft, cellTop);
                mPath.arcTo(mRectF, -90f, 180f, false);
                mPath.close();
            } else {
                mRectF.set(cellLeft, cellTop, cellRight + w, cellBottom);
                mPath.moveTo(cellRight, cellBottom);
                mPath.arcTo(mRectF, 90f, 180f, false);
                mPath.close();
            }
            mCanvas.drawPath(mPath, mSmoothPaint);
        }
    }
}
