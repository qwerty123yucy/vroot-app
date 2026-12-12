package com.termux.view;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Typeface;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalColors;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TextStyle;
import com.termux.terminal.WcWidth;

/**
 * Renderer of a {@link TerminalEmulator} into a {@link Canvas}.
 * <p/>
 * Saves font metrics, so needs to be recreated each time the typeface or font size changes.
 */
public final class TerminalRenderer {

    public static final float DEFAULT_MINIMUM_CONTRAST = 2.4f;

    final int mTextSize;
    final Typeface mTypeface;
    final Typeface mBoldTypeface;
    final Typeface mItalicTypeface;
    final Typeface mBoldItalicTypeface;
    private float mMinimumContrast = DEFAULT_MINIMUM_CONTRAST;
    private boolean mCustomGlyphs = true;
    private final Paint mTextPaint = new Paint();
    private final Paint mFillPaint = new Paint();
    private final CustomGlyphRenderer mCustomGlyphRenderer = new CustomGlyphRenderer();

    /** The width of a single mono spaced character obtained by {@link Paint#measureText(String)} on a single 'X'. */
    final float mFontWidth;
    /** The {@link Paint#getFontSpacing()}. See http://www.fampennings.nl/maarten/android/08numgrid/font.png */
    final int mFontLineSpacing;
    /** The {@link Paint#ascent()}. See http://www.fampennings.nl/maarten/android/08numgrid/font.png */
    private final int mFontAscent;
    /** The {@link #mFontLineSpacing} + {@link #mFontAscent}. */
    final int mFontLineSpacingAndAscent;

    /** Widths measured with the regular paint; valid for this renderer's typeface and size only. */
    private final GlyphWidthCache mGlyphWidths = new GlyphWidthCache();

    public TerminalRenderer(int textSize, Typeface typeface) {
        this(textSize, typeface, null, null, null);
    }

    public TerminalRenderer(int textSize, Typeface typeface, Typeface boldTypeface,
                            Typeface italicTypeface, Typeface boldItalicTypeface) {
        mTextSize = textSize;
        mTypeface = typeface;
        mBoldTypeface = boldTypeface;
        mItalicTypeface = italicTypeface;
        mBoldItalicTypeface = boldItalicTypeface;

        mTextPaint.setTypeface(typeface);
        mTextPaint.setAntiAlias(true);
        mTextPaint.setTextSize(textSize);
        mFillPaint.setAntiAlias(false);
        mFillPaint.setStyle(Paint.Style.FILL);

        mFontLineSpacing = (int) Math.ceil(mTextPaint.getFontSpacing());
        mFontAscent = (int) Math.ceil(mTextPaint.ascent());
        mFontLineSpacingAndAscent = mFontLineSpacing + mFontAscent;
        mFontWidth = mTextPaint.measureText("X");
    }

    /** Render the terminal to a canvas with at a specified row scroll, and an optional rectangular selection. */
    public final void render(TerminalEmulator mEmulator, Canvas canvas, int topRow,
                             int selectionY1, int selectionY2, int selectionX1, int selectionX2) {
        render(mEmulator, canvas, topRow, 0f, selectionY1, selectionY2, selectionX1, selectionX2);
    }

    /** Render the terminal with continuous sub-row pixel offset (`0 <= subRowOffsetPx < mFontLineSpacing`). */
    public final void render(TerminalEmulator mEmulator, Canvas canvas, int topRow, float subRowOffsetPx,
                             int selectionY1, int selectionY2, int selectionX1, int selectionX2) {
        final boolean reverseVideo = mEmulator.isReverseVideo();
        final int visRows = mEmulator.getVisualRows();
        final boolean hasSubRowOffset = subRowOffsetPx > 0.5f && topRow < mEmulator.getMaxTopRow();
        final int endRow = Math.min(mEmulator.mRows,
            topRow + visRows + (hasSubRowOffset ? 1 : 0));
        final int columns = mEmulator.mColumns;
        final int cursorCol = mEmulator.getCursorCol();
        final int cursorRow = mEmulator.getCursorRow();
        final boolean cursorVisible = mEmulator.shouldCursorBeVisible();
        final TerminalBuffer screen = mEmulator.getScreen();
        final int[] palette = mEmulator.mColors.mCurrentColors;
        final int cursorShape = mEmulator.getCursorStyle();

        canvas.drawColor(
            palette[reverseVideo ? TextStyle.COLOR_INDEX_FOREGROUND : TextStyle.COLOR_INDEX_BACKGROUND],
            PorterDuff.Mode.SRC);

        if (hasSubRowOffset) {
            canvas.save();
            int clipTop = Math.max(0, mFontLineSpacingAndAscent);
            int clipBottom = mFontLineSpacingAndAscent + visRows * mFontLineSpacing;
            canvas.clipRect(0, clipTop, canvas.getWidth(), clipBottom);
        }

        float heightOffset = mFontLineSpacingAndAscent - (hasSubRowOffset ? subRowOffsetPx : 0f);
        for (int row = topRow; row < endRow; row++) {
            heightOffset += mFontLineSpacing;

            final int cursorX = (row == cursorRow && cursorVisible) ? cursorCol : -1;
            int selx1 = -1, selx2 = -1;
            if (row >= selectionY1 && row <= selectionY2) {
                if (row == selectionY1) selx1 = selectionX1;
                selx2 = (row == selectionY2) ? selectionX2 : mEmulator.mColumns;
            }

            TerminalRow lineObject = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row));
            final char[] line = lineObject.mText;
            final int charsUsedInLine = lineObject.getSpaceUsed();

