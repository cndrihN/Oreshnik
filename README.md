# Oreshnik

**A native Android AI agent, coding workspace, and device-automation toolkit.**

Oreshnik brings AI model providers, agent orchestration, developer tools, memory, browser access, voice interaction, and Android computer-use capabilities into one Android application. It is designed to run as a standalone app: its Python environment and optional tool runtimes are managed by the app rather than requiring Termux.

> **Project status:** Active development. The repository contains a broad feature set, but some advanced tools depend on device permissions, root access, compatible runtime packs, external services, or hardware support. A registered tool does not guarantee that every underlying executable is already installed or available on every device.

## Contents

- [Highlights](#highlights)
- [AI providers and models](#ai-providers-and-models)
- [Agent engine and tool system](#agent-engine-and-tool-system)
- [Developer workspace](#developer-workspace)
- [Android computer use and device automation](#android-computer-use-and-device-automation)
- [Reverse engineering and security research](#reverse-engineering-and-security-research)
- [Voice, vision, and browser](#voice-vision-and-browser)
- [Memory, skills, and sessions](#memory-skills-and-sessions)
- [Runtime and standalone architecture](#runtime-and-standalone-architecture)
- [Permissions and security](#permissions-and-security)
- [Compatibility](#compatibility)
- [Build from source](#build-from-source)
- [Optional runtime packs](#optional-runtime-packs)
- [Roadmap and suggested improvements](#roadmap-and-suggested-improvements)
- [Contributing](#contributing)
- [Disclaimer](#disclaimer)

## Highlights

- **Multiple AI backends:** NVIDIA, ChatGPT plan integration, OpenRouter, BlueSmind, NaraRouter, Mistral, and configurable OpenAI-compatible endpoints.
- **Online and local inference:** switch between remote providers and an on-device GGUF model runtime.
- **Tool-using agent:** structured tool definitions, a registry, per-tool default/ask/allow/deny policies, hard capability gates, task execution, progress events, and tool collaboration.
- **Coding tools:** workspace file operations, Python execution, interactive line-oriented shell sessions, Git inspection and HTTPS remote operations, offline project templates, and Android/Gradle build integration.
- **Android computer use:** screen inspection, accessibility-driven interactions, bounded repeatable UI-test sequences, and app-private UI regression snapshots with pixel-difference comparison.
- **Voice interaction:** speech UI and an optional always-on wake-word service.
- **Persistent context:** session memory, searchable saved memory, and reusable agent skills.
- **Encrypted backups:** passphrase-protected settings/provider/chat/memory/skills exports using PBKDF2-HMAC-SHA256 and AES-256-GCM.
- **Redacted audit trail:** view and clear app-private JSONL records for tool decisions, outcomes, and durations, with credential redaction.
- **Workspace recovery:** bounded AES-256-GCM encrypted app-private snapshots using an Android Keystore key, authenticated restore, legacy plaintext ZIP migration, and an automatic encrypted pre-restore safety snapshot.
- **Reusable workflows:** saved read-only tool workflows with per-step retries, failure checkpoints, resume, and persistent WorkManager schedules.
- **Provider telemetry:** request counts, token usage, latency, and cost estimates using user-configured per-model rates (no vendor prices are assumed).
- **Extensible runtimes:** app-managed Python and a verified-download mechanism for optional runtime packs.
- **Advanced technical tooling:** database utilities, network inspection, APK/ELF/IL2CPP analysis, Ghidra/IDA-oriented workflows, and authorized security testing tools.

## AI providers and models

The provider layer is managed through a common provider registry.

| Provider / mode | Implementation in this repository |
|---|---|
| NVIDIA | NVIDIA provider and model repository |
| ChatGPT plan | ChatGPT plan authentication and provider integration |
| OpenRouter | OpenRouter provider |
| BlueSmind | BlueSmind provider |
| NaraRouter | NaraRouter provider |
| Mistral | Mistral provider |
| OpenAI-compatible | User-configurable provider profiles with a base URL and API key |
| Local / offline | Offline provider backed by the on-device GGUF runtime |

### Provider management

- Select an active provider and model.
- Store and manage provider credentials in the app's key-management/settings screens.
- Fetch model lists from providers which expose model discovery.
- Detect reasoning-effort support from model metadata, then verify it with a low-cost live probe; compatible providers receive reasoning parameters only for supported models and fall back cleanly when rejected.
- Show live model status separately for online, offline, transient/rate-limited, restricted by credentials/plan, unavailable model IDs, and probing. Probe results are endpoint/key scoped and expire instead of being treated as permanent truth.
- Validate configured provider keys.
- Add and remove OpenAI-compatible API profiles.
- Keep online-provider selection separate from offline execution mode.

Provider availability, model discovery, authentication requirements, rate limits, and supported request features are controlled by each upstream service. Users must supply their own credentials where required.

### Local models

The app includes an Android llama runtime dependency for local GGUF inference. Model weights are **not bundled** in the APK; users must import compatible model files. Local performance depends on device RAM, CPU, model size, quantization, and supported ABI.

## Agent engine and tool system

OreshnikAgent uses a structured agent engine rather than treating every request as a plain chat completion.

The source includes:

- Per-tool policies: use global defaults, ask every time, always allow, or always deny, configurable from the existing expanded tool cards. Explicit deny and disabled top-level capabilities cannot be overridden by an approval dialog; the global ask-before-write safeguard remains active.
- Redacted app-private audit records for tool permission decisions and execution outcomes. API keys, passwords, bearer tokens, and common inline credentials are redacted before storage.
- Agent API client, configuration, task manager, and execution service.
- Tool definitions with names, descriptions, parameters, categories, and permission requirements.
- Tool registry for exposing available capabilities to the model.
- Structured tool results and execution progress.
- Tool collaboration and collaborative analysis helpers.
- Event bus for agent/task events.
- Permission approval, per-tool approval policies, hard capability gates, and workspace-ownership components.
- App-private redacted tool audit records (tool, session, permission outcome, execution result, duration, timestamp).
- Session learning and context retrieval.
- Workspace snapshots: app-private ZIP snapshots exclude build/dependency caches, cap file count and archive size, validate every restore path, and automatically create a safety snapshot before rollback.
- Git operations: local branch list/create/switch/delete, explicit path staging, staged-only commits, patch export, plus HTTPS clone/fetch/pull/push. Persistent shell sessions support start/write/read/stop with bounded output; they are pipe-based rather than a full PTY and require process, workspace-write, and root capability gates because arbitrary commands can modify files or invoke privileged tools. Credentials are supplied per call, never persisted, and force-push is not exposed.
- Offline project templates: Android/Kotlin, Kotlin CLI, Python, Node.js, and PHP API starters; creation is workspace-scoped and never overwrites an existing target.
- Accessibility sequence playback: bounded, step-reported tap, long-press, swipe, text click/input, scroll, focus, global navigation, and wait actions. UI snapshots can be captured, listed, and compared with a bounded pixel-difference report.
- Saved workflow builder: create/list/delete/run read-only inspection workflows, with up to 12 steps, bounded retries, and saved failure checkpoints for resume.
- Persistent workflow scheduling: WorkManager schedules read-only workflows from 15 minutes upward. Background execution requires every tool permission to be pre-approved; network-dependent workflows automatically require a network connection.

### Tool categories represented in the code

The registered tool surface includes the following areas. Availability of individual operations depends on runtime provisioning, Android version, permissions, root status, and the target environment.

| Area | Representative capabilities |
|---|---|
| Files and workspace | List, read, write, search, patch, delete, snapshots, listing, and rollback |
| Python | Execute code and files; manage packages through the app-owned Python runtime |
| Build and languages | Node.js/npm, Java/javac, Gradle, Kotlin compiler, PHP/Composer, Ruby, Clang, Make, and offline project templates |
| Git | Status, diffs, history, branch operations, explicit staging, staged commits, patch export, and HTTPS remotes |
| Android build | Build Android projects using an app-managed Android SDK/JDK/Gradle toolchain |
| Databases | SQLite, JDBC, Microsoft Access/Jet, MDBTools, and Python ODBC workflows |
| System | Process listing/management, installed-app inventory, and process termination |
| Android accessibility | Read screens, click, scroll, focus, invoke global actions, play bounded UI-test sequences, capture/compare UI snapshots |
| Web | Search, crawl, and browser interaction |
| Memory and skills | Search/save/delete memory, inspect memory statistics, list/activate skills, build and schedule read-only workflows |
| Network and traffic | Port scanning, HTTP capture/history/replay, packet capture, and traffic inspection |
| Reverse engineering | APK inspection/patch pipeline, ELF utilities, IL2CPP metadata, Ghidra/IDA-oriented analysis |
| Security research | SQL injection/XSS checks, directory discovery, header checks, sqlmap integration, and exploit-source research |

Some entries are adapters which require a separately provisioned executable or compatible native binary. Do not assume that a command-line tool is present simply because its agent tool is registered.

## Developer workspace

The project includes tools intended to help an agent work with code and project files on the device.

- Workspace file listing, reading, writing, searching, patching, and deletion.
- Python code and script execution through the bundled Python environment.
- Git status, diff, and log operations using JGit.
- Android project build integration with managed build tools.
- Language/runtime adapters for Node.js, npm, Java, javac, Gradle, Kotlin, PHP, Composer, Ruby, Clang, and Make.
- GGUF tensor inspection/editing and quantization tool integrations.
- Database inspection and export utilities for supported formats.

Build and language adapters may require their corresponding runtime pack. See [Optional runtime packs](#optional-runtime-packs).

## Android computer use and device automation

The Android integration includes accessibility and device-action tools.

- Capture or inspect the current screen.
- Tap coordinates or visible text/elements.
- Type text, scroll, swipe, and long-press.
- Navigate back or home and open installed apps.
- Focus UI elements and invoke global accessibility actions.
- Use screen-capture and vision-analysis components as part of agent workflows.
- Send SMS or open application settings through dedicated actions where permissions and platform policy allow.
- Inspect installed apps and process state.
- Optional root-backed device operations on rooted devices.

**Setup required:** Android computer-use actions require the user to enable the app's Accessibility Service. Screen capture, microphone, camera, contacts, notifications, SMS, and other operations require their respective Android permissions or system-granted access. Root-only functions require a rooted device and explicit superuser approval.

### MIUI / HyperOS resilience

The app contains additional components intended to improve long-running accessibility and wake-word service reliability on Xiaomi MIUI/HyperOS devices:

- Accessibility watchdog and keep-alive service.
- Boot-completed receiver.
- Root-assisted battery/PowerKeeper remediation helpers.
- Wake-word diagnostics.

These mechanisms cannot guarantee that MIUI/HyperOS or another Android vendor will keep a background service alive. Autostart, background-start, battery, and microphone restrictions may still need manual configuration.

## Reverse engineering and security research

The codebase contains advanced analysis and testing tools, including:

- APK archive, manifest, resource, DEX, native-library, and signature inspection.
- APK decode/build/sign/install/patch workflow adapters.
- ELF and binary identification/analysis helpers.
- IL2CPP metadata parsing and runtime-resolution helpers.
- Ghidra headless analysis, decompilation, cross-reference, project, annotation, and script adapters.
- IDA-oriented capabilities, analysis, offsets, cross-references, and memory-correlation tools.
- Unity runtime dump helpers.
- HTTP capture, modification, replay, and history tools.
- TCP dump/packet-capture adapters and port scanning.
- Web vulnerability checks and exploit research/source review helpers.

Availability of full Ghidra, IDA, radare2, apktool, sqlmap, packet-capture, and other external tool functionality depends on the relevant runtime pack, license, native compatibility, and device permissions. The presence of an integration does not mean proprietary software is included.

**Use these capabilities only on applications, devices, networks, and systems you own or are explicitly authorized to assess.** Do not use them to bypass access controls, compromise third-party systems, or access data without permission.

## Voice, vision, and browser

### Voice

- Dedicated voice activity and wake-word service.
- Microphone-based interaction where permission is granted.
- Background wake-word diagnostics.
- Foreground-service declarations for long-running microphone use.

Always-on listening can affect battery life and is subject to Android background microphone restrictions. Review the app's microphone permission and wake-word settings before enabling it.

### Vision and screen understanding

- Vision analyzer component for image/screen interpretation.
- Screen-capture manager for supported capture workflows.
- Visual analysis tools integrated with Android computer use.

Vision requests may require a compatible provider/model and network access. Local model vision support depends on the imported model and runtime.

### Browser

- Live browser component and overlay/cursor UI.
- Agent tools for web search, crawling, and browser interaction.
- HTTP networking and page parsing support.

Web access depends on connectivity, target website behavior, and provider/runtime configuration.

## Memory, skills, and sessions

### Memory

- Persistent app database and memory store.
- Search, save, delete, and statistics tools.
- Session learning/context helpers.
- Memory screen for inspecting and managing stored context.

Memory is intended to support continuity across tasks. Users should avoid storing passwords, private keys, or other secrets as general memory.

### Skills

- Skill repository and database-backed skill management.
- Seeded skill catalogue assets plus live Skills.sh community search.
- Import a selected GitHub `SKILL.md` with size/frontmatter validation; community skills are installed disabled for user review.
- Skill listing, editing, deletion, bulk enable/disable, import/export, and activation through agent tools.
- Request-time matching uses names, descriptions, categories, and instruction-body tokens; only the top relevant instructions are injected.
- Imported skill content is treated as untrusted guidance and cannot override app permissions or higher-priority safety rules.

Skills guide the agent's workflow; they do not grant permissions or override tool security checks.

### Sessions and chat

The application includes chat/session models, session adapters, message rendering, attachment request building, and notification helpers. Markdown rendering supports common formatting, tables, links, and strikethrough.

## Runtime and standalone architecture

OreshnikAgent is designed as a **standalone Android application**. It does not require Termux to be installed.

### App-managed components

- Chaquopy-managed CPython 3.12 runtime.
- Python packages declared for the build, including Paramiko, AsyncSSH, Fabric, and smbprotocol.
- Runtime manager and Python runtime integration.
- Runtime catalogue repository and tool-pack installer.
- App-managed Android build toolchain support.
- App-private storage for imported model files and runtime data.

### Optional runtime downloads

The app fetches a remote runtime catalogue and installs optional packs on demand. Downloads are HTTPS-only and verified using SHA-256 before installation, with manifest and archive-path validation. The repository now includes an automated ARM64 pack builder that queries the official Termux main APT repository, verifies its signed InRelease metadata and package-index hash, resolves package dependencies, verifies each downloaded .deb checksum, and records package versions and source checksums in the runtime manifest. The pack is relocated into the app-owned runtime directory and its Termux interpreter prefix is rewritten at install time.

The first published ARM64 pack is available in the [Termux runtime release](https://github.com/casndrih/OreshnikAgent/releases/tag/termux-runtime-packs). It is built from 94 packages in the official signed Termux main repository, with a 51 MB archive, SHA-256 catalogue verification, and a manifest for the available entrypoints and safe relative symlinks. The app downloads it from the Runtime screen and installs it into app-private storage; no Termux app installation is required. Device-level execution still depends on Android ABI, SELinux and the availability of required system interfaces. Tool adapters that need binaries absent from the pack continue to report the runtime as missing.

Runtime archives must contain Android/Bionic-compatible binaries for the target ABI. A normal Linux/glibc executable cannot simply be copied onto Android and expected to run.

## Permissions and security

The manifest declares permissions for capabilities such as internet access, microphone, camera, notifications, wake locks, foreground services, boot completion, contacts, SMS, and package inventory. Android may require runtime prompts, special settings pages, or explicit user action for these features.

Security-related implementation points include:

- Tool permission categories and a permission approval coordinator.
- Workspace ownership guard.
- Root operations routed through a root manager.
- App-private runtime installation and validation.
- HTTPS runtime catalogue and checksum verification.
- Android FileProvider for controlled file sharing.

### Recommended operating practices

1. Grant only the permissions needed for the task.
2. Review tool permission prompts before approving actions.
3. Use root access only when a task genuinely requires it.
4. Keep API keys in the app's credential management rather than source files.
5. Only install runtime packs from trusted release sources.
6. Avoid running untrusted scripts or binaries.
7. Back up important workspace files before automated edits or APK patching.
8. Use network and reverse-engineering tools only with explicit authorization.

## Compatibility

| Requirement | Current project configuration |
|---|---|
| Android | Minimum API 26 (Android 8.0) |
| Compile SDK | Android API 36 |
| Target SDK | Android API 36 |
| Pri
