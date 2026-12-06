#!/usr/bin/env bash
set -euo pipefail

ROOT="$PWD"
NDK="${ANDROID_HOME:-/usr/local/lib/android/sdk}/ndk/30.0.16248370"
SOURCE_URL="https://github.com/amirghm/android-sdk-tools-arm64/releases/download/v0.1.0/native-tool-sources-v0.1.0.tar.gz"
SOURCE_SHA256="d6fa11f660142af1e9c6a46cd1383b28c6990f04e87b69a5f5b2b640baf1802a"
ARCHIVE="$RUNNER_TEMP/oreshnik-android-sdk-tool-sources.tar.gz"
WORK="$RUNNER_TEMP/oreshnik-android-sdk-tools"

for required in "$NDK/build/cmake/android.toolchain.cmake" /usr/bin/cmake /usr/bin/ninja /usr/bin/bison /usr/bin/flex; do
  test -e "$required" || { echo "::error::Required build dependency is missing: $required"; exit 1; }
done

mkdir -p "$WORK"
SOURCE_ROOT="$WORK/android-sdk-tools-arm64"
git clone --depth 1 --branch v0.1.0 https://github.com/amirghm/android-sdk-tools-arm64.git "$SOURCE_ROOT"
curl -fL --retry 4 --retry-all-errors --connect-timeout 20 --max-time 900 "$SOURCE_URL" -o "$ARCHIVE"
echo "$SOURCE_SHA256  $ARCHIVE" | sha256sum -c -
tar -xzf "$ARCHIVE" -C "$SOURCE_ROOT"
python3 "$SOURCE_ROOT/tools/prepare_sources.py"

# Current NDK Clang rejects reinterpret_cast inside C++ constexpr functions.
# Preserve constexpr evaluation by converting each byte directly from char.
# Some published source bundles omit this generated-tree header even though the
# pinned AOSP revision requires it. Restore it from the exact immutable AOSP commit.
LOCALE_HEADER="$SOURCE_ROOT/src/base/libs/androidfw/include/androidfw/LocaleDataLookup.h"
if [[ ! -s "$LOCALE_HEADER" ]]; then
  echo "::notice::Restoring LocaleDataLookup.h from pinned AOSP source commit"
  mkdir -p "$(dirname "$LOCALE_HEADER")"
  curl -fL --retry 4 --retry-all-errors --connect-timeout 20 --max-time 120 \
    "https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/94b4c163b7dfe5ce3607f7bb8456f9573f7de57d/libs/androidfw/include/androidfw/LocaleDataLookup.h" \
    -o "$LOCALE_HEADER"
fi
test -s "$LOCALE_HEADER" || { echo "::error::Pinned AOSP LocaleDataLookup.h is missing"; exit 1; }
python3 - "$LOCALE_HEADER" <<'PY'
from pathlib import Path
import sys

path = Path(sys.argv[1])
source = path.read_text()
replacements = {
    "const unsigned char* lang = reinterpret_cast<const unsigned char*>(language);": "",
    "const unsigned char* reg = reinterpret_cast<const unsigned char*>(region);": "",
    "const unsigned char* s = reinterpret_cast<const unsigned char*>(script);": "",
    "lang[0]": "static_cast<unsigned char>(language[0])",
    "lang[1]": "static_cast<unsigned char>(language[1])",
    "reg[0]": "static_cast<unsigned char>(region[0])",
    "reg[1]": "static_cast<unsigned char>(region[1])",
    "s[0]": "static_cast<unsigned char>(script[0])",
    "s[1]": "static_cast<unsigned char>(script[1])",
    "s[2]": "static_cast<unsigned char>(script[2])",
    "s[3]": "static_cast<unsigned char>(script[3])",
}
for old, new in replacements.items():
    if old in source:
        source = source.replace(old, new)
if "reinterpret_cast<const unsigned char*>(language)" in source or "reinterpret_cast<const unsigned char*>(region)" in source:
    raise SystemExit("LocaleDataLookup constexpr locale conversion was not patched")
if "reinterpret_cast<const unsigned char*>(script)" in source or any(token in source for token in ("lang[", "reg[", "s[")):
    raise SystemExit("LocaleDataLookup still contains unconverted locale byte references")
