# SafeShot R8 / ProGuard rules

# Preserve readable stack traces (mapping.txt generated for full deobfuscation)
-keepattributes SourceFile,LineNumberTable

# Keep JNI native methods across ONNX Runtime, ML Kit, and Android libraries
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# ONNX Runtime Android relies on JNI callbacks into Java classes/constructors/fields
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# Enums serialized by name to disk via JSONObject + Enum.valueOf() in CaptureSessionStore
-keep enum com.safeshot.app.model.CaptureSource { *; }
-keep enum com.safeshot.app.model.RedactionSource { *; }
