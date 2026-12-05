-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

-keep class androidx.media3.ui.** { *; }
-keep class androidx.media3.effect.** { *; }
-keep class androidx.media3.transformer.** { *; }
-keep class androidx.media3.common.** { *; }
-keep class com.locstudio.clipai.** { *; }
-keep class com.google.mlkit.** { *; }

-dontwarn androidx.media3.**
-dontwarn okhttp3.**
-dontwarn okio.**
