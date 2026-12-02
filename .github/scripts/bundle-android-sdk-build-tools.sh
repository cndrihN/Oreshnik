#!/usr/bin/env bash
set -euo pipefail

ROOT="$PWD"
NDK="\${ANDROID_HOME:-/usr/local/lib/android/sdk}/ndk/27.0.12077973"
SOURCE_URL="https://github.com/amirghm/android-sdk-tools-arm64/releases/download/v0.1.0/native-tool-sources-v0.1.0.tar.gz"
SOURCE_SHA256="d6fa11f660142af1e9c6a46cd1383b28c6990f04e87b69a5f5b2b640baf1802a"
ARCHIVE="$RUNNER_TEMP/oreshnik-android-sdk-tool-sources.tar.gz"
WORK="$RUNNER_TEMP/oreshnik-android-sdk-tools"

for required in "$NDK/build/cmake/android.toolchain.cmake" /usr/bin/cmake /usr/bin/ninja /usr/bin/bison /usr/bin/flex; do
  test -e "$required" || { echo "::error::Required build dependency is missing: $required"; exit 1; }
done

mkdir -p "$WORK"
curl -fL --retry 4 --retry-all-errors --connect-timeout 20 --max-time 900 "$SOURCE_URL" -o "$ARCHIVE"
echo "$SOURCE_SHA256  $ARCHIVE" | sha256sum -c -
tar -xzf "$ARCHIVE" -C "$WORK"
SOURCE_ROOT="$(find "$WORK" -mindepth 1 -maxdepth 3 -type f -path '*/portable/CMakeLists.txt' -printf '%h\n' | sed 's#/portable$##' | head -n 1)"
test -n "$SOURCE_ROOT"
test -s "$SOURCE_ROOT/portable/generated/ndk_compat.h"

HOST_PROTO_BUILD="$RUNNER_TEMP/oreshnik-host-protoc"
PROTOBUF_DIR="$SOURCE_ROOT/src/protobuf"
test -s "$PROTOBUF_DIR/CMakeLists.txt"
cmake -S "$PROTOBUF_DIR/cmake" -B "$HOST_PROTO_BUILD" -G Ninja \
  -DCMAKE_BUILD_TYPE=Release \
  -Dprotobuf_BUILD_TESTS=OFF \
  -Dprotobuf_BUILD_LIBPROTOC=ON \
  -Dprotobuf_BUILD_PROTOC_BINARIES=ON \
  -Dprotobuf_INSTALL=OFF \
  -Dprotobuf_BUILD_SHARED_LIBS=OFF \
  -Dprotobuf_WITH_ZLIB=OFF
cmake --build "$HOST_PROTO_BUILD" --target protoc --parallel 2
HOST_PROTOC="$(find "$HOST_PROTO_BUILD" -type f -name protoc -perm /111 -print -quit)"
test -n "$HOST_PROTOC"
"$HOST_PROTOC" --version

PORTABLE_CMAKE="$SOURCE_ROOT/portable/CMakeLists.txt"
python3 - "$PORTABLE_CMAKE" "$HOST_PROTOC" <<'PY'
from pathlib import Path
import sys

path = Path(sys.argv[1])
host_protoc = sys.argv[2]
text = path.read_text()
old = "COMMAND $<TARGET_FILE:protoc> --proto_path="
new = f'COMMAND "{host_protoc}" --proto_path='
if text.count(old) != 1:
    raise SystemExit(f"Expected one host protoc command; found {text.count(old)}")
text = text.replace(old, new).replace("DEPENDS protoc \${PROTO}", "DEPENDS \${PROTO}")
old_target = "--target=aarch64-linux-android30"
new_target = "--target=\${ANDROID_LLVM_TRIPLE}\${ANDROID_PLATFORM_LEVEL}"
if text.count(old_target) < 2:
    raise SystemExit("Expected the upstream hard-coded Android target flags")
text = text.replace(old_target, new_target)
path.write_text(text)
PY

build_abi() {
  local abi="$1"
  local expected="$2"
  local build="$RUNNER_TEMP/oreshnik-sdk-tools-$abi"
  local output="$SOURCE_ROOT/build-$abi/bin"
  cmake -S "$SOURCE_ROOT/portable" -B "$build" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$abi" \
    -DANDROID_PLATFORM=android-30 \
    -DANDROID_STL=c++_static \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_CXX_STANDARD=23 \
    -DCMAKE_RUNTIME_OUTPUT_DIRECTORY="$output" \
    -DSDK_TOOLS_BUILD_DEXDUMP=OFF
  cmake --build "$build" --target aapt aapt2 aidl zipalign split-select --parallel 3
  mkdir -p "$ROOT/app/src/main/jniLibs/$abi"
  for tool in aapt aapt2 aidl zipalign split-select; do
    local source="$output/$tool"
    test -s "$source" || { echo "::error::NDK build did not produce $abi/$tool"; exit 1; }
    file "$source" | grep -q "ELF 64-bit LSB.*$expected" || {
      echo "::error::Wrong native architecture for $abi/$tool"
      file "$source"
      exit 1
    }
    readelf -h "$source" | grep -q "$expected"
    if readelf -d "$source" | grep -q 'libc++_shared.so'; then
      echo "::error::SDK tool $tool unexpectedly depends on libc++_shared.so."
      exit 1
    fi
    install -m 755 "$source" "$ROOT/app/src/main/jniLibs/$abi/libexec_android_\${tool}.so"
  done
  echo "Verified Android/Bionic $abi SDK tools:"
  ls -lh "$ROOT/app/src/main/jniLibs/$abi"/libexec_android_*.so
}

build_abi arm64-v8a AArch64
build_abi x86_64 X86-64

mkdir -p "$ROOT/app/src/main/assets/android-sdk-tools"
cat > "$ROOT/app/src/main/assets/android-sdk-tools/THIRD_PARTY_NOTICES.txt" <<'EOF'
Oreshnik Android SDK native tools
aapt, aapt2, aidl, zipalign and split-select are compiled from the AOSP android-17.0.0_r1 source snapshot prepared by amirghm/android-sdk-tools-arm64 v0.1.0.
Source project: https://github.com/amirghm/android-sdk-tools-arm64
Source archive SHA-256: d6fa11f660142af1e9c6a46cd1383b28c6990f04e87b69a5f5b2b640baf1802a
The native tools are rebuilt for Android/Bionic with the Android NDK and do not require Termux.
The source project's Apache-2.0 license and the upstream AOSP/third-party notices apply.
This bundle does not include Google's Android NDK compiler or CMake host executables.
EOF
printf 'source=aosp-android-17.0.0_r1\nabi=arm64-v8a,x86_64\napi=30\nruntime=Android-Bionic\nnative_tools=aapt,aapt2,aidl,zipalign,split-select\n' > "$ROOT/app/src/main/assets/android-sdk-tools/manifest.txt"
