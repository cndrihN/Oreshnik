#!/usr/bin/env bash
set -euo pipefail

# Build the current official FFmpeg stable release as standalone Android/Bionic executables.
# No GPL/nonfree libraries are enabled, networking protocols are disabled, and only local
# media processing is supported. The same build is produced for both APK-supported ABIs.

FFMPEG_VERSION="9.1"
FFMPEG_SHA256="1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433"
FFMPEG_ARCHIVE="/tmp/ffmpeg-${FFMPEG_VERSION}.tar.xz"
FFMPEG_SOURCE="/tmp/oreshnik-ffmpeg-${FFMPEG_VERSION}"
NDK="${ANDROID_HOME}/ndk/30.0.16248370"
TOOLCHAIN="${NDK}/toolchains/llvm/prebuilt/linux-x86_64"
SYSROOT="${TOOLCHAIN}/sysroot"
API="26"

test -x "${TOOLCHAIN}/bin/llvm-ar"
test -d "${SYSROOT}/usr/include"

curl -fL --retry 6 --retry-all-errors --retry-delay 2 --connect-timeout 20 --max-time 600 \
  "https://ffmpeg.org/releases/ffmpeg-${FFMPEG_VERSION}.tar.xz" -o "${FFMPEG_ARCHIVE}"
echo "${FFMPEG_SHA256}  ${FFMPEG_ARCHIVE}" | sha256sum -c -

rm -rf "${FFMPEG_SOURCE}"
mkdir -p "${FFMPEG_SOURCE}"
tar -xJf "${FFMPEG_ARCHIVE}" -C "${FFMPEG_SOURCE}" --strip-components=1
test -s "${FFMPEG_SOURCE}/COPYING.LGPLv2.1"

for ABI in arm64-v8a x86_64; do
  case "${ABI}" in
    arm64-v8a)
      ARCH="aarch64"
      CPU="armv8-a"
      TRIPLE="aarch64-linux-android"
      EXPECTED_ELF="AArch64"
      ;;
    x86_64)
      ARCH="x86_64"
      CPU="x86-64"
      TRIPLE="x86_64-linux-android"
      EXPECTED_ELF="X86-64"
      ;;
    *)
      echo "Unsupported Android ABI: ${ABI}" >&2
      exit 1
      ;;
  esac

  BUILD_DIR="/tmp/oreshnik-ffmpeg-build-${ABI}"
  PREFIX="/tmp/oreshnik-ffmpeg-prefix-${ABI}"
  ASSET_ROOT="app/src/main/assets/runtimes/${ABI}/media"
  JNI_ROOT="app/src/main/jniLibs/${ABI}"
  mkdir -p "${ASSET_ROOT}/licenses" "${JNI_ROOT}"
  rm -rf "${BUILD_DIR}" "${PREFIX}"
  mkdir -p "${BUILD_DIR}" "${PREFIX}"

  echo "Configuring FFmpeg ${FFMPEG_VERSION} for ${ABI} (Android API ${API})"
  # This binary runs as a standalone Android child process, not inside the app's ART VM.
  # Keep decoding/encoding in FFmpeg's software codecs; Oreshnik's Java MediaCodec path
  # is already tried first and remains the hardware-accelerated path.
  (
    cd "${BUILD_DIR}"
    "${FFMPEG_SOURCE}/configure" \
      --prefix="${PREFIX}" \
      --target-os=android \
      --arch="${ARCH}" \
      --cpu="${CPU}" \
      --cc="${TOOLCHAIN}/bin/${TRIPLE}${API}-clang" \
      --cxx="${TOOLCHAIN}/bin/${TRIPLE}${API}-clang++" \
      --ar="${TOOLCHAIN}/bin/llvm-ar" \
      --nm="${TOOLCHAIN}/bin/llvm-nm" \
      --ranlib="${TOOLCHAIN}/bin/llvm-ranlib" \
      --strip="${TOOLCHAIN}/bin/llvm-strip" \
      --sysroot="${SYSROOT}" \
      --enable-cross-compile \
      --enable-static \
      --disable-shared \
      --enable-pic \
      --enable-small \
      --disable-debug \
      --disable-doc \
      --disable-autodetect \
      --disable-network \
      --disable-x86asm \
      --disable-ffplay \
      --enable-ffmpeg \
      --enable-ffprobe \
      --disable-gpl \
      --disable-version3 \
      --disable-nonfree \
      --extra-cflags="-O2 -fPIC -D__ANDROID_API__=${API}" \
      --extra-ldflags="-Wl,--gc-sections"
    make -j2
    make install
  )

  for TOOL in ffmpeg ffprobe; do
    BINARY="${PREFIX}/bin/${TOOL}"
    test -s "${BINARY}"
    "${TOOLCHAIN}/bin/llvm-strip" --strip-unneeded "${BINARY}" || true
    chmod 755 "${BINARY}"
    readelf -h "${BINARY}" | grep "${EXPECTED_ELF}" >/dev/null
    # APK native-library extraction gives the standalone PIE executable an executable
    # inode in nativeLibraryDir. filesDir may be mounted noexec on some Android builds.
    cp "${BINARY}" "${JNI_ROOT}/libexec_media_${TOOL}.so"
    chmod 755 "${JNI_ROOT}/libexec_media_${TOOL}.so"
    readelf -h "${JNI_ROOT}/libexec_media_${TOOL}.so" | grep "${EXPECTED_ELF}" >/dev/null
  done

  cp "${FFMPEG_SOURCE}/COPYING.LGPLv2.1" "${ASSET_ROOT}/licenses/COPYING.LGPLv2.1"
  cat > "${ASSET_ROOT}/manifest.txt" <<EOF
