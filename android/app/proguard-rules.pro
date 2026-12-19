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
