#!/usr/bin/env bash
set -euo pipefail
ABI=arm64-v8a
NDK_VERSION=30.0.16248370
CLANG_VERSION=21.1.8-3
TERMUX_PACKAGES_COMMIT=3f8b13c5a550643fa811d082601f1b0d2b206918
TERMUX_REPO=https://packages-cf.termux.dev/apt/termux-main
WORK="${RUNNER_TEMP:-/tmp}/oreshnik-android-clang"
KEY="$WORK/termux-autobuilds.gpg"
INRELEASE="$WORK/InRelease"
PACKAGES_GZ="$WORK/Packages.gz"
EXTRACT="$WORK/extract"
PREFIX="$EXTRACT/data/data/com.termux/files/usr"
ASSET="app/src/main/assets/runtimes/$ABI/ndk"
NATIVE="app/src/main/jniLibs/$ABI"
mkdir -p "$WORK" "$EXTRACT" "$ASSET" "$NATIVE"

echo "Fetching the pinned Termux repository signing key."
curl -fL --retry 4 --retry-all-errors \
  "https://raw.githubusercontent.com/termux/termux-packages/$TERMUX_PACKAGES_COMMIT/packages/termux-keyring/termux-autobuilds.gpg" \
  -o "$KEY"
gpg --batch --quiet --no-default-keyring --keyring "$WORK/keyring.gpg" --import "$KEY"
FINGERPRINT="$(gpg --batch --no-default-keyring --keyring "$WORK/keyring.gpg" --with-colons --fingerprint | awk -F: '$1=="fpr"{print $10; exit}')"
test "$FINGERPRINT" = "CC72CF8BA7DBFA0182877D045A897D96E57CF20C" || {
  echo "::error::Unexpected Termux repository signing key fingerprint: $FINGERPRINT"
  exit 1
}
curl -fL --retry 4 --retry-all-errors "$TERMUX_REPO/dists/stable/InRelease" -o "$INRELEASE"
gpgv --keyring "$WORK/keyring.gpg" "$INRELEASE"
curl -fL --retry 4 --retry-all-errors "$TERMUX_REPO/dists/stable/main/binary-aarch64/Packages.gz" -o "$PACKAGES_GZ"

python3 - "$INRELEASE" "$PACKAGES_GZ" <<'PY'
import hashlib, pathlib, re, sys
release = pathlib.Path(sys.argv[1]).read_text(errors="replace")
path = "main/binary-aarch64/Packages.gz"
section = release.split("SHA256:", 1)
if len(section) != 2:
    raise SystemExit("Signed Termux InRelease has no SHA256 index section")
match = re.search(r"(?m)^\s*([0-9a-f]{64})\s+\d+\s+" + re.escape(path) + r"\s*$", section[1])
if not match:
    raise SystemExit(f"Signed Termux InRelease does not advertise {path}")
actual = hashlib.sha256(pathlib.Path(sys.argv[2]).read_bytes()).hexdigest()
if actual != match.group(1):
    raise SystemExit("Termux Packages.gz SHA-256 does not match the signed InRelease")
print(f"Verified signed ARM64 package index SHA256={actual}")
PY

python3 - "$PACKAGES_GZ" "$WORK" <<'PY'
import gzip, hashlib, json, pathlib, re, subprocess, sys
index_path, work = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
text = gzip.open(index_path, "rt", encoding="utf-8", errors="replace").read()

def stanzas(data):
    result, fields, current = [], {}, None
    for line in data.splitlines() + [""]:
        if not line:
            if fields:
                result.append(fields)
            fields, current = {}, None
        elif line[0].isspace():
            if current:
                fields[current] += "\n" + line.strip()
        elif ":" in line:
            current, value = line.split(":", 1)
            fields[current] = value.strip()
    return result

records = {}
for item in stanzas(text):
    name, arch = item.get("Package", ""), item.get("Architecture", "")
    if name and arch in ("aarch64", "all"):
        records.setdefault(name, []).append(item)
