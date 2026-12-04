# Keep metadata used by Kotlin reflection and AndroidX components.
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*

# Android instantiates accessibility services from the manifest.
-keep class * extends android.accessibilityservice.AccessibilityService { *; }

# Preserve generic signatures for OkHttp / Java platform interop where applicable.
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.**

# JNI entry point registered by the embedded PHP runtime.
-keep class com.cndrih.oreshnik.tools.PhpRunner { *; }

# PDFBox (project context PDF import)
-dontwarn com.gemalto.jp2.**
-dontwarn com.tom_roush.pdfbox.**
-keep class com.tom_roush.pdfbox.** { *; }
# Eclipse JGit uses transport/provider and configuration classes discovered at runtime.
-keep class org.eclipse.jgit.** { *; }