FFmpeg=${FFMPEG_VERSION}
FFprobe=${FFMPEG_VERSION}
ABI=${ABI}
ANDROID_API=${API}
LICENSE=LGPL-2.1-or-later (no GPL or nonfree components enabled)
SOURCE=https://ffmpeg.org/releases/ffmpeg-${FFMPEG_VERSION}.tar.xz
SOURCE_SHA256=${FFMPEG_SHA256}
NETWORK_PROTOCOLS=disabled (local files and pipes only)
SOFTWARE_CODECS=enabled
JNI=disabled
MEDIACODEC=disabled
EOF
  printf 'FFmpeg=${FFMPEG_VERSION} (LGPL-2.1-or-later; local media processing; software codecs; ABI=${ABI})\n' \
    >> "app/src/main/assets/runtimes/${ABI}/manifest.txt"
  echo "Verified FFmpeg/FFprobe for ${ABI}:"
  file "${JNI_ROOT}/libexec_media_ffmpeg.so" "${JNI_ROOT}/libexec_media_ffprobe.so"
  ls -lh "${JNI_ROOT}/libexec_media_ffmpeg.so" "${JNI_ROOT}/libexec_media_ffprobe.so"
done

mkdir -p app/src/main/assets/third-party/ffmpeg
cp "${FFMPEG_SOURCE}/COPYING.LGPLv2.1" app/src/main/assets/third-party/ffmpeg/COPYING.LGPLv2.1
cat > app/src/main/assets/third-party/ffmpeg/NOTICE.txt <<EOF
FFmpeg ${FFMPEG_VERSION}
Source: https://ffmpeg.org/releases/ffmpeg-${FFMPEG_VERSION}.tar.xz
SHA-256: ${FFMPEG_SHA256}
License: LGPL-2.1-or-later. This Oreshnik build does not enable GPL or nonfree components.
Build: Android NDK r30, API ${API}, arm64-v8a and x86_64.
Network protocols are disabled; the bundled binaries are intended for local media processing.
Android hardware MediaCodec is handled by Oreshnik's Java media pipeline; these child-process tools use FFmpeg software codecs.
The corresponding upstream source is available from the FFmpeg project at the source URL above.
EOF

rm -rf "${BUILD_DIR}" "${PREFIX}" "${FFMPEG_SOURCE}" "${FFMPEG_ARCHIVE}"
