# Android SDK and NDK in Ubuntu

Oreshnik has one Linux ARM64 execution environment for model-accessible development tools: Ubuntu 26.04 through PRoot on the Android device.

## On-device workspace toolchain

Open Settings → Ubuntu Linux runtime → Android SDK + Platform Tools + NDK to install or update the verified Linux/AArch64 SDK in the same persistent Ubuntu root filesystem:

- Android Platform 36
- Android Build Tools 36.0.0
- Android Platform Tools 37.0.1 (verified Linux/AArch64 stable package)
- Android Command-line Tools 22.0
- Android NDK r30 (30.0.16248370)
- Clang/Clang++, LLD and LLVM utilities from that NDK
- CMake 4.1.2 and Ninja 1.12.1

The SDK download is checksum-verified and extracted into /opt/android-sdk inside Ubuntu. It is a separate, on-demand install because the NDK/SDK adds several gigabytes; it is not duplicated in APK native libraries or in the base XAPK rootfs. PATH links expose adb, fastboot, sdkmanager, aapt, aapt2, aidl, zipalign, apksigner, d8, ndk-build, clang, clang++, llvm-*, cmake and ninja to workspace_command_run and workspace_command_pipeline. OpenJDK 21 and Gradle 9.9.4 run in that same Ubuntu environment.

The model can therefore build Android Gradle projects using assembleDebug, bundleDebug, lint, tests, and native C/C++ externalNativeBuild or ndk-build tasks on supported ARM64 devices, provided network access or Gradle caches are available. Android SDK installation/update is a separate Settings action and does not require rebuilding the APK.

Platform Tools 37.0.1 is currently the latest stable, checksum-verified Linux/AArch64 package in the SDK distribution used by Oreshnik. Android Developer release notes also list newer 37.0.3/37.0.4 revisions on the Canary track; Oreshnik does not silently replace its stable ARM64 tools with unverified Canary binaries. The downloaded stable SDK archive is version-pinned and verified before install.

## Building Oreshnik itself

The app's Gradle configuration does not pin or invoke an Android NDK/CMake toolchain. Oreshnik packages its already-built Android JNI libraries through jniLibs, and its active app build uses the CI host's Android SDK Platform 36 and Build Tools 36.0.0 to produce APKs. GitHub Actions uses JDK 17. Platform Tools may be present on the host for device/test jobs, but the Android NDK and CMake are no longer downloaded as separate app-build dependencies.

The on-device Ubuntu NDK is for workspace projects; it is not needed to compile the Oreshnik Android application itself.

## ABI and root boundaries

The on-device SDK archive is Linux/AArch64 and therefore requires an ARM64 Android device. It does not run on x86_64 Android. The base Ubuntu runtime currently targets ARM64.

PRoot presents a Linux userspace, not a new kernel or a privileged Android root shell. ADB, Fastboot, SDK/NDK compilers and build tools run as Ubuntu userspace commands. Android-only host integrations such as Frida server, VpnService, logcat and read-only process inspection remain on the Android side. Actual privileged Android access continues to require the separate, user-authorized su flow; PRoot UID 0 is not MagiskSU.

## Validation

The Android instrumentation smoke test prepares Ubuntu and checks the Linux toolchain, Java/Kotlin/Gradle, PHP/Composer, Node/npm, Go/Rust, SSH/SFTP/FTP/SMB, FFmpeg, persistent log output, APT package installation, Android Platform Tools, SDK Build Tools, NDK Clang and CMake. These runtime checks run on the Android 16 ARM64 test device; successful CI compilation alone is not represented as proof of on-device execution.