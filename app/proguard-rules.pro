# JNI: the native library finds these by name.
-keep class com.marvis.ai.core.security.NativeVault { native <methods>; }
-keep class com.marvis.ai.core.audio.NativeDsp { native <methods>; }
# Room / WorkManager generated classes are handled by their own consumer rules.
-keepattributes *Annotation*
# ML Kit / CameraX ship consumer rules.
