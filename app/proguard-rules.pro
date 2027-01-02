# SafeShot R8 / ProGuard rules

# Preserve stack trace info and Kotlin/generic metadata
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod

# Respect @Keep annotations
-keep,allowobfuscation @interface androidx.annotation.Keep
-keep @androidx.annotation.Keep class * { *; }
-keepclassmembers class * {
    @androidx.annotation.Keep *;
}

# Keep JNI native methods across ONNX Runtime, ML Kit, and Android libraries
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# ONNX Runtime Android relies on JNI callbacks into Java classes/constructors/fields
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# Enums serialized by name (Enum.valueOf) or storageKey in CaptureSessionStore / CaptureSettingsStore
-keep enum com.safeshot.app.model.CaptureSource { *; }
-keep enum com.safeshot.app.model.RedactionSource { *; }
-keep enum com.safeshot.app.animation.LumaVeilThemeMode { *; }
-keep enum com.safeshot.app.animation.RedactionExportStyle { *; }

# Keep custom View constructors used dynamically or via inflation
-keepclassmembers class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# Suppress harmless compile-only annotation warnings from ML Kit / Guava / AndroidX dependencies
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
-dontwarn org.checkerframework.**
-dontwarn org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement

# Shizuku & HiddenApiBypass reflection / Binder IPC
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep class org.lsposed.hiddenapibypass.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**
-dontwarn org.lsposed.hiddenapibypass.**