for name in ("clang", "libllvm", "llvm", "lld", "llvm-tools", "libcompiler-rt"):
    if not any(p.get("Version") == "21.1.8-3" for p in records.get(name, [])):
        raise SystemExit(f"Termux stable index does not contain pinned {name}=21.1.8-3")

def version_ok(candidate, op, required):
    if not op:
        return True
    translated = {"<<":"lt", "<=":"le", "=":"eq", ">=":"ge", ">>":"gt"}.get(op)
    if not translated:
        return False
    return subprocess.run(
        ["dpkg", "--compare-versions", candidate, translated, required],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL
    ).returncode == 0

def parse_alternative(value):
    match = re.match(r"^\s*([A-Za-z0-9+_.-]+)(?::[A-Za-z0-9-]+)?\s*(?:\(\s*(<<|<=|=|>=|>>)\s*([^)]+)\s*\))?", value)
    if not match:
        return None
    return match.group(1), match.group(2), match.group(3).strip() if match.group(3) else None

def choose(name, op=None, required=None):
    candidates = [p for p in records.get(name, []) if version_ok(p.get("Version", ""), op, required)]
    if not candidates:
        return None
    candidates.sort(key=lambda p: p.get("Architecture") != "aarch64")
    return candidates[0]

selected, visiting = {}, set()
def resolve(pkg):
    name = pkg["Package"]
    if name in selected or name in visiting:
        return
    visiting.add(name)
    for field in ("Pre-Depends", "Depends"):
        for clause in pkg.get(field, "").split(","):
            clause = clause.strip()
            if not clause:
                continue
            chosen = None
            for alternative in clause.split("|"):
                parsed = parse_alternative(alternative.strip())
                if not parsed:
                    continue
                dep, op, version = parsed
                chosen = choose(dep, op, version)
                if chosen:
                    break
            if not chosen:
                raise SystemExit(f"Cannot resolve runtime dependency '{clause}' required by {name}")
            resolve(chosen)
    visiting.remove(name)
    selected[name] = pkg

for root in ("clang", "libllvm", "lld", "llvm", "llvm-tools", "ndk-sysroot", "libcompiler-rt"):
    candidates = records.get(root, [])
    if not candidates:
        raise SystemExit(f"Required Termux package is absent: {root}")
    package = next((p for p in candidates if p.get("Version") == "21.1.8-3"), None) or candidates[0]
    resolve(package)

# The repository index is signature-verified above. Use multiple official Termux
# mirrors for package payloads, then verify every .deb against the SHA256 from
# that signed index before extraction. This avoids depending on a single CDN
# edge (the Cloudflare endpoint returned HTTP 403 from GitHub Actions).
MIRRORS = (
    ("termux-origin", "https://packages.termux.dev/apt/termux-main"),
    ("medzik", "https://mirrors.medzik.dev/termux/termux-main"),
    ("flokinet-nl", "https://nl.mirror.flokinet.net/termux/termux-main"),
    ("flokinet-ro", "https://ro.mirror.flokinet.net/termux/termux-main"),
    ("exosunandnet", "https://termux.3san.dev/termux/termux-main"),
    ("termux-cloudflare", "https://packages-cf.termux.dev/apt/termux-main"),
)

