# Names stay readable: users copy stack traces and exception class names from «Диагностика».
-dontobfuscate

# youtubedl-android has no consumer rules. It maps yt-dlp JSON with Jackson and unpacks its Python and FFmpeg
# archives with commons-compress, so keep the library as published.
-keep class com.yausername.** { *; }
-keepattributes Signature,*Annotation*,EnclosingMethod,InnerClasses

# Jackson finds serializers, creators and node types by reflection.
-keep class com.fasterxml.jackson.annotation.** { *; }
-keep class com.fasterxml.jackson.core.** { *; }
-keep class com.fasterxml.jackson.databind.** { *; }
-dontwarn com.fasterxml.jackson.databind.ext.**
-dontwarn java.beans.**

# commons-compress and commons-io reference optional codecs and desktop-only classes the app never loads.
-keep class org.apache.commons.compress.archivers.zip.** { *; }
-dontwarn org.apache.commons.compress.**
-dontwarn org.apache.commons.io.**
-dontwarn org.tukaani.xz.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.brotli.dec.**
-dontwarn org.objectweb.asm.**
-dontwarn org.osgi.**
