plugins { id("com.android.application"); id("org.jetbrains.kotlin.android"); id("com.google.devtools.ksp") }
android {
    namespace = "com.cndrih.oreshnik"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.cndrih.oreshnik"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "0.1.2"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    buildTypes {
        debug {
            // Keep debug builds easy to inspect while iterating.
            isMinifyEnabled = false
            isShrinkResources = false
        }
        release {
            // Ship the full class/resource set in the release APK packaged inside the XAPK.
            // R8 shrinking/obfuscation removes or renames JNI, reflection and serialization
            // entry points and makes the shipped APK differ from the APK exercised by
            // instrumentation tests. proguard-rules.pro is retained for easy re-enablement.
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }


ksp { arg("room.schemaLocation", "$projectDir/schemas") }

dependencies {
    // Embedded Java X11 server for the native Ubuntu desktop surface.
    implementation(project(":xserver"))
    // Keep Kotlin runtime in the target APK itself; instrumentation dependencies live in a separate APK/classloader.
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.4.21")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation("androidx.core:core-ktx:1.17.0")
    // Native vector animation for the Oreshnik brand mark across splash, chat and About.
    implementation("com.airbnb.android:lottie:6.7.1")
    implementation("androidx.browser:browser:1.8.0")
    // ProfileStore provides isolated cookies, storage and cache for private in-chat browsing.
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("androidx.room:room-runtime:2.8.3")
    implementation("androidx.room:room-ktx:2.8.3")
    ksp("androidx.room:room-compiler:2.8.3")
    kspAndroidTest("androidx.room:room-compiler:2.8.3")
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("com.google.android.material:material:1.13.0")
    implementation("com.google.android.gms:play-services-auth:22.0.0")
    // Bundled, on-device Latin text recognition for scanned/image-only PDF attachments.
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:5.1.0")
    // Keep okhttp-sse aligned with OkHttp 5 to avoid mixed-generation internals during R8.
    implementation("com.squareup.okhttp3:okhttp-sse:5.1.0")
    // Official MCP Kotlin SDK; compatible with Oreshnik Kotlin 2.4.21 / coroutines 1.10.2.
    implementation("io.modelcontextprotocol:kotlin-sdk-client:0.10.0")
    implementation("io.ktor:ktor-client-okhttp:3.2.3")
    implementation("org.apache.commons:commons-compress:1.28.0")
    // Pure-Java Git engine exposed through Project Tools as the git command.
    implementation("org.eclipse.jgit:org.eclipse.jgit:7.8.1.202611041320-r")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    // Keep AndroidJUnitRunner's androidx.tracing.Trace API aligned with its 1.2.0 runtime.
    // The debug target must retain it; R8 removes it from the minified release target.
    androidTestImplementation("androidx.tracing:tracing:1.2.0")
    // The release APK is R8-shrunk; keep Kotlin runtime classes in the instrumentation APK itself.
    androidTestImplementation("org.jetbrains.kotlin:kotlin-stdlib:2.4.21")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260719")
}


// Build both variants and expose the generated APKs at the repository root.
// The CI workflow uploads these root-level files as the downloadable build artifacts.
tasks.register("copyApksToProjectRoot") {
    group = "build"
    description = "Assemble debug/release APKs and copy them to the repository root."
    dependsOn("assembleDebug", "assembleRelease")
    doLast {
        copy {
            from(layout.buildDirectory.file("outputs/apk/debug/app-debug.apk"))
            into(rootProject.layout.projectDirectory)
            rename { "Oreshnik-debug.apk" }
        }
        copy {
            from(layout.buildDirectory.file("outputs/apk/release/app-release-unsigned.apk"))
            into(rootProject.layout.projectDirectory)
            rename { "Oreshnik-release-unsigned.apk" }
        }
    }
}
