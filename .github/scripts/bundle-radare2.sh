#!/usr/bin/env bash
set -euo pipefail
ABI=arm64-v8a
DEST="app/src/main/assets/runtimes/$ABI/radare2"
LICENSES="$DEST/licenses"
mkdir -p "$DEST/libs" "$LICENSES"
BASE="https://raw.githubusercontent.com/wsdx233/r2droid/84a189f9589cfde7cebbe919fae04a937e5d3636/app/src/full/assets"
curl -fL --retry 3 "$BASE/r2.tar.gz" -o "$DEST/r2.tar.gz"
curl -fL --retry 3 "$BASE/r2dir.tar.gz" -o "$DEST/r2dir.tar.gz"
curl -fL --retry 3 "$BASE/libs/libc++_shared.so" -o "$DEST/libs/libc++_shared.so"
test "$(git hash-object "$DEST/r2.tar.gz")" = "7540b69056b4e603576f23adfe5313014855b21d"
test "$(git hash-object "$DEST/r2dir.tar.gz")" = "3bb6726fbba758c89dc8f07a71e0c78ff04b1090"
test "$(git hash-object "$DEST/libs/libc++_shared.so")" = "ff5ae6e513712099d90f27c5ec0c533847eb11bb"
tar -tzf "$DEST/r2.tar.gz" > "$RUNNER_TEMP/r2-core-files.txt"
tar -tzf "$DEST/r2dir.tar.gz" > "$RUNNER_TEMP/r2-plugin-files.txt"
grep -Fx "radare2/bin/r2" "$RUNNER_TEMP/r2-core-files.txt" >/dev/null
grep -F "plugins/" "$RUNNER_TEMP/r2-plugin-files.txt" >/dev/null
grep -F "r2ghidra_sleigh" "$RUNNER_TEMP/r2-plugin-files.txt" >/dev/null
grep -E 'core_(r2)?ghidra[.]so' "$RUNNER_TEMP/r2-plugin-files.txt" >/dev/null
grep -F "core_pdd.so" "$RUNNER_TEMP/r2-plugin-files.txt" >/dev/null
curl -fL --retry 3 "https://raw.githubusercontent.com/wsdx233/r2droid/84a189f9589cfde7cebbe919fae04a937e5d3636/LICENSE" -o "$LICENSES/R2DROID-MIT-LICENSE"
printf '%s\n' 'version=6.2.6' 'source=https://github.com/wsdx233/r2droid' 'source_commit=84a189f9589cfde7cebbe919fae04a937e5d3636' 'r2_tar_git_blob=7540b69056b4e603576f23adfe5313014855b21d' 'plugins_tar_git_blob=3bb6726fbba758c89dc8f07a71e0c78ff04b1090' 'libcxx_git_blob=ff5ae6e513712099d90f27c5ec0c533847eb11bb' 'components=radare2,r2ghidra,r2dec' > "$DEST/manifest.txt"
printf '%s\n' 'Radare2 Android ARM64 runtime and r2ghidra/r2dec plugins are redistributed from the pinned full runtime assets of wsdx233/r2droid.' 'Radare2 source: https://github.com/radareorg/radare2' 'r2ghidra source: https://github.com/radareorg/r2ghidra' 'r2dec source: https://github.com/wargio/r2dec-js' 'R2Droid wrapper license: MIT (R2DROID-MIT-LICENSE).' 'Each component retains its own upstream license and corresponding source code.' > "$LICENSES/THIRD-PARTY-NOTICES.txt"
ls -lh "$DEST" "$DEST/libs" "$LICENSES"
