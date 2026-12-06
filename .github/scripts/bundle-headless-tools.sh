#!/usr/bin/env bash
set -euo pipefail
ABI=arm64-v8a
ROOT="/tmp/oreshnik-security-tools"
BIN="$ROOT/bin"
REV="$ROOT/reverse"
PY="$ROOT/python"
LICENSES="$ROOT/licenses"
mkdir -p "$BIN" "$REV" "$PY" "$LICENSES"

verify_arm64() {
  local f="$1"
  test -s "$f"
  file "$f" | grep -q 'ELF 64-bit LSB.*ARM aarch64' || {
    echo "Not an Android ARM64 ELF: $f"
    file "$f"
    exit 1
  }
  chmod 755 "$f"
}

# Query GitHub Releases with the workflow token to avoid anonymous API rate limits.
github_api() {
  local url="$1"
  shift
  curl --fail --silent --show-error --location \
    --retry 5 --retry-all-errors --retry-delay 2 \
    --connect-timeout 20 --max-time 180 \
    -H "Accept: application/vnd.github+json" \
    -H "X-GitHub-Api-Version: 2022-11-28" \
    -H "User-Agent: AI-CN-Android-Builder" \
    -H "Authorization: Bearer ${GITHUB_TOKEN:?GITHUB_TOKEN is required for GitHub release lookup}" \
    "$url" "$@"
}

# Rizin publishes portable Android/AArch64 bundles.
github_api https://api.github.com/repos/rizinorg/rizin/releases/latest -o /tmp/rizin-release.json
RIZIN_ASSET="$(jq -c '.assets[] | select(.name | test("^rizin-v?[0-9].*-android-aarch64[.]tar[.]gz$"))' /tmp/rizin-release.json | head -n1)"
test -n "$RIZIN_ASSET"
RIZIN_URL="$(jq -r '.browser_download_url' <<< "$RIZIN_ASSET")"
RIZIN_DIGEST="$(jq -r '.digest // empty' <<< "$RIZIN_ASSET")"
curl -fL --retry 3 "$RIZIN_URL" -o /tmp/rizin-android.tar.gz
if [[ "$RIZIN_DIGEST" == sha256:* ]]; then
  echo "${RIZIN_DIGEST#sha256:}  /tmp/rizin-android.tar.gz" | sha256sum -c -
fi
mkdir -p /tmp/rizin-android
tar -xzf /tmp/rizin-android.tar.gz -C /tmp/rizin-android
RIZIN_EXEC="$(find /tmp/rizin-android -type f -path '*/bin/rizin' -perm /111 -print -quit)"
test -n "$RIZIN_EXEC"
RIZIN_HOME="$(dirname "$(dirname "$RIZIN_EXEC")")"
mkdir -p "$ROOT/rizin"
cp -a "$RIZIN_HOME/." "$ROOT/rizin/"
verify_arm64 "$ROOT/rizin/bin/rizin"
for tool in rz-bin rz-asm rz-hash rz-find rz-diff rz-sign rz-ax; do
  test -x "$ROOT/rizin/bin/$tool" || echo "Rizin optional helper missing: $tool"
done
curl -fsSL https://raw.githubusercontent.com/rizinorg/rizin/dev/COPYING -o "$LICENSES/RIZIN-COPYING"
printf 'Rizin Android/AArch64 portable release: %s\n' "$RIZIN_URL" > "$REV/RIZIN-SOURCE.txt"

# Frida server is a genuine Android/ARM64 build. Its checksum comes from the release API.
github_api https://api.github.com/repos/frida/frida/releases/latest -o /tmp/frida-release.json
FRIDA_ASSET="$(jq -c '.assets[] | select(.name | test("^frida-server-[0-9.]+-android-arm64[.]xz$"))' /tmp/frida-release.json | head -n1)"
test -n "$FRIDA_ASSET"
FRIDA_URL="$(jq -r '.browser_download_url' <<< "$FRIDA_ASSET")"
FRIDA_DIGEST="$(jq -r '.digest // empty' <<< "$FRIDA_ASSET")"
curl -fL --retry 3 "$FRIDA_URL" -o /tmp/frida-server.xz
if [[ "$FRIDA_DIGEST" == sha256:* ]]; then
  echo "${FRIDA_DIGEST#sha256:}  /tmp/frida-server.xz" | sha256sum -c -
fi
xz -dc /tmp/frida-server.xz > "$BIN/frida-server"
verify_arm64 "$BIN/frida-server"
printf 'Frida server: %s\n' "$FRIDA_URL" > "$REV/FRIDA-SOURCE.txt"
curl -fsSL https://raw.githubusercontent.com/frida/frida/17.28.1/COPYING -o "$LICENSES/FRIDA-COPYING" || true