path.write_text(source)
PY
NDK_COMPAT_HEADER="$SOURCE_ROOT/portable/generated/ndk_compat.h"
if [[ ! -s "$NDK_COMPAT_HEADER" ]]; then
  echo "::notice::Restoring pinned Android NDK compatibility header from upstream source snapshot"
  mkdir -p "$(dirname "$NDK_COMPAT_HEADER")"
  curl -fL --retry 4 --retry-all-errors --connect-timeout 20 --max-time 120 \
    "https://raw.githubusercontent.com/amirghm/android-sdk-tools-arm64/62f108e67bffa0fe42482623a33e879fd626d28c/portable/generated/ndk_compat.h" \
    -o "$NDK_COMPAT_HEADER"
fi
test -s "$NDK_COMPAT_HEADER" || {
  echo "::error::Pinned Android NDK compatibility header is missing"
  exit 1
}

# The upstream portable recipe normally expects host helpers beneath host-tools/.
# Use the CI Ubuntu host tools only for build-time code generation, never inside the APK.
mkdir -p "$SOURCE_ROOT/host-tools/usr/bin"
ln -sf "$(command -v bison)" "$SOURCE_ROOT/host-tools/usr/bin/bison"
ln -sf "$(command -v flex)" "$SOURCE_ROOT/host-tools/usr/bin/flex"
ln -sf "$(command -v m4)" "$SOURCE_ROOT/host-tools/usr/bin/m4"
export M4="$SOURCE_ROOT/host-tools/usr/bin/m4"
export BISON_PKGDATADIR="/usr/share/bison"

# Build protoc from the exact protobuf sources in this pinned AOSP bundle.
# The runner's system protoc can be newer than these headers and generate incompatible .pb.h files.
HOST_PROTO_BUILD="$RUNNER_TEMP/oreshnik-host-protoc"
PROTOBUF_DIR="$SOURCE_ROOT/src/protobuf"
PROTOBUF_CMAKE="$PROTOBUF_DIR/CMakeLists.txt"
if [[ ! -s "$PROTOBUF_CMAKE" ]]; then
  echo "::error::Pinned protobuf CMake project is missing: $PROTOBUF_CMAKE"
  echo "Protobuf source root contents:"
  find "$PROTOBUF_DIR" -maxdepth 2 -type f -name 'CMakeLists.txt' -print | head -n 40 || true
  echo "Protobuf source root directories:"
  find "$PROTOBUF_DIR" -maxdepth 1 -mindepth 1 -type d -print | sort | head -n 40 || true
  exit 1
fi
echo "Verified pinned protobuf CMake project: $PROTOBUF_CMAKE"
cmake -S "$PROTOBUF_DIR" -B "$HOST_PROTO_BUILD" -G Ninja \
  -DCMAKE_BUILD_TYPE=Release \
  -Dprotobuf_BUILD_TESTS=OFF \
  -Dprotobuf_BUILD_LIBPROTOC=ON \
  -Dprotobuf_BUILD_PROTOC_BINARIES=ON \
  -Dprotobuf_INSTALL=OFF \
  -Dprotobuf_BUILD_SHARED_LIBS=OFF \
  -Dprotobuf_WITH_ZLIB=OFF
cmake --build "$HOST_PROTO_BUILD" --target protoc --parallel 2
# Protobuf 33.5 creates a versioned regular executable (protoc-33.5.0)
# and a "protoc" symlink. Prefer the symlink, then fall back to the real binary.
HOST_PROTOC="$HOST_PROTO_BUILD/protoc"
if [[ ! -x "$HOST_PROTOC" ]]; then
  HOST_PROTOC="$(find "$HOST_PROTO_BUILD" -type f -name 'protoc-*' -perm /111 -print -quit)"
fi
if [[ -z "$HOST_PROTOC" || ! -x "$HOST_PROTOC" ]]; then
  echo "::error::Pinned protobuf build completed but did not expose an executable protoc."
  find "$HOST_PROTO_BUILD" -maxdepth 4 \( -type f -o -type l \) -name 'protoc*' -ls || true
  exit 1
fi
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
text = text.replace(old, new).replace("DEPENDS protoc ${PROTO}", "DEPENDS ${PROTO}")
# Protobuf's utf8_range header is a vendored source include in this snapshot.
utf8_include = "include_directories(${CMAKE_CURRENT_SOURCE_DIR}/generated ${SRC}/libbase/include"
if text.count(utf8_include) != 1:
    raise SystemExit("Expected the portable global include directory declaration")