            long lastRunStyle = 0;
            boolean lastRunInsideCursor = false;
            boolean lastRunInsideSelection = false;
            boolean lastRunInsideHyperlink = false;
            boolean lastRunCustomGlyph = false;
            int lastRunStartColumn = -1;
            int lastRunStartIndex = 0;
            boolean lastRunFontWidthMismatch = false;
            int currentCharIndex = 0;
            float measuredWidthForRun = 0.f;

            for (int column = 0; column < columns; ) {
                final char charAtIndex = line[currentCharIndex];
                final boolean charIsHighsurrogate = Character.isHighSurrogate(charAtIndex);
                final int charsForCodePoint = charIsHighsurrogate ? 2 : 1;
                final int codePoint = charIsHighsurrogate ? Character.toCodePoint(charAtIndex, line[currentCharIndex + 1]) : charAtIndex;
                final int codePointWcWidth = WcWidth.width(codePoint);
                final boolean insideCursor = (cursorX == column || (codePointWcWidth == 2 && cursorX == column + 1));
                final boolean insideSelection = column >= selx1 && column <= selx2;
                final boolean insideHyperlink = lineObject.getHyperlink(column) != 0;
                final long style = lineObject.getStyle(column);
                final boolean customGlyph = mCustomGlyphs && codePointWcWidth == 1 && CustomGlyphRenderer.isCustomGlyph(codePoint);

                // Check if the measured text width for this code point is not the same as that expected by wcwidth().
                // This could happen for some fonts which are not truly monospace, or for more exotic characters such as
                // smileys which android font renders as wide.
                // If this is detected, we draw this code point scaled to match what wcwidth() expects.
                final float measuredCodePointWidth;
                final boolean fontWidthMismatch;
                if (customGlyph) {
                    measuredCodePointWidth = mFontWidth;
                    fontWidthMismatch = false;
                } else {
                    measuredCodePointWidth = measureCodePoint(line, currentCharIndex, charsForCodePoint, codePoint);
                    fontWidthMismatch = Math.abs(measuredCodePointWidth / mFontWidth - codePointWcWidth) > 0.01;
                }

                if (style != lastRunStyle || insideCursor != lastRunInsideCursor || insideSelection != lastRunInsideSelection
                    || insideHyperlink != lastRunInsideHyperlink || customGlyph != lastRunCustomGlyph
                    || fontWidthMismatch || lastRunFontWidthMismatch) {
                    if (column == 0) {
                        // Skip first column as there is nothing to draw, just record the current style.
                    } else {
                        final int columnWidthSinceLastRun = column - lastRunStartColumn;
                        final int charsSinceLastRun = currentCharIndex - lastRunStartIndex;
                        int cursorColor = lastRunInsideCursor ? mEmulator.mColors.mCurrentColors[TextStyle.COLOR_INDEX_CURSOR] : 0;
                        boolean invertCursorTextColor = false;
                        if (lastRunInsideCursor && cursorShape == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK) {
                            invertCursorTextColor = true;
                        }
                        drawTextRun(canvas, line, palette, heightOffset, lastRunStartColumn, columnWidthSinceLastRun,
                            lastRunStartIndex, charsSinceLastRun, measuredWidthForRun,
                            cursorColor, cursorShape, lastRunStyle, reverseVideo || invertCursorTextColor || lastRunInsideSelection,
                            lastRunInsideHyperlink, lastRunCustomGlyph);
                    }
                    measuredWidthForRun = 0.f;
                    lastRunStyle = style;
                    lastRunInsideCursor = insideCursor;
                    lastRunInsideSelection = insideSelection;
                    lastRunInsideHyperlink = insideHyperlink;
                    lastRunCustomGlyph = customGlyph;
                    lastRunStartColumn = column;
                    lastRunStartIndex = currentCharIndex;
                    lastRunFontWidthMismatch = fontWidthMismatch;
                }
                measuredWidthForRun += measuredCodePointWidth;
                column += codePointWcWidth;
                currentCharIndex += charsForCodePoint;
                while (currentCharIndex < charsUsedInLine && WcWidth.width(line, currentCharIndex) <= 0) {
                    // Eat combining chars so that they are treated as part of the last non-combining code point,
                    // instead of e.g. being considered inside the cursor in the next run.
                    currentCharIndex += Character.isHighSurrogate(line[currentCharIndex]) ? 2 : 1;
                }
            }