# Smali and Baksmali are Java CLI tools; the app's bundled Android OpenJDK runs them headlessly.
SMALI_VERSION=3.0.10
curl -fL --retry 3 "https://github.com/baksmali/smali/releases/download/$SMALI_VERSION/smali-$SMALI_VERSION-fat-release.jar" -o "$REV/smali.jar"
curl -fL --retry 3 "https://github.com/baksmali/smali/releases/download/$SMALI_VERSION/baksmali-$SMALI_VERSION-fat-release.jar" -o "$REV/baksmali.jar"
echo "32fa0e88a6c397b3922201adf5f3e534fbaed5a663c71d0c558c3ddce0af844a  $REV/smali.jar" | sha256sum -c -
echo "37ae4a41a8886e15c20b8362fa4250f96bbdb55e1a608199ad8b5dff068b588f  $REV/baksmali.jar" | sha256sum -c -
curl -fsSL https://raw.githubusercontent.com/baksmali/smali/3.0.10/LICENSE -o "$LICENSES/SMALI-LICENSE"

# Go-native headless recon tools. CGO is disabled so the resulting binaries target Android/Bionic.
GO_VERSION=1.26.0
mkdir -p /tmp/oreshnik-go/bin
NDK_BIN="$ANDROID_HOME/ndk/30.0.16248370/toolchains/llvm/prebuilt/linux-x86_64/bin"
# Go refuses GOBIN for cross-compiled installs. Let go install place outputs under
# GOPATH/bin/android_arm64, then discover each executable explicitly below.
export GOPATH=/tmp/oreshnik-go GOOS=android GOARCH=arm64 CGO_ENABLED=1 CC="$NDK_BIN/aarch64-linux-android28-clang" CXX="$NDK_BIN/aarch64-linux-android28-clang++" GOTOOLCHAIN=auto
unset GOBIN
go install github.com/projectdiscovery/nuclei/v3/cmd/nuclei@v3.11.1
go install github.com/projectdiscovery/httpx/cmd/httpx@v1.12.0
go install github.com/projectdiscovery/subfinder/v2/cmd/subfinder@v2.16.0
go install github.com/OJ/gobuster/v3@v3.8.2
go install github.com/ffuf/ffuf/v2@v2.3.0
# The upstream Binsider TUI depends on desktop clipboard APIs (arboard), which
# are not available on Android/Bionic. Oreshnik exposes its headless Binsider
# adapter through Rizin; retain upstream source and do not ship a broken binary.
for tool in nuclei httpx subfinder gobuster ffuf; do
  TOOL_BIN="$(find "$GOPATH/bin" -type f -name "$tool" -perm /111 -print -quit)"
  test -n "$TOOL_BIN" || { echo "Go cross-build did not produce $tool"; find "$GOPATH/bin" -maxdepth 3 -type f -print; exit 1; }
  verify_arm64 "$TOOL_BIN"
  cp "$TOOL_BIN" "$BIN/$tool"
  "$ANDROID_HOME/ndk/30.0.16248370/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" --strip-unneeded "$BIN/$tool" || true
done
printf 'Nuclei=v3.11.1\nhttpx=v1.12.0\nSubfinder=v2.16.0\nGobuster=v3.8.2\nFFUF=v2.3.0\n' > "$REV/GO-TOOLS-VERSIONS.txt"

# Python-first headless tools are vendored as source. The embedded Chaquopy interpreter executes them.
git clone --depth 1 https://github.com/sqlmapproject/sqlmap.git /tmp/oreshnik-sqlmap
git clone --depth 1 https://github.com/maurosoria/dirsearch.git /tmp/oreshnik-dirsearch
git clone --depth 1 https://github.com/EnableSecurity/wafw00f.git /tmp/oreshnik-wafw00f
git clone --depth 1 https://github.com/commixproject/commix.git /tmp/oreshnik-commix
git clone --depth 1 https://github.com/s0md3v/XSStrike.git /tmp/oreshnik-xsstrike
for pair in "sqlmap:/tmp/oreshnik-sqlmap" "dirsearch:/tmp/oreshnik-dirsearch" "wafw00f:/tmp/oreshnik-wafw00f" "commix:/tmp/oreshnik-commix" "xsstrike:/tmp/oreshnik-xsstrike"; do
  name="${pair%%:*}"; src="${pair#*:}"
  mkdir -p "$PY/$name"
  rsync -a --delete --exclude='.git' --exclude='__pycache__' "$src/" "$PY/$name/"
