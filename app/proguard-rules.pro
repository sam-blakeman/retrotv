# Keep Media3 / ExoPlayer / Jellyfin FFmpeg decoder JNI entrypoints
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-keep class io.github.anilbeesetti.nextlib.** { *; }
-keep class org.videolan.libvlc.** { *; }
-dontwarn androidx.media3.**
-dontwarn org.videolan.libvlc.**

# NewPipeExtractor / Rhino JS engine
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-dontwarn org.mozilla.javascript.**
-dontwarn org.schabi.newpipe.extractor.**
-dontwarn org.jsoup.**
-dontwarn java.beans.**
-dontwarn javax.script.**
-dontwarn jdk.dynalink.**
