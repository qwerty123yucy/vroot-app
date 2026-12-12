package com.termux.view;

import java.util.Arrays;

/**
 * Advance widths by code point for one renderer's regular text paint. Pages of 256 code points
 * are allocated on first use, so a session touching ASCII and a few CJK blocks holds only a
 * handful of small arrays, and lookups stay constant time without boxing.
 */
final class GlyphWidthCache {

    private static final int PAGE_SHIFT = 8;
    private static final int PAGE_MASK = (1 << PAGE_SHIFT) - 1;

    private final float[][] mPages = new float[(Character.MAX_CODE_POINT >>> PAGE_SHIFT) + 1][];

    /** Returns the cached width of a valid code point, or {@link Float#NaN} if none is cached. */
    float get(int codePoint) {
        float[] page = mPages[codePoint >>> PAGE_SHIFT];
        return page == null ? Float.NaN : page[codePoint & PAGE_MASK];
    }

    void put(int codePoint, float width) {
        int pageIndex = codePoint >>> PAGE_SHIFT;
        float[] page = mPages[pageIndex];
        if (page == null) {
            page = new float[PAGE_MASK + 1];
            Arrays.fill(page, Float.NaN);
            mPages[pageIndex] = page;
        }
        page[codePoint & PAGE_MASK] = width;
    }
}