done

# Pure-Python dependencies used by the vendored scanners and the pip CLI are installed into app-private Python paths.
python -m pip install --disable-pip-version-check --no-compile --target "$PY/site-packages" \
  'requests==2.32.5' 'urllib3==2.5.0' 'certifi==2025.11.12' 'charset-normalizer==3.4.4' \
  'idna==3.11' 'colorama==0.4.6' 'PyYAML==6.0.3' 'tldextract==5.3.0' 'filelock==3.20.0' \
  'requests-file==2.1.0' 'platformdirs==4.5.0' 'defusedxml==0.7.1' \
  'PySocks==1.7.1' 'Jinja2==3.1.6' 'beautifulsoup4==4.14.3' 'defusedcsv==3.0.0' \
  'requests-toolbelt==1.0.0' 'httpx==0.28.1' 'socksio==1.0.0' \
  'tld==0.13.1' 'fuzzywuzzy==0.18.0' 'anyio==4.11.0' 'httpcore==1.0.9' 'h11==0.16.0' \
  'sniffio==1.3.1' 'soupsieve==2.8' 'MarkupSafe==3.0.3' 'pip==25.3'
# The host runner downloads wheels for its own architecture; discard native host extensions.
# Chaquopy uses pure-Python fallbacks where available, never x86_64 .so modules on Android.
find "$PY/site-packages" -type f -name '*.so' -delete
cp /tmp/oreshnik-sqlmap/LICENSE "$LICENSES/SQLMAP-LICENSE" 2>/dev/null || true
cp /tmp/oreshnik-dirsearch/LICENSE "$LICENSES/DIRSEARCH-LICENSE" 2>/dev/null || true
cp /tmp/oreshnik-wafw00f/LICENSE "$LICENSES/WAFW00F-LICENSE" 2>/dev/null || true
cp /tmp/oreshnik-commix/LICENSE "$LICENSES/COMMIX-LICENSE" 2>/dev/null || true
cp /tmp/oreshnik-xsstrike/LICENSE "$LICENSES/XSSTRIKE-LICENSE" 2>/dev/null || true

# Pwndbg, WPScan and Nikto are included as source/bridge payloads only; their upstream
# Python/Ruby/Perl host runtimes are not Android/Bionic-compatible in this app yet.
git clone --depth 1 https://github.com/pwndbg/pwndbg.git /tmp/oreshnik-pwndbg
git clone --depth 1 https://github.com/wpscanteam/wpscan.git /tmp/oreshnik-wpscan
git clone --depth 1 https://github.com/sullo/nikto.git /tmp/oreshnik-nikto
mkdir -p "$REV/pwndbg-source" "$REV/wpscan-source" "$REV/nikto-source"
rsync -a --delete --exclude='.git' /tmp/oreshnik-pwndbg/ "$REV/pwndbg-source/"
rsync -a --delete --exclude='.git' /tmp/oreshnik-wpscan/ "$REV/wpscan-source/"
rsync -a --delete --exclude='.git' /tmp/oreshnik-nikto/ "$REV/nikto-source/"

# Binsider source is retained for reproducible native cross-build follow-up; do not label it executable.
git clone --depth 1 https://github.com/orhun/binsider.git /tmp/oreshnik-binsider
mkdir -p "$REV/binsider-source"
rsync -a --delete --exclude='.git' /tmp/oreshnik-binsider/ "$REV/binsider-source/"

cat > "$ROOT/manifest.txt" <<EOF
ABI=$ABI
Rizin=portable Android ARM64 release
FridaServer=Android ARM64 release
Smali=$SMALI_VERSION
Baksmali=$SMALI_VERSION
GoSecurityTools=nuclei,httpx,subfinder,gobuster,ffuf
PythonSecurityTools=sqlmap,dirsearch,wafw00f,commix,xsstrike
SourceOnlyTools=pwndbg,wpscan,nikto
EOF
printf '%s\n' 'Rizin, Frida server, Smali/Baksmali, Go scanners, and Python scanner source bundles.' 'All network assessment must be limited to assets you own or are explicitly authorized to test.' > "$LICENSES/SECURITY-TOOLS-NOTICE.txt"
mkdir -p "$GITHUB_WORKSPACE/app/src/main/assets"
(cd "$ROOT" && zip -qr "$GITHUB_WORKSPACE/app/src/main/assets/security-tools.zip" .)
test -s app/src/main/assets/security-tools.zip
unzip -t app/src/main/assets/security-tools.zip >/dev/null
ls -lh app/src/main/assets/security-tools.zip
