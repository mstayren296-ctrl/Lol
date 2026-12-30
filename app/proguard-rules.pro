# ProGuard and R8 rules for APK Extractor & Editor

# Preserve source file and line numbers for stack traces
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# BouncyCastle (TLS/SSL certificate generation & MITM proxy inspection)
-dontwarn org.bouncycastle.**
-keep class org.bouncycastle.** { *; }
-dontwarn java.security.**

# OkHttp & Okio (API diagnostics, WebSocket monitoring & HTTP replay)
-dontwarn okhttp3.**
-dontwarn okio.**
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-keep class okio.** { *; }
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.jsse.**
-dontwarn org.openjsse.**

# AndroidX Biometric & Lifecycle
-dontwarn androidx.biometric.**
-keep class androidx.biometric.** { *; }
-dontwarn androidx.lifecycle.**
-keep class androidx.lifecycle.** { *; }

# Sora Code Editor
-dontwarn io.github.rosemoe.sora.**
-keep class io.github.rosemoe.sora.** { *; }

# Smali, Baksmali & dexlib2
-dontwarn com.android.tools.smali.**
-dontwarn org.jf.**
-keep class com.android.tools.smali.** { *; }
-keep class org.jf.** { *; }

# Android Apksig
-dontwarn com.android.apksig.**
-keep class com.android.apksig.** { *; }

# ARSCLib (Android resource table decoding/encoding)
-dontwarn com.reandroid.**
-keep class com.reandroid.** { *; }

# Decompiler: CFR & Dex2Jar
-dontwarn org.benf.cfr.**
-keep class org.benf.cfr.** { *; }
-dontwarn com.googlecode.dex2jar.**
-keep class com.googlecode.dex2jar.** { *; }
-dontwarn com.googlecode.d2j.**
-keep class com.googlecode.d2j.** { *; }

# Shizuku & Libsu
-dontwarn dev.rikka.shizuku.**
-keep class dev.rikka.shizuku.** { *; }
-dontwarn com.topjohnwu.superuser.**
-keep class com.topjohnwu.superuser.** { *; }

# Google ML Kit
-dontwarn com.google.mlkit.**
-keep class com.google.mlkit.** { *; }

# App Specific Classes (Proxies, models, stores, activities, and utilities)
-keep class com.example.** { *; }
-keepclassmembers class com.example.** { *; }

# General R8/Reflection suppressions
-dontwarn java.lang.invoke.**
-dontwarn sun.misc.**
-dontwarn javax.naming.**
