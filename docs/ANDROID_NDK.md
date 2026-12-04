# Oreshnik Android NDK / C++ toolchain

## Official toolchain

Oreshnik's native CI toolchain uses Android NDK r30 LTS, version `30.0.16248370`, with CMake and Clang from the official Android SDK package.

Supported artifact ABIs:
- `arm64-v8a` (Android ARM64 / AArch64)
- `x86_64` (Android x86_64)

The app Gradle configuration pins the same NDK version. Oreshnik's JNI native library uses C++20.

## What runs where

- Oreshnik's own C/C++ JNI library is built by Gradle/Android externalNativeBuild in CI with official Android NDK r30.
- GitHub Actions packages the Android/Bionic ARM64 Clang 21.1.8 frontend, LLD and LLVM binutils from signed Termux stable packages. Repository metadata is signature-verified using the pinned official Termux automatic-builds key and each downloaded package is checked against its signed SHA-256.
- The on-device compiler uses the official NDK r30 Android sysroot and Clang resource headers. The executable compiler is an Android/AArch64 Bionic ELF placed in APK native-library storage, not a Linux-host NDK executable.
- Chat and Workspace can call `clang`, `clang++`, `ld.lld`, and the bundled LLVM assembler, archive, object inspection and symbol tools with the target set to `aarch64-linux-android26` by default.
- Gradle `externalNativeBuild` / `ndk-build` integration remains on GitHub Actions/desktop CI. The Android Gradle plugin's Linux-host CMake/NDK integration executables are not bundled as Bionic tools.

## AI / chat guidance

The `workspace_command` tool exposes only compiler utilities that are present and verified on the device. It may use direct Clang commands to compile ARM64 Android C/C++ source in the selected project folder. For full Android Gradle projects that use `externalNativeBuild` or `ndk-build`, the assistant must use the CI build runner and verify its artifact rather than claiming the on-device command-line compiler provides the complete Linux-host Android NDK environment.

## Verify outputs

The CI workflow must install the pinned NDK, build each requested ABI, verify ELF architecture, and upload the resulting APK/tool artifacts. A source change or successful source ZIP alone is not proof that native compilation passed.
