# Keep JNA & Vosk native bindings intact for R8/ProGuard
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class org.vosk.** { *; }
-dontwarn java.awt.**
-dontwarn com.sun.jna.**
-dontwarn org.vosk.**

# Keep Kotlinx Serialization models across all app packages (models, VoskHypothesis, LLM DTOs)
-keepattributes *Annotation*, InnerClasses, Signature
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.vozagent.app.**$$serializer { *; }
-keepclassmembers class com.vozagent.app.** {
    *** Companion;
}
-keepclasseswithmembers class com.vozagent.app.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Keep MediaPipe LLM Inference JNI bindings intact for R8/ProGuard
-keep class com.google.mediapipe.tasks.genai.** { *; }
-keep class com.google.mediapipe.framework.** { *; }
-dontwarn com.google.mediapipe.**
