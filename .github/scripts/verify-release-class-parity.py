#!/usr/bin/env python3
"""Verify the unminified release APK preserves every class defined by the debug APK.

The release APK is the artifact packaged into the XAPK, while instrumentation tests
run against the debug target. With R8 disabled on release, both APKs must define the
same canonical production classes (D8 desugaring may renumber $$ExternalSynthetic*
and $$inlined$ helper classes, so those generated helpers are excluded from the check).
"""
from __future__ import annotations

import argparse
import re
import struct
import sys
import zipfile
from pathlib import Path


def read_uleb128(data: bytes, offset: int) -> tuple[int, int]:
    value = 0
    shift = 0
    while True:
        if offset >= len(data):
            raise ValueError("truncated ULEB128 value in DEX string table")
        byte = data[offset]
        offset += 1
        value |= (byte & 0x7F) << shift
        if byte & 0x80 == 0:
            return value, offset
        shift += 7
        if shift > 35:
            raise ValueError("invalid ULEB128 value")


def dex_definitions(data: bytes, label: str) -> set[str]:
    if len(data) < 112 or not data.startswith(b"dex\n"):
        raise ValueError(f"{label}: invalid or truncated DEX file")
    string_count, string_offset = struct.unpack_from("<II", data, 56)
    type_count, type_offset = struct.unpack_from("<II", data, 64)
    class_count, class_offset = struct.unpack_from("<II", data, 96)
    if string_offset + string_count * 4 > len(data):
        raise ValueError(f"{label}: string_ids out of bounds")
    if type_offset + type_count * 4 > len(data):
        raise ValueError(f"{label}: type_ids out of bounds")
    if class_offset + class_count * 32 > len(data):
        raise ValueError(f"{label}: class_defs out of bounds")

    strings: list[str] = []
    for index in range(string_count):
        item_offset = struct.unpack_from("<I", data, string_offset + index * 4)[0]
        _, cursor = read_uleb128(data, item_offset)
        end = data.find(b"\0", cursor)
        if end < 0:
            raise ValueError(f"{label}: unterminated DEX string")
        strings.append(data[cursor:end].decode("utf-8", errors="replace"))

    types = [
        strings[struct.unpack_from("<I", data, type_offset + index * 4)[0]]
        for index in range(type_count)
    ]
    return {
        types[struct.unpack_from("<I", data, class_offset + index * 32)[0]]
        for index in range(class_count)
    }


def apk_inventory(path: Path) -> tuple[set[str], int]:
    if not path.is_file():
        raise FileNotFoundError(f"APK not found: {path}")
    definitions: set[str] = set()
    dex_count = 0
    with zipfile.ZipFile(path) as apk:
        for name in apk.namelist():
            if re.fullmatch(r"classes(?:[0-9]+)?\.dex", name):
                definitions.update(dex_definitions(apk.read(name), f"{path.name}:{name}"))
                dex_count += 1
        res_count = sum(1 for name in apk.namelist() if name.startswith("res/"))
    if dex_count == 0:
        raise ValueError(f"{path}: no DEX files found")
    return definitions, res_count


def is_generated(descriptor: str) -> bool:
    return (
        descriptor.startswith("Lj$/")
        or "$$ExternalSynthetic" in descriptor
        or "$$inlined$" in descriptor
        or "$$Lambda$" in descriptor
    )


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("debug_apk", type=Path)
    parser.add_argument("release_apk", type=Path)
    args = parser.parse_args()

    debug_defs, debug_res = apk_inventory(args.debug_apk)
    release_defs, release_res = apk_inventory(args.release_apk)

    production_debug = {c for c in debug_defs if not is_generated(c)}
    production_release = {c for c in release_defs if not is_generated(c)}
    missing = sorted(production_debug - production_release)
    required_canonical = {
        "Lkotlin/jvm/internal/Intrinsics;",
        "Lhev/htproxy/TProxyService;",
        "Lcom/cndrih/oreshnik/MainActivity;",
        "Lcom/cndrih/oreshnik/OreshnikApplication;",
        "Lcom/cndrih/oreshnik/tools/UbuntuRuntimeManager;",
    }
    missing_canonical = sorted(required_canonical - release_defs)

    print(f"Debug APK:   {len(debug_defs)} classes ({len(production_debug)} non-generated), {debug_res} res entries")
    print(f"Release APK: {len(release_defs)} classes ({len(production_release)} non-generated), {release_res} res entries")
    print(f"Non-generated release classes: {len(production_release & production_debug)} / {len(production_debug)}")

    failures: list[str] = []
    if missing:
        failures.append(f"Release APK is missing {len(missing)} classes from the debug APK: " + ", ".join(missing[:20]))
    if release_res < debug_res:
        failures.append(f"Release APK has fewer resources ({release_res}) than debug APK ({debug_res}).")
    if missing_canonical:
        failures.append("Release APK lost canonical JNI/reflection classes: " + ", ".join(missing_canonical))
    if failures:
        for failure in failures:
            print(f"::error::{failure}", file=sys.stderr)
        return 1

    print("Release class parity verified: no classes stripped or obfuscated in the shipped release APK.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
