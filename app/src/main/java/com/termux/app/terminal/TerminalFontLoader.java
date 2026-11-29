package com.termux.app.terminal;

import android.content.res.AssetManager;
import android.graphics.Typeface;
import android.graphics.fonts.Font;
import android.graphics.fonts.FontFamily;
import android.graphics.fonts.FontStyle;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import com.termux.shared.logger.Logger;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Loads the terminal's 4-weight typeface set (user custom {@code ~/.termux/font*.ttf} if present,
 * otherwise the bundled JetBrains Mono NL family) and attaches an ordered native fallback chain
 * on Android 10+ (API 29+) so missing glyphs cascade cleanly:
 * <ol>
 *   <li>Primary font (user custom or bundled JetBrains Mono NL)</li>
 *   <li>Bundled {@code SymbolsNerdFontMono-Regular.ttf} (Nerd Font &amp; Powerline icons)</li>
 *   <li>Bundled {@code NotoSansSymbols2-Regular.ttf} (Unicode technical/UI/media symbols;
 *       {@code Emoji_Presentation=Yes} codepoints excluded so system color emoji remain intact)</li>
 *   <li>System {@code monospace} fallback (CJK, system symbols, color emoji)</li>
 * </ol>
 */
public final class TerminalFontLoader {

    private static final String LOG_TAG = "TerminalFontLoader";

    static final String BUNDLED_REGULAR_ASSET = "fonts/JetBrainsMonoNL-Regular.ttf";
    static final String BUNDLED_BOLD_ASSET = "fonts/JetBrainsMonoNL-Bold.ttf";
    static final String BUNDLED_ITALIC_ASSET = "fonts/JetBrainsMonoNL-Italic.ttf";
    static final String BUNDLED_BOLD_ITALIC_ASSET = "fonts/JetBrainsMonoNL-BoldItalic.ttf";

    static final List<String> BUNDLED_FALLBACK_ASSETS = Collections.unmodifiableList(Arrays.asList(
        "fonts/SymbolsNerdFontMono-Regular.ttf",
        "fonts/NotoSansSymbols2-Regular.ttf"
    ));

    static final String SYSTEM_FALLBACK_FAMILY = "monospace";

    public static final class FontSet {
        @NonNull public final Typeface regular;
        @Nullable public final Typeface bold;
        @Nullable public final Typeface italic;
        @Nullable public final Typeface boldItalic;

        public FontSet(@NonNull Typeface regular, @Nullable Typeface bold,
                       @Nullable Typeface italic, @Nullable Typeface boldItalic) {
            this.regular = regular;
            this.bold = bold;
            this.italic = italic;
            this.boldItalic = boldItalic;
        }
    }

    enum WeightStyle {
        REGULAR(400, false),
        BOLD(700, false),
        ITALIC(400, true),
        BOLD_ITALIC(700, true);

        final int weight;
        final boolean italic;

        WeightStyle(int weight, boolean italic) {
            this.weight = weight;
            this.italic = italic;
        }
    }

    interface Backend<T> {
        @Nullable T loadFile(@NonNull File file, @NonNull WeightStyle style, @NonNull List<String> fallbackAssets);
        @Nullable T loadAsset(@NonNull String assetPath, @NonNull WeightStyle style, @NonNull List<String> fallbackAssets);
        @NonNull T defaultMonospace();
    }

    static final class ResolvedFonts<T> {
        @NonNull final T regular;
        @Nullable final T bold;
        @Nullable final T italic;
        @Nullable final T boldItalic;

        ResolvedFonts(@NonNull T regular, @Nullable T bold, @Nullable T italic, @Nullable T boldItalic) {
            this.regular = regular;
            this.bold = bold;
            this.italic = italic;
            this.boldItalic = boldItalic;
        }
    }

    private TerminalFontLoader() {}

    @NonNull
    public static FontSet load(@Nullable AssetManager assets,
                               @Nullable File regularFile,
                               @Nullable File boldFile,
                               @Nullable File italicFile,
                               @Nullable File boldItalicFile) {
        ResolvedFonts<Typeface> resolved = resolve(
            regularFile, boldFile, italicFile, boldItalicFile, new AndroidBackend(assets));
        return new FontSet(resolved.regular, resolved.bold, resolved.italic, resolved.boldItalic);
    }

    @NonNull
    static <T> ResolvedFonts<T> resolve(@Nullable File regularFile,
                                        @Nullable File boldFile,
                                        @Nullable File italicFile,
                                        @Nullable File boldItalicFile,
                                        @NonNull Backend<T> backend) {
        if (isReadableFontFile(regularFile)) {
            T regular = backend.loadFile(regularFile, WeightStyle.REGULAR, BUNDLED_FALLBACK_ASSETS);
            if (regular != null) {
                T bold = loadOptionalFile(boldFile, WeightStyle.BOLD, backend);
                T italic = loadOptionalFile(italicFile, WeightStyle.ITALIC, backend);
                T boldItalic = loadOptionalFile(boldItalicFile, WeightStyle.BOLD_ITALIC, backend);
                return new ResolvedFonts<>(regular, bold, italic, boldItalic);
            }
        }

        T regular = backend.loadAsset(BUNDLED_REGULAR_ASSET, WeightStyle.REGULAR, BUNDLED_FALLBACK_ASSETS);
        if (regular != null) {
            T bold = backend.loadAsset(BUNDLED_BOLD_ASSET, WeightStyle.BOLD, BUNDLED_FALLBACK_ASSETS);
            T italic = backend.loadAsset(BUNDLED_ITALIC_ASSET, WeightStyle.ITALIC, BUNDLED_FALLBACK_ASSETS);
            T boldItalic = backend.loadAsset(BUNDLED_BOLD_ITALIC_ASSET, WeightStyle.BOLD_ITALIC, BUNDLED_FALLBACK_ASSETS);
            return new ResolvedFonts<>(regular, bold, italic, boldItalic);
        }

        return new ResolvedFonts<>(backend.defaultMonospace(), null, null, null);
    }

