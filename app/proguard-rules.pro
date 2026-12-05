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
# Eclipse JGit references several desktop-JDK-only facilities in optional code paths.
# Android does not provide ProcessHandle, JMX/ManagementFactory or GSSAPI. These features
# are not used by Oreshnik's local Git operations; suppress only those optional references.
-dontwarn java.lang.ProcessHandle
-dontwarn java.lang.management.**
-dontwarn javax.management.**
-dontwarn org.ietf.jgss.**

# Keep JGit's runtime-discovered transport/provider/configuration implementations.
-keep class org.eclipse.jgit.** { *; }

 
# MCP Kotlin SDK uses kotlinx.serialization-generated serializers and Ktor runtime adapters.
# Preserve SDK protocol models and serializer entry points in minified release builds.
-keep class io.modelcontextprotocol.kotlin.sdk.** { *; }
-keep class **$$serializer { *; }
-keepclassmembers class ** {
    *** Companion;
}
-keep class kotlinx.serialization.internal.** { *; }
-keep class kotlinx.serialization.json.** { *; }
-keep class io.ktor.client.** { *; }
-keep class io.ktor.http.** { *; }
-keep class io.ktor.utils.io.** { *; }
