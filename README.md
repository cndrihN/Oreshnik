# Oreshnik

**Oreshnik** is a native Android AI assistant and agent workspace built with Kotlin. It connects to OpenAI-compatible model providers and brings conversational AI, multi-step agent execution, project workflows, and Android integrations into one application.

> **Project identity:** The app and source repository are named **Oreshnik**: [`cndrihN/Oreshnik`](https://github.com/cndrihN/Oreshnik). Its Android application ID is `com.cndrih.oreshnik`.

---

## What is Oreshnik?

Oreshnik is designed to be more than a basic AI chat client. Users can configure compatible model providers, chat with streaming responses, run agents with permission-controlled tools, work with local project files, and inspect task execution history.

## Highlights

- **OpenAI-compatible providers** — configure API base URLs, encrypted API keys, model IDs, fallback models, and reasoning effort. Feature support varies by provider and model.
- **Streaming chat** — receive model responses as they are generated and keep conversations locally on the device.
- **In-flight follow-ups** — add text follow-ups while an agent is working; they are queued into the same conversation context at the next model round while preserving the original task and session.
- **OpenAI-compatible model fallbacks** — reasoning-parameter and function-tool compatibility retries for gateways that support only part of the Chat Completions interface. Models without tool-calling support continue as text chat and cannot invoke local tools for that request.
- **Agent Hub** — configure agents, run multi-step tasks, and review recent work and execution traces.
- **Tool registry** — expose enabled local tools to compatible model requests across Chat and agent workflows, subject to tool availability, permissions, and model tool-calling support.
- **Project workspace** — browse the app-private workspace or select an existing project folder, edit files, stage changes, review diffs, and apply approved changes.
- **In-chat browser** — use a compact browser panel for interactive and agent-assisted browsing.
- **Skills and agent profiles** — manage local skills and agent configurations.
- **MCP integrations** — configure Model Context Protocol Streamable HTTP servers, discover remote tools, manage multiple accounts, and apply per-tool approval policies.
- **On-device connectors** — optionally read approximate location and upcoming calendar event titles/times through Android permissions and per-connector consent controls.
- **Plugin scope** — the current app does not install arbitrary third-party plugin packages; remote extensions use MCP connectors and local tools are compiled into Oreshnik.
- **Android integrations** — optional root-shell access and Accessibility-based device actions, both requiring user-granted access and approval.
- **Light and dark themes** — choose light, dark, or system appearance.

## Features

### Chat

- Markdown rendering for headings, emphasis, lists, block quotes, code, tables, and links.
- Selectable code panels with horizontal scrolling and copy actions.
- Link safety confirmation before opening a link in the external browser.
- Web-source links and website favicons for supported results.
- Optional web search and page fetching through local tools.
- Image and file attachments; vision support depends on the selected model.
- Voice input and spoken responses through Android speech recognition and text-to-speech services.
- Incognito conversations that are not saved to normal conversation history or agent memory.
- Feedback and retry controls.

### Agent execution

- Configurable agent profiles, model selection, and reasoning settings.
- Multi-step model and tool execution with completed, failed, and cancelled task records.
- Configurable execution safety limit, with presets and a custom maximum from **12 to 100 steps**.
- Deny-by-default local tool permissions with per-tool grants.
- Explicit confirmation for MCP remote tool calls.
- Execution traces for model rounds, tool requests, approvals, and outcomes.
- Notifications for task completion, failure, cancellation, and pending approvals when notification permission is granted.
- Background task processing through an Android foreground service with an ongoing notification and bounded partial wake lock. Swiping Oreshnik away from Recents does not intentionally stop an active task; Android force-stop, process death, device shutdown and system background restrictions can still interrupt it.

Tool availability depends on installed runtime components, device architecture, Android version, permissions, and configuration. A command appearing in a category or command map does not by itself mean its executable is installed.

### Project workspace

- App-private project workspace.
- Direct access to a user-selected project folder through Android's folder access framework.
- File and folder browsing, text editing, and file creation.
- Staged multi-file writes and deletions with per-file review.
- Apply-all confirmation, file snapshot checks, and rollback handling for staged changes.
- Agent access to workspace files through an approved local tool.
- Optional Gradle build tool for supported wrapper tasks in trusted projects.
- Android project workflow tools for creating and editing Kotlin/Java source, manifests, Gradle files and XML resources through the existing workspace tools.
- Read-only Activity layout preview that resolves `setContentView(R.layout...)` or an explicit XML resource and renders common Android widgets inside the existing assistant message card.
- Successful workspace project creation and APK build tasks are indexed in the Artifacts section as project records with a readable summary, workspace folder and discovered APK output paths.

The on-device build runner uses the bundled Android/Bionic OpenJDK 21 runtime and an app-managed Android SDK installed from **Settings → Android build environment**. The installer downloads the official Google Android platform packages 35/36 and Build Tools 36.0.0, verifies each package checksum, safely extracts into private app storage, backs up prior SDK folders before replacement, and verifies the final SDK before enabling builds. The APK build workflow compiles Android/Bionic `aapt`, `aapt2`, `aidl`, `zipalign`, `split-select` and a `javac` launcher for `arm64-v8a` and `x86_64`; the installer replaces Linux-host executables in the official Build Tools package with these Android-native tools. The `javac` launcher runs Eclipse ECJ 3.46.100 against the bundled Android OpenJDK 21 runtime; D8/R8 and apksigner run as Java tools from the official Build Tools JARs. The ECJ compiler is distributed under EPL-2.0. Gradle wrapper downloads and Maven dependencies still require network access (or populated caches). Java/Kotlin Android projects can use tasks such as `assembleDebug`, `bundleDebug`, `lint` and unit tests. The Android NDK's Clang/CMake host executables are not bundled as Android/Bionic programs, so C/C++ `externalNativeBuild`/`ndk-build` projects must use GitHub Actions or another desktop CI build runner; Oreshnik detects and reports this instead of attempting a broken on-device build.

The Activity preview is a lightweight XML-derived rendering, not the Android Studio Layoutlib renderer. It supports common Android layouts/widgets and simple ConstraintLayout anchors, while custom views, Compose-only screens, advanced constraints, runtime data, themes and complex drawable resources may be represented approximately or reported as limitations. Preview tokens are rendered as images inside the normal assistant response card; no new screen is added.

### AI maintenance

- **AI Repair** uses the currently selected provider to analyze local diagnostics after revalidating/re-extracting bundled runtimes, rebuilding the local tool registry, checking saved skills and the generated skill catalogue, reviewing database health, and inspecting the installed APK's package/signing information.
- Skill recovery backs up the original skill payload before repairing malformed individual entries. If the entire skill document is malformed or a backup cannot be created, the original is preserved unchanged.
- **AI Garbage Cleaner** asks the selected provider to review a bounded inventory of temporary cache/code-cache files older than 48 hours. Only the pre-scanned eligible files can be deleted, and the user must confirm. Conversation data, API/MCP credentials, attachments, saved skills, artifacts, projects, bundled runtimes and the installed APK are excluded.
- An installed Android package cannot silently replace itself. AI Repair can diagnose APK signing/integrity metadata and point to a signed release, but installing an update still requires Android's package installer and user approval.

Security assessment commands are enabled by default in the tool-category settings and exposed through the dynamic `workspace_command` tool when packaged and available. This does **not** authorize any scan target: users must explicitly configure authorized domains/IP addresses, and the runtime validates targets before execution.

### Data and persistence

- Room database for conversation sessions, normalized messages, agent task history, and execution events.
- Migration and import support for legacy locally stored data.
- Database health checks and versioned backup/restore.
- Provider API keys stored using Android Keystore-backed encryption.
- Portable database backups exclude API keys and MCP bearer tokens. Credentials are not portable between devices.

### Runtime support

The project currently includes or packages these runtime components:

| Runtime | Integration | Notes |
| --- | --- | --- |
| Python | Ubuntu 24.04 ARM64 userspace via PRoot, bundled in the XAPK OBB | System Python/pip, project virtual environments, subprocesses and APT-managed dependencies; no Chaquopy runtime |
| Node.js | Node.js 26.13.1 / npm 12.2.3 | Android/Bionic ARM64 build |
| PHP | PHP 8.4 Android runtime | ARM64 and x86_64; execution enabled on Android API 28+ |
| Composer | Composer 2.11.3 PHAR | Runs through the embedded PHP runtime |
| Java | OpenJDK 21 Android/Bionic headless runtime | Java execution plus Eclipse ECJ 3.46.100 compiler for Java source files; ARM64 and x86_64 |
| Gradle | Project wrapper integration | Requires a compatible Java/Gradle/Android SDK environment |
| Android SDK | App-managed official platforms 35/36 + Build Tools 36.0.0 | Bionic AAPT/AAPT2/AIDL/zipalign/javac plus ECJ, D8/R8 and apksigner; installed from Settings |

Runtime support is architecture- and Android-version-dependent. The on-device SDK build tools require Android API 30 or newer and a supported `arm64-v8a` or `x86_64` APK. The packaged Node runtime remains ARM64-only. Oreshnik does not require Termux for the runtimes described above. It does not bundle Android NDK Clang/CMake host executables, platform-tools/ADB, emulator images or system images. Do not assume desktop Linux binaries or optional command-line utilities are available on every device.

### Ubuntu Linux runtime and package administration

The Oreshnik XAPK contains the Android APK and the matching Ubuntu ARM64 root filesystem in its OBB expansion payload. A compatible XAPK installer places both together; Oreshnik verifies the OBB checksum and prepares a writable private copy on first launch. No separate Ubuntu download, tool download or manual extraction is required. The bundled filesystem is distributed as data and is not executed directly from shared OBB storage.

Ubuntu 24.04 runs as a user-space environment through PRoot on the Android kernel. It supplies Python 3, pip, virtual environments, the Linux Java runtime required by its CLI tools, development utilities, APK analysis, reverse-engineering and web-scanning tools. JADX, Apktool, Smali/Baksmali, Rizin/Radare2 and the migrated scanners run from Ubuntu rather than duplicate Android command bundles. Existing Android/Bionic Node.js/npm and PHP/Composer integrations, the Android-specific Frida server and essential Android-native integrations remain in the app.

The AI can inspect, search, install and upgrade Ubuntu packages using APT/dpkg and Ubuntu Python packages using pip through the normal workspace command interface. Existing Android Node/npm and PHP/Composer integrations remain available through their current app runtimes. Ubuntu package updates are persistent inside its writable root filesystem and do not require rebuilding the APK. Package-manager operations are serialized; package output and exit status are checked. Destructive operations such as removing or purging packages, autoremove, full distribution upgrades, changing trusted repositories/signing keys, or removing critical dependencies require fresh user approval, including in Unrestricted tool mode. Ubuntu release upgrades and Android OS/kernel upgrades are separate operations and are not performed by a normal `apt upgrade`.

PRoot's root identity is userspace emulation, not Android root. Host-level privileged Android operations continue to use Oreshnik's separate root-permission flow when genuine `su` access is present. The Ubuntu environment does not provide systemd service management or replace the Android kernel.

### Reverse engineering and process inspection

Oreshnik exposes read-only process metadata commands (`proc-maps`, `proc-smaps`, and `proc-status`) for PIDs Android permits the app to inspect. These commands do not read `/proc/<pid>/mem`, modify process memory, patch loaded libraries, or inject code. Android per-process permissions and SELinux restrictions remain authoritative.

## VPN and developer runtimes

Oreshnik can route supported OpenAI-compatible API traffic through a tested app-level HTTP/SOCKS5 proxy. A separate Android VPN mode uses the MIT-licensed Hev SOCKS5 tunnel engine and Android's VpnService consent flow; device-wide mode requires a recently verified SOCKS5 endpoint. Oreshnik traffic is excluded from the tunnel to avoid routing its own proxy connection back into itself. The VPN excludes Oreshnik's own app traffic from its virtual route to avoid a tunnel loop. Public proxy operators are untrusted; use a provider you control or trust.

The workspace bundles the standalone Kotlin 2.4.21 command-line compiler and runner. Use `kotlinc` to compile Kotlin/JVM projects and `kotlin` to run compiled classes or scripts with the bundled OpenJDK 21 runtime.

## Security and permissions

Oreshnik can access project files, external services, and Android device capabilities. Review permissions and targets before enabling these features.

- **API credentials:** provider API keys use Android Keystore-backed encryption. Never commit API keys, access tokens, or private configuration files.
- **Local tools:** tool execution uses per-tool grants and approval checks. Enable only the tools you intend to use.
- **MCP servers:** remote tool calls follow account/global approval rules; sensitive remote actions always require confirmation. Connect only servers you trust.
- **Location and Calendar:** both are read-only, require Android permissions and separate Never/Ask each time/Always consent. Location is requested once per approved call; Calendar reads only event titles, times and optional locations.
- **Root access:** optional. Root commands can make system-level changes; review commands and grant SU access only to a trusted app.
- **Accessibility:** optional and used for explicitly requested device interactions. The user must enable the service in Android settings.
- **Workspace changes:** review staged changes before applying them. Build scripts and project commands can execute code; only run trusted projects.
- **Public proxies:** public proxy endpoints are operated by third parties and must be treated as untrusted. The proxy setting is app-level, not a device-wide VPN.
- **External links:** chat links show a confirmation dialog before launching the external browser.

Oreshnik does not bypass Android permission prompts or user approval requirements.

## Requirements

| Setting | Current value |
| --- | --- |
| Platform | Android |
| Minimum Android version | Android 8.0 (API 26) |
| Target SDK | 35 |
| Compile SDK | 36 |
| Application ID | `com.cndrih.oreshnik` |
| Version | `0.1.1` |
| Main language | Kotlin |
| Java compatibility | Java 17 |
| Configured native ABIs | `arm64-v8a`, `x86_64` |

Some optional runtime features have higher Android-version or architecture requirements, as described above.

## Build from source

### Prerequisites

- Android Studio with Android SDK Platform 36.
- JDK 17.
- Android NDK `30.0.16248370` (the version pinned in `app/build.gradle.kts`).
- Gradle and Android Gradle Plugin versions configured by the project.
- Internet access to resolve Gradle and Maven dependencies on the first build.

### Open in Android Studio

1. Clone or download this repository.
2. Open the project root in Android Studio.
3. Allow Gradle sync and dependency resolution to complete.
4. Select an Android device or emulator running Android 8.0 (API 26) or newer.
5. Run the `app` configuration.

### Build APKs

From the repository root:

```bash
gradle :app:assembleDebug
gradle :app:assembleRelease
```

Build both variants and copy the APKs to the repository root:

```bash
gradle :app:copyApksToProjectRoot
```

Current Gradle copy-task filenames:

- `Oreshnik-debug.apk`
- `Oreshnik-release-unsigned.apk`

Build output locations:

- Debug: `app/build/outputs/apk/debug/app-debug.apk`
- Release: `app/build/outputs/apk/release/app-release-unsigned.apk`

The local Gradle copy task creates the unsigned intermediate `Oreshnik-release-unsigned.apk`. The GitHub Actions release workflow signs it as `Oreshnik-release.apk` and verifies the signature before publishing.

## Continuous integration

GitHub Actions builds Oreshnik on pushes to `main`, pull requests, and manual dispatches. A successful build publishes a **versioned GitHub Release** and marks the newest successful release as the repository's latest release.

Each release includes:
- `Oreshnik-debug.apk` — debug build for testing.
- `Oreshnik-release.apk` — optimized, signed release build.
- `BUILD-INFO.txt` — build number, commit SHA, and build timestamp.
- `SHA256SUMS` — SHA-256 checksums for both APK files.

**Always download from the latest successful release**, not from old APK files or an in-progress Actions run.

- [Download latest Oreshnik APK release](https://github.com/cndrihN/Oreshnik/releases/latest)
- [Direct debug APK download](https://github.com/cndrihN/Oreshnik/releases/latest/download/Oreshnik-debug.apk)
- [Direct signed release APK download](https://github.com/cndrihN/Oreshnik/releases/latest/download/Oreshnik-release.apk)
- [Android build workflow](https://github.com/cndrihN/Oreshnik/actions/workflows/android-build.yml)
- [Workflow run history](https://github.com/cndrihN/Oreshnik/actions)

APK binaries are distributed as release assets rather than committed to Git history. This avoids bloating the source repository with large generated files. Pull-request builds validate compilation but do not publish releases. Failed or cancelled builds never publish APK releases.

## Project structure

A simplified view of the source tree:

```text
.
├── app/
│   └── src/main/
│       ├── java/com/cndrih/oreshnik/
│       │   ├── data/        # Persistence and application data
│       │   ├── tools/       # Agent tools and tool registry
│       │   ├── network/     # Provider and network integrations
│       │   ├── browser/     # In-chat browser
│       │   ├── device/      # Android device integrations
│       │   ├── voice/       # Voice interaction
│       │   └── ui/          # UI and Markdown rendering
│       ├── assets/          # Bundled runtime/tool assets
│       └── AndroidManifest.xml
├── docs/
│   ├── REVIEW.md
│   └── ROADMAP.md
├── .github/
│   └── workflows/           # Android CI
├── build.gradle.kts
├── settings.gradle.kts
└── README.md
```

This tree is abbreviated; package contents may change as development continues.

## Documentation

- [Review notes](docs/REVIEW.md)
- [Development roadmap](docs/ROADMAP.md)
- [Change history](CHANGES.md)

## Project status

Oreshnik is under active development. This README describes the current source and project configuration, but individual capabilities may depend on runtime installation, Android version, hardware architecture, provider behavior, permissions, and CI verification. Not every optional command-line utility or external integration is guaranteed to be available on every device.

## License

This repository includes the [Apache License 2.0](LICENSE). Third-party runtimes, libraries, and bundled tools may have separate licenses and attribution requirements. Consult their respective notices and source projects before redistribution.

---

**Oreshnik** — an Android AI assistant and agent workspace.
