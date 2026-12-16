#!/usr/bin/env bash
set -euo pipefail

# Frida is retained as an Android-specific root-enabled service. General-purpose
# reverse-engineering and scanning tools are provided by the Ubuntu ARM64 OBB.
ABI=arm64-v8a
ROOT=/tmp/oreshnik-frida-runtime
mkdir -p "$ROOT/bin" "$ROOT/licenses"

github_api() {
  curl --fail --silent --show-error --location --retry 5 --retry-all-errors \
    --retry-delay 2 --connect-timeout 20 --max-time 180 \
    -H "Accept: application/vnd.github+json" \
    -H "X-GitHub-Api-Version: 2022-11-28" \
    -H "User-Agent: Oreshnik-Android-Builder" \
    -H "Authorization: Bearer ${GITHUB_TOKEN:?GITHUB_TOKEN is required}" "$1"
}

github_api https://api.github.com/repos/frida/frida/releases/latest > "$RUNNER_TEMP/frida-release.json"
ASSET="$(jq -c '.assets[] | select(.name | test("^frida-server-[0-9.]+-android-arm64[.]xz$"))' "$RUNNER_TEMP/frida-release.json" | head -n1)"
test -n "$ASSET"
URL="$(jq -r '.browser_download_url' <<< "$ASSET")"
DIGEST="$(jq -r '.digest // empty' <<< "$ASSET")"
test -n "$URL" && test -n "$DIGEST"
case "$DIGEST" in sha256:*) ;; *) echo "::error::Frida release did not publish a SHA-256 asset digest."; exit 1 ;; esac

curl -fL --retry 4 --retry-all-errors "$URL" -o "$RUNNER_TEMP/frida-server.xz"
echo "${DIGEST#sha256:}  $RUNNER_TEMP/frida-server.xz" | sha256sum -c -
xz -dc "$RUNNER_TEMP/frida-server.xz" > "$ROOT/bin/frida-server"
chmod 755 "$ROOT/bin/frida-server"
file "$ROOT/bin/frida-server" | tee "$ROOT/manifest.txt"
grep -q 'ELF 64-bit LSB.*ARM aarch64' "$ROOT/manifest.txt"
readelf -h "$ROOT/bin/frida-server" | grep -q 'AArch64'
printf 'FridaServerURL=%s\nFridaServerSHA256=%s\nABI=%s\n' "$URL" "${DIGEST#sha256:}" "$ABI" >> "$ROOT/manifest.txt"
curl -fsSL https://raw.githubusercontent.com/frida/frida/17.28.1/COPYING -o "$ROOT/licenses/FRIDA-COPYING" || true
printf '%s\n' 'Android ARM64 Frida server. Launch requires explicit user authorization and enabled Android root access.' > "$ROOT/README.txt"

mkdir -p app/src/main/assets
rm -f app/src/main/assets/frida-server.zip
(cd "$ROOT" && zip -qr "$GITHUB_WORKSPACE/app/src/main/assets/frida-server.zip" .)
unzip -tq app/src/main/assets/frida-server.zip
ls -lh app/src/main/assets/frida-server.zip
