package com.termux.app.terminal;

import com.termux.app.terminal.TerminalFontLoader.Backend;
import com.termux.app.terminal.TerminalFontLoader.ResolvedFonts;
import com.termux.app.terminal.TerminalFontLoader.WeightStyle;

import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class TerminalFontLoaderTest {

    private static final class FakeBackend implements Backend<String> {
        final Set<String> failingAssets = new HashSet<>();
        final Set<File> failingFiles = new HashSet<>();

        @Override
        public String loadFile(File file, WeightStyle style, List<String> fallbackAssets) {
            if (failingFiles.contains(file)) return null;
            return "file:" + file.getName() + ":" + style.weight + ":" + (style.italic ? "italic" : "upright")
                + ":" + fallbackAssets;
        }

        @Override
        public String loadAsset(String assetPath, WeightStyle style, List<String> fallbackAssets) {
            if (failingAssets.contains(assetPath)) return null;
            return "asset:" + assetPath + ":" + style.weight + ":" + (style.italic ? "italic" : "upright")
                + ":" + fallbackAssets;
        }

        @Override
        public String defaultMonospace() {
            return "system:monospace";
        }
    }

    @Test
    public void testFallbackOrderIsSymbolsNerdFontThenNotoSansSymbols2() {
        Assert.assertEquals(
            Arrays.asList(
                "fonts/SymbolsNerdFontMono-Regular.ttf",
                "fonts/NotoSansSymbols2-Regular.ttf"
            ),
            TerminalFontLoader.BUNDLED_FALLBACK_ASSETS
        );
        Assert.assertEquals("monospace", TerminalFontLoader.SYSTEM_FALLBACK_FAMILY);
    }

    @Test
    public void testBundledFourWeightsReceiveOrderedFallbacksAndMatchingStyles() {
        FakeBackend backend = new FakeBackend();
        ResolvedFonts<String> fonts = TerminalFontLoader.resolve(null, null, null, null, backend);

        String fb = TerminalFontLoader.BUNDLED_FALLBACK_ASSETS.toString();
        Assert.assertEquals("asset:fonts/JetBrainsMonoNL-Regular.ttf:400:upright:" + fb, fonts.regular);
        Assert.assertEquals("asset:fonts/JetBrainsMonoNL-Bold.ttf:700:upright:" + fb, fonts.bold);
        Assert.assertEquals("asset:fonts/JetBrainsMonoNL-Italic.ttf:400:italic:" + fb, fonts.italic);
        Assert.assertEquals("asset:fonts/JetBrainsMonoNL-BoldItalic.ttf:700:italic:" + fb, fonts.boldItalic);
    }

    @Test
    public void testCustomUserFontsTakePrecedenceAndStillAttachOrderedFallbacks() throws IOException {
        File dir = new File(System.getProperty("java.io.tmpdir"), "termux-font-loader-test-" + System.nanoTime());
        Assert.assertTrue(dir.mkdirs());
        File regular = new File(dir, "font.ttf");
        File bold = new File(dir, "font-bold.ttf");
        File missingItalic = new File(dir, "font-italic.ttf");
        try {
            writeNonEmpty(regular);
            writeNonEmpty(bold);

            FakeBackend backend = new FakeBackend();
            ResolvedFonts<String> fonts = TerminalFontLoader.resolve(regular, bold, missingItalic, null, backend);

            String fb = TerminalFontLoader.BUNDLED_FALLBACK_ASSETS.toString();
            Assert.assertEquals("file:font.ttf:400:upright:" + fb, fonts.regular);
            Assert.assertEquals("file:font-bold.ttf:700:upright:" + fb, fonts.bold);
            Assert.assertNull(fonts.italic);
            Assert.assertNull(fonts.boldItalic);
        } finally {
            regular.delete();
            bold.delete();
            dir.delete();
        }
    }

    @Test
    public void testCorruptCustomFontFallsBackToBundledFamily() throws IOException {
        File dir = new File(System.getProperty("java.io.tmpdir"), "termux-font-loader-corrupt-" + System.nanoTime());
        Assert.assertTrue(dir.mkdirs());
        File regular = new File(dir, "font.ttf");
        try {
            writeNonEmpty(regular);

            FakeBackend backend = new FakeBackend();
            backend.failingFiles.add(regular);
            ResolvedFonts<String> fonts = TerminalFontLoader.resolve(regular, null, null, null, backend);

            Assert.assertTrue(fonts.regular.startsWith("asset:fonts/JetBrainsMonoNL-Regular.ttf:400:upright:"));
            Assert.assertNotNull(fonts.bold);
            Assert.assertNotNull(fonts.italic);
            Assert.assertNotNull(fonts.boldItalic);
        } finally {
            regular.delete();
            dir.delete();
        }
    }

    @Test
    public void testMissingBundledAssetsFallsBackToSystemMonospace() {
        FakeBackend backend = new FakeBackend();
        backend.failingAssets.add(TerminalFontLoader.BUNDLED_REGULAR_ASSET);
        ResolvedFonts<String> fonts = TerminalFontLoader.resolve(null, null, null, null, backend);

        Assert.assertEquals("system:monospace", fonts.regular);
        Assert.assertNull(fonts.bold);
        Assert.assertNull(fonts.italic);
        Assert.assertNull(fonts.boldItalic);
    }

    private static void writeNonEmpty(File f) throws IOException {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(new byte[]{0, 1, 0, 0});
        }
    }
}
