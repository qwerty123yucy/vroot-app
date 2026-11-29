package com.termux.terminal;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Extracts clickable links from a {@link TerminalEmulator} buffer with two layers of precision:
 * <ol>
 *   <li>Explicit OSC 8 cell hyperlinks ({@link TerminalRow#getHyperlink(int)}), which survive arbitrary
 *       wrapping, padding, wide characters, and hidden link labels intact.</li>
 *   <li>Layout-aware multi-line plain URL stitching that handles both native terminal soft-wrap and
 *       TUI-padded/indented/quoted/boxed wraps (e.g. {@code "  https://...  "}, {@code "  │ https://..."},
 *       or {@code "│ ... │"}) while guarding against gluing unrelated prose lines via style continuity
 *       and boundary heuristics.</li>
 * </ol>
 */
public final class TerminalUrlExtractor {

    private static final int MAX_WRAP_ROWS = 16;

    private TerminalUrlExtractor() {}

    /** Result of inspecting a single tapped cell {@code (column, externalRow)}. */
    public static final class TapLinkCandidate {
        /** True if resolved directly from an explicit OSC 8 hyperlink; {@link #text} is the exact URI. */
        public final boolean isOsc8;
        /** Either the exact OSC 8 URI or the stitched token text containing the tapped cell. */
        public final String text;
        /** UTF-16 character offset within {@link #text} corresponding to the tapped cell (0 for OSC 8). */
        public final int tapOffset;

        public TapLinkCandidate(boolean isOsc8, String text, int tapOffset) {
            this.isOsc8 = isOsc8;
            this.text = text;
            this.tapOffset = tapOffset;
        }
    }

    /** One chronological link item or stitched text block collected for "Select URL". */
    public static final class TranscriptLinkEntry {
        public final int row;
        public final boolean isOsc8;
        public final String text;

        public TranscriptLinkEntry(int row, boolean isOsc8, String text) {
            this.row = row;
            this.isOsc8 = isOsc8;
            this.text = text;
        }
    }

    /**
     * Resolves a link candidate at {@code (column, externalRow)} in the active buffer.
     * Returns {@code null} if the tap landed on blank space, a divider, or out-of-bounds coordinates.
     */
    public static TapLinkCandidate extractTapCandidate(TerminalEmulator emulator, int column, int externalRow) {
        if (emulator == null) return null;
        TerminalBuffer screen = emulator.getScreen();
        if (screen == null) return null;
        if (column < 0 || column >= screen.mColumns
            || externalRow < -screen.getActiveTranscriptRows()
            || externalRow >= screen.mScreenRows) {
            return null;
        }

        // 1. Explicit OSC 8 hyperlink metadata always wins (unbroken across wraps/margins/hidden labels).
        String osc8Uri = emulator.getHyperlinkUriAt(column, externalRow);
        if (osc8Uri != null && !osc8Uri.isEmpty()) {
            return new TapLinkCandidate(true, osc8Uri, 0);
        }

        // 2. Plain-text fallback with TUI margin / gutter / style-aware multi-line stitching.
        TerminalRow rowObj = screen.getRowIfAllocated(externalRow);
        if (rowObj == null) return null;

        List<RowSegment> segments = parseRowSegments(rowObj, screen.mColumns, false);
        RowSegment tappedSeg = findSegmentContainingColumn(segments, column);
        if (tappedSeg == null || tappedSeg.tokens.isEmpty()) return null;

        int tokenIndex = tappedSeg.findTokenIndexAtColumn(column);
        if (tokenIndex < 0) return null;

        Token tappedToken = tappedSeg.tokens.get(tokenIndex);
        int tapOffset = tappedToken.charOffsetForColumn(column);
        boolean isFirstToken = (tokenIndex == 0);
        boolean isLastToken = (tokenIndex == tappedSeg.tokens.size() - 1);

        List<String> prefixParts = new ArrayList<>();
        if (isFirstToken) {
            RowSegment curr = tappedSeg;
            int minRow = Math.max(-screen.getActiveTranscriptRows(), externalRow - MAX_WRAP_ROWS);
            for (int r = externalRow - 1; r >= minRow; r--) {
                RowSegment prev = findMatchingSegment(screen, r, curr, false);
                if (prev == null || !canContinueUrl(prev, curr)) break;
                Token prevTail = prev.lastToken();
                prefixParts.add(prevTail.text);
                tapOffset += prevTail.text.length();
                if (!prev.isSingleToken() || containsUrlScheme(prevTail.text)) break;
                curr = prev;
            }
        }

        List<String> suffixParts = new ArrayList<>();
        if (isLastToken) {
            RowSegment curr = tappedSeg;
            int maxRow = Math.min(screen.mScreenRows - 1, externalRow + MAX_WRAP_ROWS);
            for (int r = externalRow + 1; r <= maxRow; r++) {
                RowSegment next = findMatchingSegment(screen, r, curr, false);
                if (next == null || !canContinueUrl(curr, next)) break;
                Token nextHead = next.firstToken();
                suffixParts.add(nextHead.text);
                if (!next.isSingleToken()) break;
                curr = next;
            }
        }

        StringBuilder stitched = new StringBuilder();
        for (int i = prefixParts.size() - 1; i >= 0; i--) {
            stitched.append(prefixParts.get(i));
        }
        stitched.append(tappedToken.text);
        for (int i = 0; i < suffixParts.size(); i++) {
            stitched.append(suffixParts.get(i));
        }

        return new TapLinkCandidate(false, stitched.toString(), tapOffset);
    }

    /**
     * Collects all OSC 8 URIs and stitched plain-text blocks across transcript + screen in
     * chronological (top-to-bottom) order for the "Select URL" dialog.
     * Cells already carrying an OSC 8 hyperlink are masked out of the plain-text pass so truncated
     * visible link labels never produce broken duplicates alongside their exact OSC 8 URIs.
     */
    public static List<TranscriptLinkEntry> collectTranscriptLinks(TerminalEmulator emulator) {
        List<TranscriptLinkEntry> entries = new ArrayList<>();
        if (emulator == null) return entries;
        TerminalBuffer screen = emulator.getScreen();
        if (screen == null) return entries;

        final int columns = screen.mColumns;
        final int startRow = -screen.getActiveTranscriptRows();
        final int endRow = screen.mScreenRows - 1;

        Map<Long, OpenSegmentState> openStates = new HashMap<>();

        for (int r = startRow; r <= endRow; r++) {
            TerminalRow rowObj = screen.getRowIfAllocated(r);
            if (rowObj == null) {
                flushAllOpenStates(openStates, entries);
                continue;
            }

            // Pass A: Explicit OSC 8 hyperlinks on this row in left-to-right order.
            if (rowObj.mLinks != null) {
                int prevLinkId = 0;
                for (int c = 0; c < columns; c++) {
                    int linkId = rowObj.mLinks[c];
                    if (linkId != 0 && linkId != prevLinkId) {
                        String uri = emulator.getHyperlinkUri(linkId);
                        if (uri != null && !uri.isEmpty()) {
                            entries.add(new TranscriptLinkEntry(r, true, uri));
                        }
                    }
                    prevLinkId = linkId;
                }
            }

            // Pass B: Plain-text segments (masking OSC 8 cells) with multi-line URL stitching.
            List<RowSegment> segments = parseRowSegments(rowObj, columns, true);
            Map<Long, OpenSegmentState> nextStates = new HashMap<>();

            for (int i = 0; i < segments.size(); i++) {
                RowSegment seg = segments.get(i);
                long key = segmentSlotKey(seg.leftBoundCol, seg.rightBoundCol);
                OpenSegmentState prevState = openStates.remove(key);

                if (seg.tokens.isEmpty()) {
                    if (prevState != null) {
                        prevState.flushInto(entries);
                    }
                    continue;
                }

                if (prevState != null && prevState.urlActive && canContinueUrl(prevState.lastSegment, seg)) {
                    // Stitch first token seamlessly onto the open URL.
                    prevState.text.append(seg.firstToken().text);
                    prevState.lastRow = r;
                    if (seg.isSingleToken()) {
                        prevState.lastSegment = seg;
                        prevState.urlActive = true;
                        nextStates.put(key, prevState);
                    } else {
                        prevState.flushInto(entries);
                        OpenSegmentState fresh = OpenSegmentState.fromRemainingTokens(seg, r);
                        if (fresh != null) {
                            nextStates.put(key, fresh);
                        }
                    }
                } else {
                    if (prevState != null) {
                        prevState.flushInto(entries);
                    }
                    OpenSegmentState fresh = OpenSegmentState.fromSegment(seg, r);
                    if (fresh != null) {
                        nextStates.put(key, fresh);
                    }
                }
            }

            flushAllOpenStates(openStates, entries);
            openStates = nextStates;
        }

        flushAllOpenStates(openStates, entries);
        return entries;
    }

    private static void flushAllOpenStates(Map<Long, OpenSegmentState> states, List<TranscriptLinkEntry> entries) {
        if (states.isEmpty()) return;
        for (OpenSegmentState state : states.values()) {
            state.flushInto(entries);
        }
        states.clear();
    }

    private static long segmentSlotKey(int leftBoundCol, int rightBoundCol) {
        return (((long) leftBoundCol) << 32) | (rightBoundCol & 0xffffffffL);
    }

    private static final class OpenSegmentState {
        final StringBuilder text = new StringBuilder();
        RowSegment lastSegment;
        int lastRow;
        boolean urlActive;

        static OpenSegmentState fromSegment(RowSegment seg, int row) {
            if (seg.tokens.isEmpty()) return null;
            OpenSegmentState s = new OpenSegmentState();
            appendTokens(s.text, seg.tokens, 0);
            s.lastSegment = seg;
            s.lastRow = row;
            s.urlActive = containsUrlScheme(seg.lastToken().text);
            return s;
        }

        static OpenSegmentState fromRemainingTokens(RowSegment seg, int row) {
            if (seg.tokens.size() <= 1) return null;
            OpenSegmentState s = new OpenSegmentState();
            appendTokens(s.text, seg.tokens, 1);
            s.lastSegment = seg;
            s.lastRow = row;
            s.urlActive = containsUrlScheme(seg.lastToken().text);
            return s;
        }

        private static void appendTokens(StringBuilder sb, List<Token> tokens, int startIdx) {
            for (int i = startIdx; i < tokens.size(); i++) {
                if (i > startIdx) sb.append(' ');
                sb.append(tokens.get(i).text);
            }
        }

        void flushInto(List<TranscriptLinkEntry> entries) {
            if (text.length() > 0 && containsUrlScheme(text.toString())) {
                entries.add(new TranscriptLinkEntry(lastRow, false, text.toString()));
            }
        }
    }

    // -------------------------------------------------------------------------
    // Row parsing & horizontal segmentation
    // -------------------------------------------------------------------------

    private static final class DecodedRow {
        final int columns;
        final int[] codePoints;      // Base code point per column (-1 for 2nd half of wide char)
        final String[] cellStrings;  // Full UTF-16 string (base + combining) for start cell, null for 2nd half
        final long[] styles;

        DecodedRow(TerminalRow row, int columns, boolean maskOsc8) {
            this.columns = columns;
            this.codePoints = new int[columns];
            this.cellStrings = new String[columns];
            this.styles = new long[columns];

            final char[] text = row.mText;
            final int spaceUsed = row.getSpaceUsed();
            int col = 0;
            int i = 0;
            while (i < spaceUsed && col < columns) {
                int start = i;
                int cp = Character.codePointAt(text, i, spaceUsed);
                i += Character.charCount(cp);
                int width = WcWidth.width(cp);
                if (width <= 0) {
                    // Leading stray combining char before column 0; skip safely.
                    continue;
                }
                while (i < spaceUsed) {
                    int nextCp = Character.codePointAt(text, i, spaceUsed);
                    if (WcWidth.width(nextCp) <= 0) {
                        i += Character.charCount(nextCp);
                    } else {
                        break;
                    }
                }
                boolean masked = maskOsc8 && row.getHyperlink(col) != 0;
                long style = row.getStyle(col);
                if (masked) {
                    codePoints[col] = ' ';
                    cellStrings[col] = " ";
                    styles[col] = style;
                    if (width == 2 && col + 1 < columns) {
                        codePoints[col + 1] = ' ';
                        cellStrings[col + 1] = " ";
                        styles[col + 1] = style;
                    }
                } else {
                    codePoints[col] = cp;
                    cellStrings[col] = (i - start == 1) ? null : new String(text, start, i - start);
                    styles[col] = style;
                    if (width == 2 && col + 1 < columns) {
                        codePoints[col + 1] = -1;
                        cellStrings[col + 1] = null;
                        styles[col + 1] = style;
                    }
                }
                col += width;
            }
            while (col < columns) {
                codePoints[col] = ' ';
                styles[col] = row.getStyle(col);
                col++;
            }
        }

        void appendCell(StringBuilder sb, int col) {
            int cp = codePoints[col];
            if (cp < 0) return;
            if (cellStrings[col] != null) {
                sb.append(cellStrings[col]);
            } else {
                sb.append((char) cp);
            }
        }

        int cellCharLength(int col) {
            int cp = codePoints[col];
            if (cp < 0) return 0;
            return (cellStrings[col] != null) ? cellStrings[col].length() : 1;
        }
    }

    private static final class Token {
        final String text;
        final int startCol;
        final int endCol; // exclusive
        final long startStyle;
        final long endStyle;
        final int[] colOffsets; // UTF-16 offset relative to token start for col in [startCol, endCol)

        Token(String text, int startCol, int endCol, long startStyle, long endStyle, int[] colOffsets) {
            this.text = text;
            this.startCol = startCol;
            this.endCol = endCol;
            this.startStyle = startStyle;
            this.endStyle = endStyle;
            this.colOffsets = colOffsets;
        }

        int charOffsetForColumn(int col) {
            int idx = col - startCol;
            if (idx < 0) return 0;
            if (idx >= colOffsets.length) return Math.max(0, text.length() - 1);
            return colOffsets[idx];
        }
    }

    private static final class RowSegment {
        final int leftBoundCol;
        final int rightBoundCol;
        final int effectiveRightBoundCol;
        final int leftDividerChar;
        final int rightDividerChar;
        final int quoteCol;
        final int contentStartCol;
        final int contentEndCol; // exclusive
        final boolean lineWrap;
        final List<Token> tokens;

        RowSegment(int leftBoundCol, int rightBoundCol, int effectiveRightBoundCol,
                   int leftDividerChar, int rightDividerChar,
                   int quoteCol, int contentStartCol, int contentEndCol, boolean lineWrap, List<Token> tokens) {
            this.leftBoundCol = leftBoundCol;
            this.rightBoundCol = rightBoundCol;
            this.effectiveRightBoundCol = effectiveRightBoundCol;
            this.leftDividerChar = leftDividerChar;
            this.rightDividerChar = rightDividerChar;
            this.quoteCol = quoteCol;
            this.contentStartCol = contentStartCol;
            this.contentEndCol = contentEndCol;
            this.lineWrap = lineWrap;
            this.tokens = tokens;
        }

        boolean isSingleToken() {
            return tokens.size() == 1;
        }

        Token firstToken() {
            return tokens.isEmpty() ? null : tokens.get(0);
        }

        Token lastToken() {
            return tokens.isEmpty() ? null : tokens.get(tokens.size() - 1);
        }

        int findTokenIndexAtColumn(int col) {
            for (int i = 0; i < tokens.size(); i++) {
                Token t = tokens.get(i);
                if (col >= t.startCol && col < t.endCol) return i;
            }
            return -1;
        }
    }

    private static List<RowSegment> parseRowSegments(TerminalRow row, int columns, boolean maskOsc8) {
        DecodedRow decoded = new DecodedRow(row, columns, maskOsc8);
        List<RowSegment> segments = new ArrayList<>(2);

        int segStart = 0;
        int leftDiv = 0;
        for (int c = 0; c <= columns; c++) {
            boolean atEnd = (c == columns);
            boolean isDiv = !atEnd && isVerticalDivider(decoded, c);
            if (atEnd || isDiv) {
                int rightDiv = isDiv ? decoded.codePoints[c] : 0;
                if (c > segStart) {
                    boolean wrap = row.mLineWrap && (c == columns);
                    segments.add(buildSegment(decoded, segStart, c, leftDiv, rightDiv, wrap));
                }
                segStart = c + 1;
                leftDiv = rightDiv;
            }
        }
        return segments;
    }

    private static boolean isVerticalDivider(DecodedRow row, int col) {
        int cp = row.codePoints[col];
        // Leave isolated right-edge scrollbar bars to buildSegment() so thumb/track rows keep matching bounds.
        if (col >= row.columns - 2 && col > 0 && row.codePoints[col - 1] == ' '
            && isTrailingScrollbarGlyph(cp)
            && (col == row.columns - 1 || row.codePoints[row.columns - 1] == ' ')) {
            return false;
        }
        // Box-drawing vertical bars & left block bars (never valid URL characters).
        if (cp == '│' || cp == '┃' || cp == '║'
            || cp == '▏' || cp == '▎' || cp == '▍' || cp == '▌') {
            return true;
        }
        // Treat ASCII '|' as a table/pane border only when isolated by spaces or screen edges.
        if (cp == '|') {
            boolean leftSpace = (col == 0) || (row.codePoints[col - 1] == ' ');
            boolean rightSpace = (col == row.columns - 1) || (row.codePoints[col + 1] == ' ');
            return leftSpace && rightSpace;
        }
        return false;
    }

    private static boolean isTrailingScrollbarGlyph(int cp) {
        return cp == '│' || cp == '┃' || cp == '║'
            || cp == '┆' || cp == '┇' || cp == '┊' || cp == '┋'
            || cp == '█' || cp == '▓' || cp == '▒' || cp == '░'
            || cp == '▐' || cp == '▕';
    }

    private static RowSegment buildSegment(DecodedRow row, int leftBound, int rightBound,
                                           int leftDiv, int rightDiv, boolean lineWrap) {
        int c = leftBound;
        while (c < rightBound && row.codePoints[c] == ' ') c++;

        // Strip a leading Markdown blockquote prefix ('>' followed by at least one space).
        int quoteCol = -1;
        if (c < rightBound && row.codePoints[c] == '>'
            && (c + 1 < rightBound && row.codePoints[c + 1] == ' ')) {
            quoteCol = c;
            c++;
            while (c < rightBound && row.codePoints[c] == ' ') c++;
        }

        int contentStart = c;
        int contentEnd = rightBound;
        int effectiveRightBound = rightBound;
        while (contentEnd > contentStart && row.codePoints[contentEnd - 1] == ' ') {
            contentEnd--;
        }
        // Strip an isolated TUI scrollbar glyph at the far right screen edge (e.g. '█', '░', '▐', '┃'),
        // so thumb vs. blank track across adjacent rows does not break URL stitching.
        if (rightBound == row.columns && rightDiv == 0 && contentEnd >= rightBound - 1
            && contentEnd - 1 > contentStart
            && isTrailingScrollbarGlyph(row.codePoints[contentEnd - 1])
            && row.codePoints[contentEnd - 2] == ' ') {
            effectiveRightBound = contentEnd - 1;
            contentEnd--;
            while (contentEnd > contentStart && row.codePoints[contentEnd - 1] == ' ') {
                contentEnd--;
            }
        }

        List<Token> tokens = new ArrayList<>();
        int pos = contentStart;
        while (pos < contentEnd) {
            while (pos < contentEnd && row.codePoints[pos] == ' ') pos++;
            if (pos >= contentEnd) break;
            int tokStart = pos;
            StringBuilder sb = new StringBuilder();
            while (pos < contentEnd && row.codePoints[pos] != ' ') {
                row.appendCell(sb, pos);
                pos++;
            }
            int tokEnd = pos;
            int[] offsets = new int[tokEnd - tokStart];
            int charOff = 0;
            for (int col = tokStart; col < tokEnd; col++) {
                if (row.codePoints[col] < 0 && col > tokStart) {
                    offsets[col - tokStart] = offsets[col - tokStart - 1];
                } else {
                    offsets[col - tokStart] = charOff;
                    charOff += row.cellCharLength(col);
                }
            }
            int lastStyleCol = tokEnd - 1;
            if (lastStyleCol > tokStart && row.codePoints[lastStyleCol] < 0) lastStyleCol--;
            tokens.add(new Token(sb.toString(), tokStart, tokEnd,
                row.styles[tokStart], row.styles[lastStyleCol], offsets));
        }

        return new RowSegment(leftBound, rightBound, effectiveRightBound, leftDiv, rightDiv,
            quoteCol, contentStart, contentEnd, lineWrap, tokens);
    }

    private static RowSegment findSegmentContainingColumn(List<RowSegment> segments, int column) {
        for (int i = 0; i < segments.size(); i++) {
            RowSegment seg = segments.get(i);
            if (column >= seg.leftBoundCol && column < seg.rightBoundCol) return seg;
        }
        return null;
    }

    private static RowSegment findMatchingSegment(TerminalBuffer screen, int externalRow,
                                                  RowSegment ref, boolean maskOsc8) {
        TerminalRow rowObj = screen.getRowIfAllocated(externalRow);
        if (rowObj == null) return null;
        List<RowSegment> segs = parseRowSegments(rowObj, screen.mColumns, maskOsc8);
        for (int i = 0; i < segs.size(); i++) {
            RowSegment seg = segs.get(i);
            if (seg.leftBoundCol == ref.leftBoundCol
                && seg.rightBoundCol == ref.rightBoundCol
                && seg.leftDividerChar == ref.leftDividerChar
                && seg.rightDividerChar == ref.rightDividerChar
                && seg.quoteCol == ref.quoteCol) {
                return seg;
            }
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Multi-line URL continuation heuristics
    // -------------------------------------------------------------------------

    private static boolean canContinueUrl(RowSegment prev, RowSegment next) {
        if (prev.tokens.isEmpty() || next.tokens.isEmpty()) return false;
        if (prev.leftBoundCol != next.leftBoundCol
            || prev.rightBoundCol != next.rightBoundCol
            || prev.leftDividerChar != next.leftDividerChar
            || prev.rightDividerChar != next.rightDividerChar
            || prev.quoteCol != next.quoteCol) {
            return false;
        }

        Token tailTok = prev.lastToken();
        Token headTok = next.firstToken();
        String tail = tailTok.text;
        String head = headTok.text;
        if (tail.isEmpty() || head.isEmpty()) return false;

        // Never glue two separate URLs together.
        if (startsWithUrlScheme(head)) return false;
        // Never glue a Markdown list/heading/code-fence line onto a URL.
        if (isStructuralLineStart(head, next)) return false;

        char lastChar = tail.charAt(tail.length() - 1);
        if (isHardUrlEndChar(lastChar)) return false;

        char firstChar = head.charAt(0);
        if (!isValidUrlContinuationStartChar(firstChar)) return false;

        long styleA = normalizeLinkStyle(tailTok.endStyle);
        long styleB = normalizeLinkStyle(headTok.startStyle);
        boolean styledA = isStyledLink(tailTok.endStyle);
        int trailingGap = prev.effectiveRightBoundCol - prev.contentEndCol;

        // If the URL tail carries a distinct link style (underline or link color), require style continuity.
        // This cleanly prevents gluing normal prose on the next line onto a finished URL.
        if (styledA) {
            if (styleA != styleB) return false;
            boolean distinctLinkStyle = !hasSameStyleAsSurroundingProse(prev, next, styleA);
            if (distinctLinkStyle) {
                if (prev.lineWrap || trailingGap <= 6) return true;
                if (endsWithUrlDelimiter(lastChar) && trailingGap <= 16) return true;
                if (hasUrlSyntaxChar(head) || next.isSingleToken()) return true;
                return false;
            }
            // Paragraph-wide styling (e.g. an entire dim/colored blockquote): fall through to strict geometry.
        }

        // Strict geometry check for unstyled or paragraph-tinted text.
        if (prev.lineWrap || trailingGap <= 2) return true;
        if (trailingGap <= 6 && (endsWithUrlDelimiter(lastChar) || hasUrlSyntaxChar(head))) return true;
        return endsWithUrlDelimiter(lastChar) && trailingGap <= 12 && head.length() > trailingGap;
    }

    private static long normalizeLinkStyle(long style) {
        int fore = TextStyle.decodeForeColor(style);
        int effect = TextStyle.decodeEffect(style)
            & (TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE
               | TextStyle.CHARACTER_ATTRIBUTE_BOLD
               | TextStyle.CHARACTER_ATTRIBUTE_ITALIC
               | TextStyle.CHARACTER_ATTRIBUTE_DIM);
        return TextStyle.encode(fore, TextStyle.COLOR_INDEX_BACKGROUND, effect);
    }

    private static boolean isStyledLink(long style) {
        int effect = TextStyle.decodeEffect(style);
        if ((effect & TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE) != 0) return true;
        int fore = TextStyle.decodeForeColor(style);
        return fore != TextStyle.COLOR_INDEX_FOREGROUND;
    }

    private static boolean hasSameStyleAsSurroundingProse(RowSegment prev, RowSegment next, long linkStyle) {
        if (prev.tokens.size() > 1) {
            Token beforeTail = prev.tokens.get(prev.tokens.size() - 2);
            if (normalizeLinkStyle(beforeTail.endStyle) == linkStyle) return true;
        }
        if (next.tokens.size() > 1) {
            Token afterHead = next.tokens.get(1);
            if (normalizeLinkStyle(afterHead.startStyle) == linkStyle) return true;
        }
        return false;
    }

    static boolean containsUrlScheme(String s) {
        int idx = s.indexOf("://");
        while (idx > 0) {
            int start = idx - 1;
            while (start >= 0 && isSchemeChar(s.charAt(start))) start--;
            start++;
            if (start < idx && isAsciiLetter(s.charAt(start))) {
                return true;
            }
            idx = s.indexOf("://", idx + 3);
        }
        return false;
    }

    private static boolean startsWithUrlScheme(String s) {
        int idx = s.indexOf("://");
        if (idx <= 0 || idx > 16) return false;
        if (!isAsciiLetter(s.charAt(0))) return false;
        for (int i = 1; i < idx; i++) {
            if (!isSchemeChar(s.charAt(i))) return false;
        }
        return true;
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean isSchemeChar(char c) {
        return isAsciiLetter(c) || (c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.';
    }

    private static boolean isStructuralLineStart(String head, RowSegment row) {
        if (head.startsWith("```") || head.startsWith("#")) return true;
        if (row.tokens.size() > 1) {
            if (head.length() == 1) {
                char c = head.charAt(0);
                if (c == '-' || c == '*' || c == '+' || c == '•' || c == '▪' || c == '▸' || c == '>') {
                    return true;
                }
            }
            // Numbered list item like "1." or "2)" followed by text.
            if (head.length() <= 4) {
                char last = head.charAt(head.length() - 1);
                if (last == '.' || last == ')') {
                    boolean allDigits = head.length() > 1;
                    for (int i = 0; i < head.length() - 1; i++) {
                        if (head.charAt(i) < '0' || head.charAt(i) > '9') {
                            allDigits = false;
                            break;
                        }
                    }
                    if (allDigits) return true;
                }
            }
        }
        return false;
    }

    private static boolean isHardUrlEndChar(char c) {
        switch (c) {
            case ')':
            case ']':
            case '>':
            case '"':
            case '\'':
            case '`':
            case '，':
            case '。':
            case '、':
            case '；':
            case '：':
            case '！':
            case '？':
            case '）':
            case '】':
            case '》':
            case '」':
            case '』':
                return true;
            default:
                return false;
        }
    }

    private static boolean isValidUrlContinuationStartChar(char c) {
        if (isAsciiLetter(c) || (c >= '0' && c <= '9')) return true;
        switch (c) {
            case '/':
            case '.':
            case '-':
            case '_':
            case '~':
            case '%':
            case '?':
            case '&':
            case '=':
            case '#':
            case '+':
            case ':':
            case '@':
            case '!':
            case '$':
            case '*':
            case ',':
            case ';':
            case ')':
                return true;
            default:
                return false;
        }
    }

    private static boolean endsWithUrlDelimiter(char c) {
        switch (c) {
            case '/':
            case '?':
            case '&':
            case '=':
            case '%':
            case '-':
            case '_':
            case '.':
            case '#':
            case ':':
            case '+':
                return true;
            default:
                return false;
        }
    }

    private static boolean hasUrlSyntaxChar(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= '0' && c <= '9') || c == '/' || c == '?' || c == '&' || c == '='
                || c == '%' || c == '#' || c == '_' || c == '-' || c == ':' || c == '@' || c == '~') {
                return true;
            }
        }
        return false;
    }
}
