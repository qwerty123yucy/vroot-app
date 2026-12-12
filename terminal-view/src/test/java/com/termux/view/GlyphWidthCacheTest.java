package com.termux.view;

import junit.framework.TestCase;

public class GlyphWidthCacheTest extends TestCase {

    public void testMissingEntriesAreNaN() {
        GlyphWidthCache cache = new GlyphWidthCache();
        assertTrue(Float.isNaN(cache.get('A')));
        assertTrue(Float.isNaN(cache.get(0x4E2D)));
        assertTrue(Float.isNaN(cache.get(Character.MAX_CODE_POINT)));
    }

    public void testStoresWidthsAcrossPlanes() {
        GlyphWidthCache cache = new GlyphWidthCache();
        cache.put(0, 0f);
        cache.put('A', 7.5f);
        cache.put(0x4E2D, 15f);
        cache.put(0x1F600, 16.25f);
        cache.put(Character.MAX_CODE_POINT, 3f);

        assertEquals(0.0, cache.get(0), 0.0);
        assertEquals(7.5, cache.get('A'), 0.0);
        assertEquals(15.0, cache.get(0x4E2D), 0.0);
        assertEquals(16.25, cache.get(0x1F600), 0.0);
        assertEquals(3.0, cache.get(Character.MAX_CODE_POINT), 0.0);
    }

    public void testNeighboursInSamePageStayUncached() {
        GlyphWidthCache cache = new GlyphWidthCache();
        cache.put(0x4E2D, 15f);
        assertTrue(Float.isNaN(cache.get(0x4E2C)));
        assertTrue(Float.isNaN(cache.get(0x4E2E)));
    }

    public void testOverwriteReplacesWidth() {
        GlyphWidthCache cache = new GlyphWidthCache();
        cache.put(0x00E9, 7f);
        cache.put(0x00E9, 8f);
        assertEquals(8.0, cache.get(0x00E9), 0.0);
    }
}