    @Nullable
    private static <T> T loadOptionalFile(@Nullable File fontFile, @NonNull WeightStyle style, @NonNull Backend<T> backend) {
        if (!isReadableFontFile(fontFile)) return null;
        return backend.loadFile(fontFile, style, BUNDLED_FALLBACK_ASSETS);
    }

    private static boolean isReadableFontFile(@Nullable File fontFile) {
        return fontFile != null && fontFile.exists() && fontFile.length() > 0;
    }

    private static final class AndroidBackend implements Backend<Typeface> {
        @Nullable private final AssetManager mAssets;

        AndroidBackend(@Nullable AssetManager assets) {
            mAssets = assets;
        }

        @Override
        @Nullable
        public Typeface loadFile(@NonNull File file, @NonNull WeightStyle style, @NonNull List<String> fallbackAssets) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Typeface withFallback = Api29Fallback.createFromFile(file, mAssets, style, fallbackAssets);
                if (withFallback != null) return withFallback;
            }
            try {
                return Typeface.createFromFile(file);
            } catch (Exception e) {
                Logger.logWarn(LOG_TAG, "Unable to load font file " + file.getAbsolutePath() + ": " + e.getMessage());
                return null;
            }
        }

        @Override
        @Nullable
        public Typeface loadAsset(@NonNull String assetPath, @NonNull WeightStyle style, @NonNull List<String> fallbackAssets) {
            if (mAssets == null) return null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Typeface withFallback = Api29Fallback.createFromAsset(mAssets, assetPath, style, fallbackAssets);
                if (withFallback != null) return withFallback;
            }
            try {
                return Typeface.createFromAsset(mAssets, assetPath);
            } catch (Exception e) {
                Logger.logVerbose(LOG_TAG, "Bundled asset font unavailable (" + assetPath + "): " + e.getMessage());
                return null;
            }
        }

        @Override
        @NonNull
        public Typeface defaultMonospace() {
            return Typeface.MONOSPACE;
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private static final class Api29Fallback {
        private static final Object sCacheLock = new Object();
        @Nullable private static List<String> sCachedFallbackPaths;
        @Nullable private static List<FontFamily> sCachedFallbackFamilies;

        @Nullable
        static Typeface createFromFile(@NonNull File file,
                                       @Nullable AssetManager assets,
                                       @NonNull WeightStyle style,
                                       @NonNull List<String> fallbackAssets) {
            try {
                Font primaryFont = new Font.Builder(file).build();
                return buildTypeface(primaryFont, assets, style, fallbackAssets);
            } catch (IOException | RuntimeException e) {
                Logger.logWarn(LOG_TAG, "CustomFallbackBuilder failed for file " + file.getAbsolutePath() + ": " + e.getMessage());
                return null;
            }
        }

        @Nullable
        static Typeface createFromAsset(@NonNull AssetManager assets,
                                        @NonNull String assetPath,
                                        @NonNull WeightStyle style,
                                        @NonNull List<String> fallbackAssets) {
            try {
                Font primaryFont = new Font.Builder(assets, assetPath).build();
                return buildTypeface(primaryFont, assets, style, fallbackAssets);
            } catch (IOException | RuntimeException e) {
                Logger.logVerbose(LOG_TAG, "CustomFallbackBuilder failed for asset " + assetPath + ": " + e.getMessage());
                return null;
            }
        }

        @NonNull
        private static Typeface buildTypeface(@NonNull Font primaryFont,
                                              @Nullable AssetManager assets,
                                              @NonNull WeightStyle style,
                                              @NonNull List<String> fallbackAssets) {
            FontFamily primaryFamily = new FontFamily.Builder(primaryFont).build();
            Typeface.CustomFallbackBuilder builder = new Typeface.CustomFallbackBuilder(primaryFamily);

            for (FontFamily fallbackFamily : getFallbackFamilies(assets, fallbackAssets)) {
                builder.addCustomFallback(fallbackFamily);
            }

            builder.setSystemFallback(SYSTEM_FALLBACK_FAMILY);
            builder.setStyle(new FontStyle(
                style.weight,
                style.italic ? FontStyle.FONT_SLANT_ITALIC : FontStyle.FONT_SLANT_UPRIGHT
            ));
            return builder.build();
        }

        @NonNull
        private static List<FontFamily> getFallbackFamilies(@Nullable AssetManager assets,
                                                            @NonNull List<String> fallbackAssets) {
            if (assets == null || fallbackAssets.isEmpty()) return Collections.emptyList();
            synchronized (sCacheLock) {
                if (sCachedFallbackFamilies != null && fallbackAssets.equals(sCachedFallbackPaths)) {
                    return sCachedFallbackFamilies;
                }
                List<FontFamily> families = new ArrayList<>(fallbackAssets.size());
                for (String assetPath : fallbackAssets) {
                    try {
                        Font font = new Font.Builder(assets, assetPath).build();
                        families.add(new FontFamily.Builder(font).build());
                    } catch (IOException | RuntimeException e) {
                        Logger.logWarn(LOG_TAG, "Bundled fallback font unavailable (" + assetPath + "): " + e.getMessage());
                    }
                }
                sCachedFallbackPaths = Collections.unmodifiableList(new ArrayList<>(fallbackAssets));
                sCachedFallbackFamilies = Collections.unmodifiableList(families);
                return sCachedFallbackFamilies;
            }
        }
    }
}
