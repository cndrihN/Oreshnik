# Oreshnik Android NDK / C++ toolchain

## Official toolchain

Oreshnik's native CI toolchain uses Android NDK r30 LTS, version `30.0.16248370`, with CMake and Clang from the official Android SDK package.

Supported artifact ABIs:
- `arm64-v8a` (Android ARM64 / AArch64)
- `x86_64` (Android x86_64)

The app Gradle configuration pins the same NDK version. Oreshnik's JNI native library uses C++20.

## What runs where

- Oreshnik's own C/C++ JNI library is built by Gradle/Android externalNativeBuild in CI.
- Android/Bionic utility binaries and reverse-engineering tools are cross-compiled in GitHub Actions with NDK r30, then verified for their ELF architecture before packaging.
- The NDK's Linux-host Clang, CMake and helper programs are build-host executables. They are not Android/Bionic executables and must not be copied into the APK or advertised as on-device compiler commands.
- Arbitrary user workspace projects that invoke `externalNativeBuild` or `ndk-build` use the desktop GitHub Actions builder. The in-app Java/Kotlin SDK builder remains separate.

## AI / chat guidance

The `workspace_build` and `workspace_command` tools report native build capability accurately. The assistant may edit C/C++ sources and CMake files in the workspace, then use the CI build runner to compile Android ARM64 or x86_64 artifacts. It must not claim that a local Android-host NDK compiler is installed when only CI cross-compilation is available.

## Verify outputs

The CI workflow must install the pinned NDK, build each requested ABI, verify ELF architecture, and upload the resulting APK/tool artifacts. A source change or successful source ZIP alone is not proof that native compilation passed.