            final int columnWidthSinceLastRun = columns - lastRunStartColumn;
            final int charsSinceLastRun = currentCharIndex - lastRunStartIndex;
            int cursorColor = lastRunInsideCursor ? mEmulator.mColors.mCurrentColors[TextStyle.COLOR_INDEX_CURSOR] : 0;
            boolean invertCursorTextColor = false;
            if (lastRunInsideCursor && cursorShape == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK) {
                invertCursorTextColor = true;
            }
            drawTextRun(canvas, line, palette, heightOffset, lastRunStartColumn, columnWidthSinceLastRun, lastRunStartIndex, charsSinceLastRun,
                measuredWidthForRun, cursorColor, cursorShape, lastRunStyle, reverseVideo || invertCursorTextColor || lastRunInsideSelection,
                lastRunInsideHyperlink, lastRunCustomGlyph);
        }

        if (hasSubRowOffset) {
            canvas.restore();
        }
    }

    private float measureCodePoint(char[] line, int charIndex, int charCount, int codePoint) {
        float width = mGlyphWidths.get(codePoint);
        if (Float.isNaN(width)) {
            width = mTextPaint.measureText(line, charIndex, charCount);
            mGlyphWidths.put(codePoint, width);
        }
        return width;
    }

    private void drawTextRun(Canvas canvas, char[] text, int[] palette, float y, int startColumn, int runWidthColumns,
                             int startCharIndex, int runWidthChars, float mes, int cursor, int cursorStyle,
                             long textStyle, boolean reverseVideo, boolean insideHyperlink, boolean customGlyphRun) {
        final int rawForeColor = TextStyle.decodeForeColor(textStyle);
        final int effect = TextStyle.decodeEffect(textStyle);
        final int rawBackColor = TextStyle.decodeBackColor(textStyle);
        final boolean bold = (effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0;
        final boolean underline = (effect & TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE) != 0;
        final boolean italic = (effect & TextStyle.CHARACTER_ATTRIBUTE_ITALIC) != 0;
        final boolean strikeThrough = (effect & TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH) != 0;
        final boolean dim = (effect & TextStyle.CHARACTER_ATTRIBUTE_DIM) != 0;

        int resolvedForeIdx = rawForeColor;
        int foreColor = rawForeColor;
        if ((foreColor & 0xff000000) != 0xff000000) {
            // Let bold have bright colors if applicable (one of the first 8):
            if (bold && foreColor >= 0 && foreColor < 8) {
                foreColor += 8;
                resolvedForeIdx = foreColor;
            }
            foreColor = palette[foreColor];
        }

        int backColor = rawBackColor;
        if ((backColor & 0xff000000) != 0xff000000) {
            backColor = palette[backColor];
        }

        // Reverse video here if _one and only one_ of the reverse flags are set:
        final boolean reverseVideoHere = reverseVideo ^ (effect & (TextStyle.CHARACTER_ATTRIBUTE_INVERSE)) != 0;
        if (reverseVideoHere) {
            int tmp = foreColor;
            foreColor = backColor;
            backColor = tmp;
        }

        float left = startColumn * mFontWidth;
        float right = left + runWidthColumns * mFontWidth;
        int cellLeft = CustomGlyphRenderer.columnEdgePx(startColumn, mFontWidth);
        int cellRight = CustomGlyphRenderer.columnEdgePx(startColumn + runWidthColumns, mFontWidth);
        int rowBottom = CustomGlyphRenderer.rowBottomPx(y);
        int rowTop = CustomGlyphRenderer.rowTopPx(y, mFontLineSpacing);

        if (backColor != palette[TextStyle.COLOR_INDEX_BACKGROUND] && cellRight > cellLeft && rowBottom > rowTop) {
            // Snap non-default cell backgrounds to shared integer endpoints without anti-aliasing seams.
            mFillPaint.setColor(backColor);
            canvas.drawRect(cellLeft, rowTop, cellRight, rowBottom, mFillPaint);
        }

        if (cursor != 0 && cellRight > cellLeft && rowBottom > rowTop) {
            mFillPaint.setColor(cursor);
            int cursorTop = rowTop;
            int cursorRight = cellRight;
            if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE) {
                cursorTop = rowBottom - Math.max(1, Math.round((rowBottom - rowTop) / 4.f));
            } else if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR) {
                cursorRight = cellLeft + Math.max(1, Math.round((cellRight - cellLeft) / 4.f));
            }
            canvas.drawRect(cellLeft, cursorTop, cursorRight, rowBottom, mFillPaint);
        }

        if ((effect & TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE) == 0) {
            // On light default backgrounds, shells/CLIs (such as Termux's stock bash PS1 "\e[0;97m$")
            // emit ANSI white (7) or bright white (15) assuming a dark terminal. Map those to crisp
            // ink / slate on default light backgrounds while keeping white intact on colored badges.
            if (!reverseVideoHere
                && rawBackColor == TextStyle.COLOR_INDEX_BACKGROUND
                && TerminalColors.isLightColor(backColor)
                && TerminalColors.isLightColor(foreColor)) {
                if (resolvedForeIdx == 15) {
                    foreColor = palette[TextStyle.COLOR_INDEX_FOREGROUND];
                } else if (resolvedForeIdx == 7) {
                    foreColor = TerminalColors.blendColor(palette[TextStyle.COLOR_INDEX_FOREGROUND], backColor, 0.70f);
                }
            }

            if (dim) {
                foreColor = TerminalColors.blendColor(foreColor, backColor, 2f / 3f);
            }

            int effectiveBg = (cursor != 0 && cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK)
                ? cursor : backColor;

            // Apply gentle contrast rescue only to genuinely low-contrast text runs, leaving
            // intentional fg == bg fills and box-drawing/block/border graphics untouched.
            if (mMinimumContrast > 1.0f
                && !customGlyphRun
                && rawForeColor != rawBackColor
                && !isGeometricOrWhitespaceRun(text, startCharIndex, runWidthChars)) {
                foreColor = TerminalColors.ensureMinimumContrast(foreColor, effectiveBg, mMinimumContrast, true);
            }

            if (customGlyphRun) {
                mCustomGlyphRenderer.drawRun(canvas, text, startCharIndex, runWidthChars,
                    startColumn, mFontWidth, rowTop, rowBottom, foreColor, effectiveBg);
                if ((underline || strikeThrough) && cellRight > cellLeft && rowBottom > rowTop) {
                    int linePx = Math.max(1, Math.round(mFontLineSpacing * 0.06f));
                    mFillPaint.setColor(foreColor);
                    if (underline) {
                        canvas.drawRect(cellLeft, rowBottom - linePx, cellRight, rowBottom, mFillPaint);
                    }
                    if (strikeThrough) {
                        int midY = (rowTop + rowBottom - linePx) / 2;
                        canvas.drawRect(cellLeft, midY, cellRight, midY + linePx, mFillPaint);
                    }
                }
                return;
            }

            Typeface runTypeface = mTypeface;
            boolean useFakeBold = false;
            float skewX = 0.f;
            if (bold && italic) {
                if (mBoldItalicTypeface != null) {
                    runTypeface = mBoldItalicTypeface;
                } else if (mBoldTypeface != null) {
                    runTypeface = mBoldTypeface;
                    skewX = -0.25f;
                } else if (mItalicTypeface != null) {
                    runTypeface = mItalicTypeface;
                    useFakeBold = true;
                } else {
                    useFakeBold = true;
                    skewX = -0.25f;
                }
            } else if (bold) {
                if (mBoldTypeface != null) {
                    runTypeface = mBoldTypeface;
                } else {
                    useFakeBold = true;
                }
            } else if (italic) {
                if (mItalicTypeface != null) {
                    runTypeface = mItalicTypeface;
                } else {
                    skewX = -0.25f;
                }
            }

            mTextPaint.setTypeface(runTypeface);
            mTextPaint.setFakeBoldText(useFakeBold);
            mTextPaint.setUnderlineText(underline);
            mTextPaint.setTextSkewX(skewX);
            mTextPaint.setStrikeThruText(strikeThrough);
            mTextPaint.setColor(foreColor);

            float baselineY = y - mFontLineSpacingAndAscent;
            float drawLeft = left;
            float mesCols = mes / mFontWidth;
            boolean savedMatrix = false;

            if (Math.abs(mesCols - runWidthColumns) > 0.01f && mesCols > 0.f) {
                if (isSingleCodePointRun(text, startCharIndex, runWidthChars)
                        && !isGeometricSpanRun(text, startCharIndex, runWidthChars)) {
                    if (mesCols < runWidthColumns) {
                        // Narrower isolated glyph (e.g. CJK in 2 monospace cells): keep natural 1:1 stroke ratio, center horizontally.
                        drawLeft = left + (runWidthColumns - mesCols) * mFontWidth * 0.5f;
                    } else {
                        // Overflowing isolated glyph: scale uniformly on X & Y so vertical and horizontal strokes stay even.
                        float scale = runWidthColumns / mesCols;
                        float pivotY = baselineY + mFontAscent * 0.5f;
                        canvas.save();
                        canvas.scale(scale, scale, left, pivotY);
                        savedMatrix = true;
                    }
                } else {
                    // Geometric spans or multi-char runs: preserve exact terminal column alignment.
                    canvas.save();
                    canvas.scale(runWidthColumns / mesCols, 1.f);
                    drawLeft = left * (mesCols / runWidthColumns);
                    savedMatrix = true;
                }
            }

            // The text alignment is the default Paint.Align.LEFT.
            canvas.drawTextRun(text, startCharIndex, runWidthChars, startCharIndex, runWidthChars, drawLeft, baselineY, false, mTextPaint);

            if (savedMatrix) canvas.restore();

            // Draw a subtle hairline underline under explicit OSC 8 hyperlinks that do not already carry SGR underline.
            if (insideHyperlink && !underline && !isGeometricOrWhitespaceRun(text, startCharIndex, runWidthChars)) {
                float ulThickness = Math.max(1f, mFontLineSpacing * 0.055f);
                float ulTop = Math.min(y - ulThickness, baselineY + Math.max(1.5f, mFontLineSpacingAndAscent * 0.30f));
                mTextPaint.setColor((foreColor & 0x00FFFFFF) | 0x60000000);
                canvas.drawRect(left, ulTop, right, ulTop + ulThickness, mTextPaint);
            }

            // Restore regular paint style so subsequent non-ASCII width measurements in render() stay consistent.
            if (runTypeface != mTypeface) mTextPaint.setTypeface(mTypeface);
            if (useFakeBold) mTextPaint.setFakeBoldText(false);
            if (skewX != 0.f) mTextPaint.setTextSkewX(0.f);
        }
    }

    private static boolean isSingleCodePointRun(char[] text, int start, int len) {
        if (len <= 0) return false;
        int i = start + (Character.isHighSurrogate(text[start]) && len >= 2 ? 2 : 1);
        int end = start + len;
        while (i < end) {
            int cp = Character.codePointAt(text, i, end);
            if (WcWidth.width(cp) > 0) return false;
            i += Character.charCount(cp);
        }
        return true;
    }

    private static boolean isGeometricChar(char ch) {
        return (ch >= 0x2500 && ch <= 0x259F)      // Box Drawing + Block Elements
            || (ch >= 0x2800 && ch <= 0x28FF)      // Braille Patterns
            || (ch >= 0xE0A0 && ch <= 0xE0D4);     // Powerline symbols
    }

    private static boolean isGeometricSpanRun(char[] text, int start, int len) {
        boolean sawGeometric = false;
        int end = start + len;
        for (int i = start; i < end; i++) {
            char ch = text[i];
            if (isGeometricChar(ch)) {
                sawGeometric = true;
            } else if (ch != ' ') {
                return false;
            }
        }
        return sawGeometric;
    }

    private static boolean isGeometricOrWhitespaceRun(char[] text, int start, int len) {
        int end = start + len;
        for (int i = start; i < end; i++) {
            char ch = text[i];
            if (ch != ' ' && !isGeometricChar(ch)) {
                return false;
            }
        }
        return true;
    }

    public void setMinimumContrast(float minimumContrast) {
        mMinimumContrast = Math.max(1.0f, Math.min(21.0f, minimumContrast));
    }

    public float getMinimumContrast() {
        return mMinimumContrast;
    }

    public void setCustomGlyphs(boolean enabled) {
        mCustomGlyphs = enabled;
    }

    public boolean isCustomGlyphsEnabled() {
        return mCustomGlyphs;
    }

    public float getFontWidth() {
        return mFontWidth;
    }

    public int getFontLineSpacing() {
        return mFontLineSpacing;
    }
}
