# Oreshnik engineering review

## Review scope

This document describes the current repository layout and validation path. It replaces earlier review notes that referred to an older UI implementation, palette, streaming implementation, Kotlin-file count, and Python/Chaquopy toolchain. Those historical claims are not a reliable description of current `main`.

## Ubuntu desktop architecture

- `NativeX11DesktopActivity` hosts the embedded Android X11 `ScreenView` on display `127.0.0.1:100` (TCP port 6100).
- `UbuntuDesktopService` owns the Ubuntu PRoot/XFCE process and its foreground notification.
- X11 authorization uses a per-session 128-bit `MIT-MAGIC-COOKIE-1` value. The cookie is retained when the Activity is recreated so an already-running XFCE process can reconnect.
- XServer lifecycle changes must be serialized. A start queued before Activity teardown must complete before its corresponding stop; a non-finishing Activity recreation must not destroy the process-owned server/session.
- XServer XSDL is an external fallback using display `127.0.0.1:0` (TCP port 6000). Switching to it is persisted by the service so a destroyed Activity can resume the hand-off.

## Automated validation

### `.github/workflows/ubuntu-linux-runtime.yml`

This is the primary automated Android/Ubuntu validation path. It runs for pushes to `main` and `feat/ubuntu-linux-runtime`, and for pull requests targeting `main`. It builds or reuses verified APK/rootfs artifacts, deploys to the Oracle Android 16 device, runs Android instrumentation, and then runs the NVIDIA provider/tool integration suite as a separately staged instrumentation invocation.

The NVIDIA test is excluded from the first broad instrumentation invocation because it requires a short-lived secret configuration file. It is still a mandatory later step in the same workflow job; the job fails unless it returns a positive test summary.

### `.github/workflows/android-ci.yml`

This is a manually dispatched supplementary compile/unit-test workflow. It is not the primary push/PR gate; the Ubuntu runtime workflow already performs the Android build and device regression on the configured branches.

## Desktop regression expectations

- Native desktop tests must clear `desktop-session.log` before each run so a stale readiness marker cannot pass a new attempt.
- Cleanup must confirm that port 6100 is closed and that the Ubuntu foreground service reports no active session.
- XSDL regression requires package `x.org.server` on the Android 16 test device. Missing XSDL is a test failure, not a JUnit assumption/skip.
- XSDL must be opened before the Ubuntu service begins waiting for its display socket.

## Resource naming

The active brand accent is cobalt blue (`brand_primary`). Older `purple_*` and `accent_coral` color resource names remain as compatibility aliases so older layouts do not break; they no longer describe the rendered color. Notification navigation uses the Activity's manifest `singleTop` mode with `CLEAR_TOP`; a duplicate `SINGLE_TOP` intent flag is unnecessary.

## Current release gates

A passing APK compilation is not proof that Ubuntu desktop is usable. A release candidate still requires completed Android 16 instrumentation, successful native X11 and XSDL desktop checks, VPN consent/tunnel verification, and the live NVIDIA model/tool test. A final XAPK release must not be published from a cancelled, skipped, or incomplete device run.

## Notes

This file is a maintenance snapshot, not a substitute for current build logs or the Oracle device report. Confirm source and test status against the commit and workflow run being evaluated.