def download_verified_package(name, filename, digest, destination):
    relative = pathlib.PurePosixPath(filename)
    if relative.is_absolute() or ".." in relative.parts or not filename.startswith("pool/"):
        raise SystemExit(f"Invalid package path in signed metadata for {name}: {filename}")
    if not re.fullmatch(r"[0-9a-f]{64}", digest):
        raise SystemExit(f"Invalid SHA256 in signed package metadata for {name}")

    partial = destination.with_suffix(destination.suffix + ".part")
    failures = []
    for mirror_name, mirror_base in MIRRORS:
        url = mirror_base + "/" + filename
        partial.unlink(missing_ok=True)
        command = [
            "curl", "--fail", "--location", "--silent", "--show-error",
            "--retry", "3", "--retry-delay", "2",
            "--connect-timeout", "20", "--max-time", "900",
            "--user-agent", "Oreshnik-Android-Toolchain/1.0",
            "--output", str(partial), url,
        ]
        try:
            result = subprocess.run(command, text=True, capture_output=True, timeout=960)
            if result.returncode != 0:
                detail = (result.stderr or result.stdout or f"curl exit {result.returncode}").strip()
                raise RuntimeError(detail)
            if not partial.is_file() or partial.stat().st_size == 0:
                raise RuntimeError("mirror returned an empty package")
            actual = hashlib.sha256(partial.read_bytes()).hexdigest()
            if actual != digest:
                raise RuntimeError(f"SHA256 mismatch (expected {digest}, got {actual})")
            partial.replace(destination)
            print(f"Verified {name} from {mirror_name}; SHA256={actual}")
            return
        except (OSError, RuntimeError, subprocess.TimeoutExpired) as error:
            partial.unlink(missing_ok=True)
            detail = str(error).replace("\\n", " ")[:400]
            failures.append(f"{mirror_name}: {detail}")
            print(f"Mirror {mirror_name} failed for {name}: {detail}")

    raise SystemExit(
        f"Unable to download verified Termux package {name} from any configured official mirror. "
        + " | ".join(failures)
    )

downloaded = []
for name, pkg in sorted(selected.items()):
    filename, digest = pkg.get("Filename", ""), pkg.get("SHA256", "")
    deb = work / (name + ".deb")
    print(f"Downloading and verifying {name}={pkg.get('Version')} ({pkg.get('Architecture')})")
    download_verified_package(name, filename, digest, deb)
    downloaded.append({"name":name, "version":pkg.get("Version"), "file":str(deb)})
    subprocess.run(["dpkg-deb", "-x", str(deb), str(work / "extract")], check=True)
(work / "resolved-packages.json").write_text(json.dumps(downloaded, indent=2))
print("Verified packages: " + ", ".join(f"{p['name']}={p['version']}" for p in downloaded))
PY

test -x "$PREFIX/bin/clang"
test -e "$PREFIX/bin/clang++"
test -e "$PREFIX/bin/ld.lld"
test -d "$PREFIX/lib/clang"
test -s "$NATIVE/libc++_shared.so" || {
  echo "::error::The matching Android libc++_shared.so must be staged before the ARM64 Clang bundle."
  exit 1
}
NDK_ROOT="$ANDROID_HOME/ndk/$NDK_VERSION/toolchains/llvm/prebuilt/linux-x86_64"
test -d "$NDK_ROOT/sysroot/usr/include"
RESOURCE_DIR="$(find "$PREFIX/lib/clang" -mindepth 1 -maxdepth 1 -type d -name '21*' | sort -V | tail -n1)"
test -n "$RESOURCE_DIR"
RESOURCE_VERSION="$(basename "$RESOURCE_DIR")"
rm -rf "$ASSET/sysroot" "$ASSET/lib"
mkdir -p "$ASSET/sysroot/usr/include" "$ASSET/sysroot/usr/lib/aarch64-linux-android" "$ASSET/lib/clang/$RESOURCE_VERSION"
cp -aL "$NDK_ROOT/sysroot/usr/include/." "$ASSET/sysroot/usr/include/"
test -d "$NDK_ROOT/sysroot/usr/lib/aarch64-linux-android/26"
cp -aL "$NDK_ROOT/sysroot/usr/lib/aarch64-linux-android/26" "$ASSET/sysroot/usr/lib/aarch64-linux-android/"

