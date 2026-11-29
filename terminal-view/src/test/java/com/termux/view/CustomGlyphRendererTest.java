package com.termux.view;

import junit.framework.TestCase;

import java.util.ArrayList;
import java.util.List;

public class CustomGlyphRendererTest extends TestCase {

    private static final class PixelGridSink implements CustomGlyphRenderer.PrimitiveSink {
        final int width;
        final int height;
        final int[][] hitCount;
        final int[][] colorBuf;
        int circleCount;
        int lineCount;
        int arcCount;
        int triangleCount;
        int halfCircleCount;
        final List<float[]> triangles = new ArrayList<>();

        PixelGridSink(int width, int height, int bgColor) {
            this.width = width;
            this.height = height;
            this.hitCount = new int[height][width];
            this.colorBuf = new int[height][width];
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    colorBuf[y][x] = bgColor;
                }
            }
        }

        @Override
        public void fillRect(int left, int top, int right, int bottom, int color) {
            assertTrue("Non-empty rect width", right > left);
            assertTrue("Non-empty rect height", bottom > top);
            assertTrue("Bounds check", left >= 0 && top >= 0 && right <= width && bottom <= height);
            for (int y = top; y < bottom; y++) {
                for (int x = left; x < right; x++) {
                    hitCount[y][x]++;
                    colorBuf[y][x] = color;
                }
            }
        }

        @Override
        public void fillCircle(float cx, float cy, float radius, int color) {
            assertTrue(radius > 0f);
            circleCount++;
        }

        @Override
        public void strokeLine(float x1, float y1, float x2, float y2, float strokeWidth, int color) {
            assertTrue(strokeWidth >= 1f);
            lineCount++;
        }

        @Override
        public void strokeArc(float ovalLeft, float ovalTop, float ovalRight, float ovalBottom,
                              float startAngle, float sweepAngle, float strokeWidth, int color) {
            assertTrue(ovalRight > ovalLeft);
            assertTrue(ovalBottom > ovalTop);
            assertTrue(strokeWidth >= 1f);
            arcCount++;
        }

        @Override
        public void strokeRoundedCorner(float startX, float startY, float tan1X, float tan1Y,
                                        float ovalLeft, float ovalTop, float ovalRight, float ovalBottom,
                                        float startAngle, float sweepAngle, float endX, float endY,
                                        float strokeWidth, int color) {
            assertTrue(ovalRight > ovalLeft);
            assertTrue(ovalBottom > ovalTop);
            assertTrue(strokeWidth >= 1f);
            arcCount++;
        }

        @Override
        public void fillTriangle(float x0, float y0, float x1, float y1, float x2, float y2, int color) {
            triangleCount++;
            triangles.add(new float[] { x0, y0, x1, y1, x2, y2 });
        }

        @Override
        public void fillHalfCircle(int cellLeft, int cellTop, int cellRight, int cellBottom,
                                   boolean rightConvex, int color) {
            assertTrue(cellRight > cellLeft && cellBottom > cellTop);
            halfCircleCount++;
        }

        int countFilledPixels(int x0, int y0, int x1, int y1) {
            int sum = 0;
            for (int y = y0; y < y1; y++) {
                for (int x = x0; x < x1; x++) {
                    if (hitCount[y][x] > 0) sum++;
                }
            }
            return sum;
        }
    }

    public void testSupportedCodePointBoundaries() {
        assertFalse(CustomGlyphRenderer.isCustomGlyph('A'));
        assertFalse(CustomGlyphRenderer.isCustomGlyph(0x24FF));
        for (int cp = 0x2500; cp <= 0x259F; cp++) {
            assertTrue("Expected custom glyph U+" + Integer.toHexString(cp), CustomGlyphRenderer.isCustomGlyph(cp));
        }
        assertFalse(CustomGlyphRenderer.isCustomGlyph(0x25A0));
        for (int cp = 0x2800; cp <= 0x28FF; cp++) {
            assertTrue(CustomGlyphRenderer.isCustomGlyph(cp));
        }
        assertFalse(CustomGlyphRenderer.isCustomGlyph(0xE0A0)); // Git branch icon stays on Nerd Font
        for (int cp = 0xE0B0; cp <= 0xE0BF; cp++) {
            assertTrue(CustomGlyphRenderer.isCustomGlyph(cp));
        }
        assertFalse(CustomGlyphRenderer.isCustomGlyph(0xE0C0));
    }

    public void testBoxArmsTableMatchesOfficialUnicodeNames() {
        assertEquals(128, CustomGlyphRenderer.BOX_ARMS.length);
        for (int cp = 0x2500; cp <= 0x257F; cp++) {
            String name = Character.getName(cp);
            assertNotNull(name);
            String spec = name.replace("BOX DRAWINGS ", "");
            int actual = CustomGlyphRenderer.BOX_ARMS[cp - 0x2500] & 0xFF;

            if (spec.contains("DASH") || spec.contains("ARC") || spec.contains("DIAGONAL")) {
                assertEquals("Special box glyph must have 0 arm mask: " + name, 0, actual);
                continue;
            }

            int expected = parseExpectedUnicodeBoxArms(spec);
            assertEquals("Mismatch at U+" + Integer.toHexString(cp) + " (" + name + ")", expected, actual);
        }
    }

    private static int weightOf(String token) {
        if ("LIGHT".equals(token) || "SINGLE".equals(token)) return 1;
        if ("HEAVY".equals(token)) return 2;
        if ("DOUBLE".equals(token)) return 3;
        return 0;
    }

    private static int parseExpectedUnicodeBoxArms(String spec) {
        int up = 0, right = 0, down = 0, left = 0;
        String[] clauses = spec.split(" AND ");
        boolean firstClauseHasOwnWeight = false;
        for (String tok : clauses[0].split(" ")) {
            if (weightOf(tok) != 0) firstClauseHasOwnWeight = true;
        }

        if (!firstClauseHasOwnWeight) {
            // Should not happen, prefix weight is inside clause[0], e.g. "LIGHT DOWN" + "RIGHT"
            fail("Unexpected spec: " + spec);
        }

        // Check global prefix pattern like "LIGHT DOWN AND RIGHT" where clause[1] has no weight word
        boolean allClausesHaveWeight = true;
        for (String c : clauses) {
            boolean hasW = false;
            for (String tok : c.split(" ")) {
                if (weightOf(tok) != 0) hasW = true;
            }
            if (!hasW) allClausesHaveWeight = false;
        }

        if (!allClausesHaveWeight) {
            String[] allTokens = spec.replace(" AND ", " ").split(" ");
            int wt = weightOf(allTokens[0]);
            assertTrue("Expected prefix weight in " + spec, wt != 0);
            for (int i = 1; i < allTokens.length; i++) {
                String d = allTokens[i];
                if ("UP".equals(d)) up = wt;
                else if ("DOWN".equals(d)) down = wt;
                else if ("LEFT".equals(d)) left = wt;
                else if ("RIGHT".equals(d)) right = wt;
                else if ("HORIZONTAL".equals(d)) { left = wt; right = wt; }
                else if ("VERTICAL".equals(d)) { up = wt; down = wt; }
                else fail("Unknown token " + d + " in " + spec);
            }
        } else {
            for (String clause : clauses) {
                String[] toks = clause.split(" ");
                int wt = weightOf(toks[0]);
                int start = 1, end = toks.length;
                if (wt == 0) {
                    wt = weightOf(toks[toks.length - 1]);
                    start = 0;
                    end = toks.length - 1;
                }
                assertTrue("Expected weight in clause " + clause, wt != 0);
                for (int i = start; i < end; i++) {
                    String d = toks[i];
                    if ("UP".equals(d)) up = wt;
                    else if ("DOWN".equals(d)) down = wt;
                    else if ("LEFT".equals(d)) left = wt;
                    else if ("RIGHT".equals(d)) right = wt;
                    else if ("HORIZONTAL".equals(d)) { left = wt; right = wt; }
                    else if ("VERTICAL".equals(d)) { up = wt; down = wt; }
                    else fail("Unknown token " + d + " in " + spec);
                }
            }
        }
        return (up << 6) | (right << 4) | (down << 2) | left;
    }

    public void testGaplessProgressAndBlockGridAcrossFractionalFontWidthsAndSubRowScroll() {
        float[] widths = new float[] { 14.4f, 15.6f, 16.8f, 18.0f, 19.2f, 20.4f, 21.6f, 22.8f, 25.2f };
        int[] spacings = new int[] { 32, 35, 37, 40, 43, 45, 48, 51, 56 };
        float[] subOffsets = new float[] { 0.0f, 0.25f, 0.49f, 0.50f, 0.73f };

        for (int i = 0; i < widths.length; i++) {
            float fw = widths[i];
            int ls = spacings[i];
            for (float sub : subOffsets) {
                int cols = 16;
                int rows = 4;
                int canvasW = CustomGlyphRenderer.columnEdgePx(cols, fw) + 4;
                int canvasH = rows * ls + 20;
                PixelGridSink sink = new PixelGridSink(canvasW, canvasH, 0xFF000000);

                float baseStart = 10f - sub;
                int regionTop = CustomGlyphRenderer.rowTopPx(baseStart + ls, ls);
                int regionBottom = CustomGlyphRenderer.rowBottomPx(baseStart + rows * ls);
                int regionRight = CustomGlyphRenderer.columnEdgePx(cols, fw);

                char[] coalesced = "████████".toCharArray();
                char[] single = "█".toCharArray();
                for (int r = 0; r < rows; r++) {
                    float y = baseStart + (r + 1) * ls;
                    int rTop = CustomGlyphRenderer.rowTopPx(y, ls);
                    int rBot = CustomGlyphRenderer.rowBottomPx(y);
                    // First 8 columns as a coalesced run, remaining 8 as separate 1-col runs (simulating style changes)
                    CustomGlyphRenderer.emitRun(sink, coalesced, 0, 8, 0, fw, rTop, rBot, 0xFF33CC66, 0xFF000000);
                    for (int c = 8; c < cols; c++) {
                        CustomGlyphRenderer.emitRun(sink, single, 0, 1, c, fw, rTop, rBot, 0xFFCC6633, 0xFF000000);
                    }
                }

                for (int y = regionTop; y < regionBottom; y++) {
                    for (int x = 0; x < regionRight; x++) {
                        assertEquals("Gap or overlap at fw=" + fw + " sub=" + sub + " (" + x + "," + y + ")",
                            1, sink.hitCount[y][x]);
                    }
                }
            }
        }
    }

    public void testComplementaryHalfBlocksAndQuadrantsPartitionCellExactly() {
        // Test both odd and even cell dimensions (e.g. 19x43 for textSize=32, 18x40 for textSize=30)
        int[][] dims = new int[][] { { 19, 43 }, { 18, 40 }, { 15, 35 }, { 20, 45 } };
        int[][] complementaryPairs = new int[][] {
            { 0x2580, 0x2584 }, // ▀ + ▄
            { 0x258C, 0x2590 }, // ▌ + ▐
            { 0x2594, 0x2587 }, // ▔ (upper 1/8) + ▇ (lower 7/8)
            { 0x258F, 0x2595 }, // Wait: ▏ is left 1/8, ▉ is left 7/8; ▕ is right 1/8 + ▉ (0x2589) is left 7/8!
            { 0x2589, 0x2595 }, // ▉ (left 7/8) + ▕ (right 1/8)
            { 0x2598, 0x259F }, // ▘ (UL) + ▟ (UR+LL+LR)
            { 0x259D, 0x2599 }, // ▝ (UR) + ▙ (UL+LL+LR)
            { 0x2596, 0x259C }, // ▖ (LL) + ▜ (UL+UR+LR)
            { 0x2597, 0x259B }, // ▗ (LR) + ▛ (UL+UR+LL)
            { 0x259A, 0x259E }  // ▚ (UL+LR) + ▞ (UR+LL)
        };

        for (int[] dim : dims) {
            int w = dim[0], h = dim[1];
            for (int pairIdx = 0; pairIdx < complementaryPairs.length; pairIdx++) {
                if (pairIdx == 3) continue;
                int cpA = complementaryPairs[pairIdx][0];
                int cpB = complementaryPairs[pairIdx][1];
                PixelGridSink sink = new PixelGridSink(w, h, 0xFF000000);
                CustomGlyphRenderer.emitGlyph(sink, cpA, 0, 0, w, h, 3, 0xFFFFFFFF, 0xFF000000);
                CustomGlyphRenderer.emitGlyph(sink, cpB, 0, 0, w, h, 3, 0xFFFFFFFF, 0xFF000000);
                for (int y = 0; y < h; y++) {
                    for (int x = 0; x < w; x++) {
                        assertEquals("Cell partition mismatch for U+" + Integer.toHexString(cpA)
                            + "+U+" + Integer.toHexString(cpB) + " at " + w + "x" + h,
                            1, sink.hitCount[y][x]);
                    }
                }
            }

            // Strictly monotonic eighths (▁..█ and ▏..█)
            int prevArea = 0;
            for (int cp = 0x2581; cp <= 0x2588; cp++) {
                PixelGridSink sink = new PixelGridSink(w, h, 0);
                CustomGlyphRenderer.emitGlyph(sink, cp, 0, 0, w, h, 3, 0xFFFFFFFF, 0);
                int area = sink.countFilledPixels(0, 0, w, h);
                assertTrue("Lower eighths must grow monotonically", area > prevArea);
                prevArea = area;
            }
            assertEquals(w * h, prevArea);

            prevArea = 0;
            for (int cp = 0x258F; cp >= 0x2588; cp--) {
                PixelGridSink sink = new PixelGridSink(w, h, 0);
                CustomGlyphRenderer.emitGlyph(sink, cp, 0, 0, w, h, 3, 0xFFFFFFFF, 0);
                int area = sink.countFilledPixels(0, 0, w, h);
                assertTrue("Left eighths must grow monotonically", area > prevArea);
                prevArea = area;
            }
            assertEquals(w * h, prevArea);
        }
    }

    public void testBoxDrawingContinuityAndDoubleHollowCenter() {
        float fw = 19.2f;
        int ls = 43;
        int stroke = CustomGlyphRenderer.lightStrokePx(fw);
        int w = CustomGlyphRenderer.columnEdgePx(3, fw);
        int h = 3 * ls;

        // 3x3 double-line grid: ╔═╗ / ║╬║ / ╚═╝
        PixelGridSink sink = new PixelGridSink(w, h, 0xFF000000);
        String[] rows = new String[] { "╔═╗", "║╬║", "╚═╝" };
        for (int r = 0; r < 3; r++) {
            char[] chars = rows[r].toCharArray();
            CustomGlyphRenderer.emitRun(sink, chars, 0, 3, 0, fw, r * ls, (r + 1) * ls, 0xFFFFFFFF, 0xFF000000);
        }

        // Across horizontal seam x = columnEdgePx(1, fw) in top row, exactly 2*stroke pixels must match seamlessly
        int seamX = CustomGlyphRenderer.columnEdgePx(1, fw);
        int seamMatches = 0;
        for (int y = 0; y < ls; y++) {
            assertEquals("Horizontal double rail must align across column seam at y=" + y,
                sink.hitCount[y][seamX - 1] > 0, sink.hitCount[y][seamX] > 0);
            if (sink.hitCount[y][seamX] > 0) seamMatches++;
        }
        assertEquals(2 * stroke, seamMatches);

        // Center of ╬ (middle cell) must stay hollow so double-line channels cross cleanly
        int c1Left = CustomGlyphRenderer.columnEdgePx(1, fw);
        int c1Right = CustomGlyphRenderer.columnEdgePx(2, fw);
        int centerX = (c1Left + c1Right) / 2;
        int centerY = ls + ls / 2;
        assertEquals("Center of ╬ must remain hollow", 0, sink.hitCount[centerY][centerX]);
    }

    public void testAllBoxBrailleAndPowerlineGlyphsEmitCleanPrimitives() {
        for (int cp = 0x2500; cp <= 0x259F; cp++) {
            PixelGridSink sink = new PixelGridSink(19, 43, 0xFFFAF6EE);
            CustomGlyphRenderer.emitGlyph(sink, cp, 0, 0, 19, 43, 3, 0xFF2C2925, 0xFFFAF6EE);
            int totalPrims = sink.countFilledPixels(0, 0, 19, 43) + sink.arcCount + sink.lineCount;
            assertTrue("Expected visible output for U+" + Integer.toHexString(cp), totalPrims > 0);
        }

        for (int cp = 0x2800; cp <= 0x28FF; cp++) {
            PixelGridSink sink = new PixelGridSink(19, 43, 0);
            CustomGlyphRenderer.emitGlyph(sink, cp, 0, 0, 19, 43, 3, 0xFFFFFFFF, 0);
            assertEquals(Integer.bitCount(cp - 0x2800), sink.circleCount);
        }

        // Verify Powerline hard dividers anchor flush to cell left (U+E0B0) and cell right (U+E0B2)
        PixelGridSink plLeft = new PixelGridSink(38, 43, 0);
        CustomGlyphRenderer.emitGlyph(plLeft, 0xE0B0, 19, 0, 38, 43, 3, 0xFFFFFFFF, 0);
        assertEquals(1, plLeft.triangleCount);
        float[] triL = plLeft.triangles.get(0);
        assertEquals(19f, triL[0], 0.0f);
        assertEquals(38f, triL[2], 0.0f);
        assertEquals(19f, triL[4], 0.0f);

        PixelGridSink plRight = new PixelGridSink(38, 43, 0);
        CustomGlyphRenderer.emitGlyph(plRight, 0xE0B2, 19, 0, 38, 43, 3, 0xFFFFFFFF, 0);
        assertEquals(1, plRight.triangleCount);
        float[] triR = plRight.triangles.get(0);
        assertEquals(38f, triR[0], 0.0f);
        assertEquals(19f, triR[2], 0.0f);
        assertEquals(38f, triR[4], 0.0f);
    }
}
