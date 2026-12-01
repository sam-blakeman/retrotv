# Keep Media3 / ExoPlayer / Jellyfin FFmpeg decoder JNI entrypoints
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-keep class io.github.anilbeesetti.nextlib.** { *; }
-keep class org.videolan.libvlc.** { *; }
-dontwarn androidx.media3.**
-dontwarn org.videolan.libvlc.**