# Termux's Android sysroot package places the ARM64 unwinder and atomic runtime
# archives in $PREFIX/lib. They are not part of the NDK API-level directory,
# so copy them into the app's architecture-specific sysroot and explicitly
# add that directory to Clang's linker search path.
TOOLCHAIN_LIBS="$ASSET/sysroot/usr/lib/aarch64-linux-android"
for archive in libunwind.a libatomic.a; do
  source="$PREFIX/lib/$archive"
  test -s "$source" || {
    echo "::error::Required Android ARM64 linker archive is missing from the verified Termux ndk-sysroot package: $archive"
    exit 1
  }
  cp -aL "$source" "$TOOLCHAIN_LIBS/$archive"
  test -s "$TOOLCHAIN_LIBS/$archive"
done

cp -aL "$RESOURCE_DIR/." "$ASSET/lib/clang/$RESOURCE_VERSION/"
if [ -d "$PREFIX/lib/clang/$RESOURCE_VERSION/lib" ]; then
  cp -aL "$PREFIX/lib/clang/$RESOURCE_VERSION/lib/." "$ASSET/lib/clang/$RESOURCE_VERSION/lib/"
fi
if ! find "$ASSET/lib/clang/$RESOURCE_VERSION/lib" -type f -name 'libclang_rt.builtins-aarch64-android.a' -print -quit | grep .; then >/dev/null
  echo "::error::Android ARM64 compiler-rt builtins archive is missing from the verified Termux bundle."
  exit 1
fi
test -s "$TOOLCHAIN_LIBS/libunwind.a"
test -s "$TOOLCHAIN_LIBS/libatomic.a"

# Link a minimal Android ARM64 executable while explicitly requesting both
# static runtime archives. This catches missing archives/search paths before
# the toolchain is embedded into the APK.
cat > "$WORK/libunwind-smoke.c" <<'EOF'
int main(void) { return 0; }
EOF
"$NDK_ROOT/bin/clang" \
  --target=aarch64-linux-android26 \
  --sysroot="$ASSET/sysroot" \
  -fuse-ld=lld \
  -L"$TOOLCHAIN_LIBS" \
  "$WORK/libunwind-smoke.c" \
  -Wl,--no-undefined -Wl,--no-as-needed \
  -l:libunwind.a -l:libatomic.a \
  -o "$WORK/libunwind-smoke"
readelf -h "$WORK/libunwind-smoke" | grep 'AArch64' >/dev/null
echo "Verified ARM64 Clang link with libunwind.a and libatomic.a."

printf 'NDK=%s\nLLVM=%s\nABI=%s\nTARGET=aarch64-linux-android26\n' \
  "$NDK_VERSION" "$CLANG_VERSION" "$ABI" > "$ASSET/manifest.txt"

verify_elf() {
  local f="$1"
  test -s "$f"
  file "$f" | grep 'ELF 64-bit LSB.*ARM aarch64' || { >/dev/null
    echo "::error::Expected Android ARM64 ELF: $f"
    file "$f"
    exit 1
  }
  readelf -h "$f" | grep 'AArch64' >/dev/null
}
stage_exec() {
  local source="$1" output="$2" real
  real="$(readlink -f "$source")"
  test -s "$real"
  cp "$real" "$NATIVE/$output"
  chmod 755 "$NATIVE/$output"
  verify_elf "$NATIVE/$output"
}
stage_exec "$PREFIX/bin/clang" libexec_clang.so
stage_exec "$PREFIX/bin/ld.lld" libexec_lld.so
for tool in llvm-ar llvm-ranlib llvm-strip llvm-objcopy llvm-objdump llvm-readelf llvm-nm llvm-size llvm-strings llvm-symbolizer; do
  source="$PREFIX/bin/$tool"
  test -e "$source" || {
    echo "::error::Required LLVM build utility is missing: $tool"
    exit 1
  }
  stage_exec "$source" "libexec_$tool.so"
done
for tool in llvm-as llvm-dis llvm-link; do
  source="$PREFIX/bin/$tool"
  if [ -e "$source" ]; then
    stage_exec "$source" "libexec_$tool.so"
  else
    echo "::warning::Optional LLVM utility not included: $tool"
  fi
