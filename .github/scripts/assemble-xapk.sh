#!/usr/bin/env bash
set -euo pipefail
DIR="$(cd "$(dirname "$(readlink -f "\${BASH_SOURCE[0]}")")" && pwd)"
OUTPUT="\${1:-$DIR/Oreshnik-ubuntu-runtime.xapk}"
mapfile -t PARTS < <(find "$DIR" -maxdepth 1 -type f -name 'Oreshnik-ubuntu-runtime.xapk.part[0-9][0-9]' | sort)
test "\${#PARTS[@]}" -ge 2 || { echo "Download all numbered XAPK parts into this folder first." >&2; exit 1; }
cat "\${PARTS[@]}" > "$OUTPUT"
EXPECTED="$(awk '$2 == "Oreshnik-ubuntu-runtime.xapk" {print $1; exit}' "$DIR/XAPK-SHA256SUMS")"
ACTUAL="$(sha256sum "$OUTPUT" | awk '{print $1}')"
if [[ -z "$EXPECTED" || "$ACTUAL" != "$EXPECTED" ]]; then
  rm -f "$OUTPUT"
  echo "XAPK SHA-256 verification failed." >&2
  exit 1
fi
echo "Created and verified: $OUTPUT"
