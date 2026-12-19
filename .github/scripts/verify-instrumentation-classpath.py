#!/usr/bin/env python3
"""Verify Android instrumentation references are available from the test APK or debug target.

The Android test APK intentionally shares production classes with its target APK. Therefore,
the target must be the unminified debug APK, not the R8-shrunk release APK.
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
            raise ValueError("invalid ULEB128 value in DEX string table")


def dex_inventory(data: bytes, label: str) -> tuple[set[str], set[str]]:
    if len(data) < 112 or not data.startswith(b"dex\n"):
        raise ValueError(f"{label}: invalid or truncated DEX file")

    string_count, string_offset = struct.unpack_from("<II", data, 56)
    type_count, type_offset = struct.unpack_from("<II", data, 64)
    class_count, class_offset = struct.unpack_from("<II", data, 96)

    def require_range(offset: int, count: int, item_size: int, table: str) -> None:
        if offset < 0 or count < 0 or offset + count * item_size > len(data):
            raise ValueError(f"{label}: DEX {table} table is out of bounds")

    require_range(string_offset, string_count, 4, "string_ids")
    require_range(type_offset, type_count, 4, "type_ids")
    require_range(class_offset, class_count, 32, "class_defs")

    strings: list[str] = []
    for index in range(string_count):
        item_offset = struct.unpack_from("<I", data, string_offset + index * 4)[0]
        if item_offset >= len(data):
            raise ValueError(f"{label}: DEX string item is out of bounds")
        _, cursor = read_uleb128(data, item_offset)
        end = data.find(b"\0", cursor)
        if end < 0:
            raise ValueError(f"{label}: unterminated DEX string")
        # Descriptors are ASCII. Replacement decoding is sufficient for unrelated MUTF-8 strings.
        strings.append(data[cursor:end].decode("utf-8", errors="replace"))

    types: list[str] = []
    for index in range(type_count):
        descriptor_index = struct.unpack_from("<I", data, type_offset + index * 4)[0]
        if descriptor_index >= len(strings):
            raise ValueError(f"{label}: DEX type has invalid descriptor index")
        types.append(strings[descriptor_index])

    definitions: set[str] = set()
    for index in range(class_count):
        class_index = struct.unpack_from("<I", data, class_offset + index * 32)[0]
        if class_index >= len(types):
            raise ValueError(f"{label}: DEX class definition has invalid type index")
        definitions.add(types[class_index])

    return set(types), definitions


def apk_inventory(path: Path) -> tuple[set[str], set[str]]:
    if not path.is_file():
        raise FileNotFoundError(f"APK not found: {path}")
    references: set[str] = set()
    definitions: set[str] = set()
    dex_names: list[str] = []
    with zipfile.ZipFile(path) as apk:
        for name in apk.namelist():
            if re.fullmatch(r"classes(?:[0-9]+)?\.dex", name):
                refs, defs = dex_inventory(apk.read(name), f"{path.name}:{name}")
                references.update(refs)
                definitions.update(defs)
                dex_names.append(name)
    if not dex_names:
        raise ValueError(f"{path}: no DEX files found")
    return references, definitions


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("debug_apk", type=Path)
    parser.add_argument("instrumentation_apk", type=Path)
    args = parser.parse_args()

    _, debug_definitions = apk_inventory(args.debug_apk)
    test_references, test_definitions = apk_inventory(args.instrumentation_apk)

    required_target_classes = {
        "Landroidx/tracing/Trace;",
        "Lcom/cndrih/oreshnik/MainActivity;",
        "Lcom/cndrih/oreshnik/agents/AgentProfileStore;",
        "Lcom/cndrih/oreshnik/tools/ToolPermissionStore;",
        "Lcom/cndrih/oreshnik/tools/UbuntuRuntimeManager;",
    }
    unresolved_project_classes = sorted(
        descriptor
        for descriptor in test_references
        if descriptor.startswith("Lcom/cndrih/oreshnik/")
        and descriptor not in test_definitions
        and descriptor not in debug_definitions
    )
    unresolved_tracing_classes = sorted(
        descriptor
        for descriptor in test_references
        if descriptor.startswith("Landroidx/tracing/")
        and descriptor not in test_definitions
        and descriptor not in debug_definitions
    )
    missing_required_target_classes = sorted(required_target_classes - debug_definitions)
    missing_trace_reference = "Landroidx/tracing/Trace;" not in test_references

    failures: list[str] = []
    if missing_trace_reference:
        failures.append("Instrumentation APK no longer contains the AndroidJUnitRunner Trace reference expected by this guard.")
    if missing_required_target_classes:
        failures.append("Debug target is missing required unminified target classes: " + ", ".join(missing_required_target_classes))
    if unresolved_project_classes:
        failures.append("Instrumentation APK has unresolved Oreshnik classes: " + ", ".join(unresolved_project_classes))
    if unresolved_tracing_classes:
        failures.append("Instrumentation APK has unresolved AndroidX tracing classes: " + ", ".join(unresolved_tracing_classes))

    supplied_project_classes = sum(
        1 for descriptor in test_references
        if descriptor.startswith("Lcom/cndrih/oreshnik/")
        and descriptor not in test_definitions
        and descriptor in debug_definitions
    )
    print(f"Debug target: {args.debug_apk}")
    print(f"Instrumentation APK: {args.instrumentation_apk}")
    print(f"Unminified Oreshnik classes supplied by debug target: {supplied_project_classes}")
    print("Verified androidx.tracing.Trace is supplied by the debug target."
          if "Landroidx/tracing/Trace;" in debug_definitions else
          "androidx.tracing.Trace is not defined by the debug target.")
    if failures:
        for failure in failures:
            print(f"::error::{failure}", file=sys.stderr)
        return 1

    print("Instrumentation classpath verified: all Oreshnik and AndroidX tracing references resolve against the unminified debug target.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