done

python3 - "$PREFIX" "$NATIVE" <<'PY'
import pathlib, re, shutil, subprocess, sys
prefix, native = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
system = {
 "libc.so","libm.so","libdl.so","liblog.so","libandroid.so","libz.so",
 "libjnigraphics.so","libEGL.so","libGLESv1_CM.so","libGLESv2.so",
 "libOpenSLES.so","libvulkan.so","libmediandk.so","libnativewindow.so",
 "libaaudio.so","libcamera2ndk.so","libbinder_ndk.so","libsync.so",
 "libc++_shared.so"
}
roots = [native / "libexec_clang.so", native / "libexec_lld.so"]
roots += sorted(native.glob("libexec_llvm-*.so"))
staged = set(roots)
queue = list(roots)
library_map = {}
while queue:
    current = queue.pop(0)
    output = subprocess.check_output(["readelf", "-d", str(current)], text=True, errors="replace")
    dependencies = re.findall(r"\(NEEDED\).*?\[([^\]]+)\]", output)
    for dependency in dependencies:
        if dependency in system or dependency in library_map:
            continue
        matches = [p for p in (prefix / "lib").rglob(dependency) if p.exists()]
        if not matches:
            raise SystemExit(f"Missing Termux runtime dependency {dependency} required by {current.name}")
        source = matches[0].resolve()
        if not source.exists():
            raise SystemExit(f"Broken Termux dependency link for {dependency}")
        safe = re.sub(r"[^A-Za-z0-9_]", "_", dependency)
        destination_name = "libexec_toolchain_" + safe + ".so"
        destination = native / destination_name
        shutil.copy2(source, destination)
        subprocess.run(["patchelf", "--set-soname", destination_name, str(destination)], check=True)
        subprocess.run(["patchelf", "--set-rpath", "$ORIGIN", str(destination)], check=True)
        library_map[dependency] = destination_name
        staged.add(destination)
        queue.append(destination)

for binary in sorted(staged):
    subprocess.run(["patchelf", "--set-rpath", "$ORIGIN", str(binary)], check=True)
    for original, relocated in library_map.items():
        subprocess.run(["patchelf", "--replace-needed", original, relocated, str(binary)], check=False)
print("Relocated Termux Android/Bionic runtime libraries:")
for old, new in sorted(library_map.items()):
    print(f"  {old} -> {new}")
PY

for f in "$NATIVE"/libexec_clang.so "$NATIVE"/libexec_lld.so "$NATIVE"/libexec_llvm-*.so "$NATIVE"/libexec_toolchain_*.so; do
  [ -e "$f" ] || continue
  verify_elf "$f"
done
mkdir -p "$ASSET/licenses"
for package in clang libllvm lld llvm llvm-tools; do
  source="$PREFIX/share/doc/$package/copyright"
  if [ -s "$source" ]; then
    cp "$source" "$ASSET/licenses/$package-copyright.txt"
  fi
done
cat > "$ASSET/THIRD-PARTY-NOTICES.txt" <<EOF
LLVM/Clang 21.1.8-3 Android/Bionic ARM64 runtime packages from the official Termux stable repository.
LLVM and Clang are distributed under Apache-2.0 with LLVM exceptions / NCSA components; see upstream LLVM project license files.
The Android NDK r30 sysroot is distributed under the Android NDK license.
Termux repository metadata was signature-verified with the pinned official Termux automatic-builds key.
Every downloaded .deb was validated against the SHA-256 listed in the signed Packages.gz index.
EOF
echo "Android ARM64 Clang bundle:"
cat "$ASSET/manifest.txt"
ls -lh "$NATIVE"/libexec_clang.so "$NATIVE"/libexec_lld.so "$NATIVE"/libexec_llvm-*.so "$NATIVE"/libexec_toolchain_*.so 2>/dev/null || true
du -sh "$ASSET" "$NATIVE"
