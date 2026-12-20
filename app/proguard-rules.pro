# Keep metadata used for Java/Kotlin reflection and AndroidX components.
# The AndroidX instrumentation runner (a separate APK/classloader) resolves this class
# by its canonical binary name while creating the target application. R8 must not rename it.
-keep class kotlin.jvm.internal.Intrinsics { *; }

-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*

# The PHP runner exposes native methods called from the embedded PHP runtime.
-keep class com.cndrih.oreshnik.tools.PhpRunner { *; }

# Hev registers these native methods by the canonical class name from JNI_OnLoad.
-keep class hev.htproxy.TProxyService { *; }

# PDFBox Android uses reflective constructors for SecurityHandler implementations and classes
# in its document-interchange package. These are the library's published consumer rules.
-keep,allowobfuscation class * extends com.tom_roush.pdfbox.pdmodel.encryption.SecurityHandler {
    public <init>(...);
}
-keep,allowobfuscation class com.tom_roush.pdfbox.pdmodel.documentinterchange.** { *; }

# JGit optionally references desktop-JDK facilities which are not present on Android. Oreshnik
# uses the in-process HTTPS transport; its built-in transport protocols are registered directly.
-dontwarn java.lang.ProcessHandle
-dontwarn java.lang.management.**
-dontwarn javax.management.**
-dontwarn org.ietf.jgss.**

# Commons Compress has optional Zstandard adapters. Oreshnik's installer only accepts raw, ZIP and
# tar.gz assets, so Zstandard support is intentionally not packaged on Android.
-dontwarn com.github.luben.zstd.**

# Optional JPEG2000 decoder. PDFBox remains responsible for falling back when it is absent.
-dontwarn com.gemalto.jp2.**

# JGit locates translation bundles by canonical class name and fills public String fields reflectively.
-keep class org.eclipse.jgit.**Text { *; }
