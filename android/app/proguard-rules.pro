-keep class kar.tortube.EngineHost { *; }
-keep class kar.tortube.WebtorApp { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# libmpv calls back into these from native code.
-keep class dev.jdtech.mpv.** { *; }

# Keep search models & suppress optional Ktor/OkHttp/Jsoup warnings.
-keep class kar.tortube.search.domain.model.** { *; }
-keep class kar.tortube.mesh.** { *; }
-keep class com.awxkee.jxlcoder.** { *; }
-keep class com.github.awxkee.jxlcoder.** { *; }
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**
-keep class com.github.luben.zstd.** { *; }
-dontwarn com.github.luben.zstd.**
-dontwarn io.ktor.**
-dontwarn kotlinx.serialization.**
-dontwarn org.slf4j.**
