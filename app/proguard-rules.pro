# Preserve readable stack traces and every vroot-app class (activities, preference
# fragments, DocumentsProvider, JNI callbacks) while letting R8 strip unused
# third-party library bytecode (Guava, Material, Kotlin stdlib, etc.).
-dontobfuscate
-keep class com.termux.** { *; }

# Keep androidx.window classes used by termux-shared ViewUtils.
-keep class androidx.window.** { *; }