text = text.replace(utf8_include,
    "include_directories(${SRC}/protobuf/third_party/utf8_range ${CMAKE_CURRENT_SOURCE_DIR}/generated ${SRC}/libbase/include")
# The standalone source tarball omits the legacy Dalvik hprof-conv and etc1tool trees
# and does not include a full sqlite3 source tree. They are not required by Oreshnik's
# Android project build flow, so remove those optional CMake subprojects and targets.
optional_includes = """include(${ROOT}/platform-tools/hprof-conv.cmake)
include(${ROOT}/platform-tools/etc1tool.cmake)
include(${ROOT}/platform-tools/sqlite3.cmake)
"""
if text.count(optional_includes) != 1:
    raise SystemExit("Expected the optional hprof-conv/etc1tool/sqlite3 includes")
text = text.replace(optional_includes, "")
old_foreach = "foreach(tool protoc aapt2 zipalign aidl aapt split-select hprof-conv etc1tool sqlite3)"
new_foreach = "foreach(tool protoc aapt2 zipalign aidl aapt split-select)"
if text.count(old_foreach) != 1:
    raise SystemExit("Expected the optional platform-tool target list")
text = text.replace(old_foreach, new_foreach)
old_aidl_version = "target_compile_definitions(aidl PRIVATE PLATFORM_SDK_VERSION=37)"
new_aidl_version = "target_compile_definitions(aidl PRIVATE PLATFORM_SDK_VERSION=36)"
if text.count(old_aidl_version) != 1:
    raise SystemExit("Expected exactly one AIDL platform SDK version declaration")
text = text.replace(old_aidl_version, new_aidl_version)
abi_definition = """if(ANDROID_ABI STREQUAL "arm64-v8a")
  set(ORESHNIK_ANDROID_TRIPLE "aarch64-linux-android")
elseif(ANDROID_ABI STREQUAL "x86_64")
  set(ORESHNIK_ANDROID_TRIPLE "x86_64-linux-android")
else()
  message(FATAL_ERROR "Unsupported Oreshnik SDK tool ABI: ${ANDROID_ABI}")
endif()"""
old_flags = "add_compile_options(--target=aarch64-linux-android30 -U__ANDROID__ -Wno-deprecated-declarations)"
new_flags = abi_definition + "\nadd_compile_options(--target=${ORESHNIK_ANDROID_TRIPLE}30 -U__ANDROID__ -Wno-deprecated-declarations)"
if text.count(old_flags) != 1:
    raise SystemExit("Expected the upstream hard-coded Android compile flags")
text = text.replace(old_flags, new_flags)
old_link = "target_link_options(${tool} PRIVATE --target=aarch64-linux-android30)"
new_link = "target_link_options(${tool} PRIVATE --target=${ORESHNIK_ANDROID_TRIPLE}30)"
if text.count(old_link) != 1:
    raise SystemExit("Expected the upstream hard-coded Android link flags")
text = text.replace(old_link, new_link)
path.write_text(text)
PY

build_abi() {
  local abi="$1"
  local expected="$2"
  local build="$RUNNER_TEMP/oreshnik-sdk-tools-$abi"
  local output="$build/bin"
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
    readelf -h "$source" | grep -q "Machine:.*$expected" || {
      echo "::error::Wrong ELF machine for $abi/$tool"
      readelf -h "$source"
      exit 1
    }
    if readelf -d "$source" | grep -q 'libc++_shared.so'; then
      echo "::error::SDK tool $tool unexpectedly depends on libc++_shared.so."
      exit 1
    fi
    install -m 755 "$source" "$ROOT/app/src/main/jniLibs/$abi/libexec_android_${tool}.so"
  done

  local clang
  case "$abi" in
    arm64-v8a) clang="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android30-clang" ;;
    x86_64) clang="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/x86_64-linux-android30-clang" ;;
    *) echo "::error::Unsupported javac launcher ABI: $abi"; exit 1 ;;
  esac
  local javac_launcher="$ROOT/app/src/main/jniLibs/$abi/libexec_android_javac.so"
  "$clang" -std=c11 -O2 -fPIE -pie -Wl,--build-id=none \
    "$ROOT/app/src/main/cpp/android-javac-launcher.c" -o "$javac_launcher"
  chmod 755 "$javac_launcher"
  readelf -h "$javac_launcher" | grep -q "Machine:.*$expected" || {
    echo "::error::Wrong ELF machine for $abi javac launcher"
    readelf -h "$javac_launcher"
    exit 1
  }
  echo "Verified Android/Bionic $abi SDK tools:"
  ls -lh "$ROOT/app/src/main/jniLibs/$abi"/libexec_android_*.so
}

build_abi arm64-v8a AArch64
build_abi x86_64 X86-64

mkdir -p "$ROOT/app/src/main/assets/android-sdk-tools"
ECJ_VERSION=3.46.100
ECJ_JAR="$ROOT/app/src/main/assets/android-sdk-tools/ecj.jar"
ECJ_SHA256=74c93172475fee0cd4e6eefb44233516dd40525642da35d009146d97ea598229
ECJ_PATHS=(
  "https://maven-central.storage-download.googleapis.com/maven2/org/eclipse/jdt/ecj/$ECJ_VERSION/ecj-$ECJ_VERSION.jar"
  "https://repo.maven.apache.org/maven2/org/eclipse/jdt/ecj/$ECJ_VERSION/ecj-$ECJ_VERSION.jar"
  "https://repo1.maven.org/maven2/org/eclipse/jdt/ecj/$ECJ_VERSION/ecj-$ECJ_VERSION.jar"
)
ECJ_FETCHED=0
for ECJ_URL in "${ECJ_PATHS[@]}"; do
  echo "Downloading ECJ $ECJ_VERSION from $ECJ_URL"
  rm -f "$ECJ_JAR"
  if curl -fL --retry 2 --retry-all-errors --retry-delay 2 --connect-timeout 20 --max-time 180 "$ECJ_URL" -o "$ECJ_JAR"; then
    if echo "$ECJ_SHA256  $ECJ_JAR" | sha256sum -c -; then
      ECJ_FETCHED=1
      break
    fi
    echo "::warning::ECJ checksum mismatch from $ECJ_URL; trying the next mirror"
  else
    echo "::warning::ECJ download failed from $ECJ_URL; trying the next mirror"
  fi
done
if [ "$ECJ_FETCHED" -ne 1 ]; then
  echo "::error::Could not download a checksum-verified ECJ $ECJ_VERSION archive from any configured Maven mirror."
  exit 1
fi
curl -fL --retry 3 "https://www.eclipse.org/legal/epl-2.0/" -o "$ROOT/app/src/main/assets/android-sdk-tools/EPL-2.0.txt"
cat > "$ROOT/app/src/main/assets/android-sdk-tools/THIRD_PARTY_NOTICES.txt" <<'EOF'
Oreshnik Android SDK native tools
aapt, aapt2, aidl, zipalign and split-select are compiled from the AOSP android-17.0.0_r1 source snapshot prepared by amirghm/android-sdk-tools-arm64 v0.1.0.
Source project: https://github.com/amirghm/android-sdk-tools-arm64
Source archive SHA-256: d6fa11f660142af1e9c6a46cd1383b28c6990f04e87b69a5f5b2b640baf1802a
The native tools are rebuilt for Android/Bionic with the Android NDK and do not require Termux.
Eclipse Compiler for Java (ECJ) 3.46.100 is bundled as ecj.jar (SHA-256: 74c93172475fee0cd4e6eefb44233516dd40525642da35d009146d97ea598229) under the Eclipse Public License 2.0.
The source project's Apache-2.0 license, the upstream AOSP/third-party notices and EPL-2.0 apply.
This bundle does not include Google's Android NDK compiler or CMake host executables.
EOF
printf 'source=aosp-android-17.0.0_r1\nabi=arm64-v8a,x86_64\napi=30\nruntime=Android-Bionic\nnative_tools=aapt,aapt2,aidl,zipalign,split-select,javac\necj=3.46.100\necj_sha256=74c93172475fee0cd4e6eefb44233516dd40525642da35d009146d97ea598229\n' > "$ROOT/app/src/main/assets/android-sdk-tools/manifest.txt"
