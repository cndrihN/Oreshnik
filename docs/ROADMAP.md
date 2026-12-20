# Oreshnik roadmap

## Implemented foundation
- Native Kotlin Android app with classic Material Components / Material Design 2.
- Cobalt-blue palette and DayNight light/dark theme.
- OpenAI-compatible model discovery, fallback model IDs, and streaming chat completions.
- API-key encryption using Android Keystore (AES-GCM).
- Local conversation persistence, session search, JSON import/export, and bounded task-run history.
- Selectable reasoning-effort request parameter.
- Chat, Agent Hub, Sessions, Tools & Runtime, Skills, and Settings destinations.
- Extensible tool contract and registry with deny-by-default, per-tool permission grants.
- Local skill catalogue and persistent agent profiles.
- MCP HTTP server profiles, connection flow, remote tool discovery, and explicit per-call confirmation.
- On-device Location and Calendar readers with Android runtime-permission checks, per-connector Never/Ask/Always consent, one-shot location reads, and read-only bounded calendar queries.
- Optional root (SU) integration with command confirmation.
- Interactive in-chat browser panel and device-use accessibility service.
- R8 release shrinking/optimization/obfuscation, resource shrinking, and core-library desugaring.
- Cancellable single-task execution, stop control, and persistent completed/failed/cancelled task activity.
- OkHttp calls are tied to coroutine cancellation; app restarts recover orphaned Running task records.
- Persisted, bounded agent execution timeline (model rounds, tool requests and outcomes) with an in-app trace viewer; tool output is not duplicated into trace events.
- Provider profiles: separate base URLs, model IDs, fallback lists and reasoning settings, with API credentials encrypted independently per profile.
- Room storage foundation added for conversation sessions and task history, including an idempotent transactional import of legacy SharedPreferences JSON. Phase 1 keeps the legacy stores intact as a recovery source; next step is switching reads/writes to Room behind repositories.
- Added ordered, transactional Room write-through for every conversation and task-history mutation. SharedPreferences remain the synchronous UI read cache for compatibility; the next storage milestone replaces those reads with asynchronous Room repository reads.
- Switched conversation history, history search, task activity and execution traces to asynchronous Room reads on IO dispatchers. Room reads wait for queued write-through operations; SharedPreferences remain a compatibility cache for synchronous active-session operations until the remaining UI flows are migrated.
- CI builds debug and optimized release APK variants and publishes consistently named `Oreshnik-debug.apk` and signed `Oreshnik-release.apk` assets with SHA-256 checksums.
- MCP tool calls can recover an expired HTTP session once by renegotiating the session; retry is limited to HTTP 404/410 or explicit expired-session errors.
- MCP Streamable HTTP requests are coroutine-cancellable; tools/list follows cursor pagination with a 32-page safety limit, rejects duplicate/empty tool names, and parses plain JSON or multi-line SSE data events.
- MCP initialization persists the negotiated protocol version per server and reuses it for later tool calls; instrumentation tests cover required fields, nested object/array schemas, types, enums, patterns and numeric/string bounds.
- Provider diagnostics now test a real minimal chat completion after model discovery and report whether the configured reasoning parameter is accepted; unsupported reasoning parameters are retried without that parameter.
- The in-chat browser agent can extract page text, links and form structure for the model while deliberately excluding entered field values.
- Added bounded, per-agent user-managed persistent memory notes. Notes are encrypted at rest with an Android Keystore AES-GCM key, can be edited/cleared independently per agent and are injected as context rather than higher-priority instructions.

## Next milestones
1. Extend provider capability detection to provider-specific parameter families and model capability metadata; add compatibility tests against real endpoints.
2. Complete MCP lifecycle notifications and capability negotiation, add MCP resources/prompts support, and validate against real MCP servers.
3. Add safer runtime adapters, execution isolation, detailed audit history, and cancellation controls.
4. Move conversation, agent, skill, and approval data to Room with migrations and robust search.
5. Add prompt templates, agent-memory/skill export-import coverage, broader automated tests, and a signed release pipeline.
6. Continue refining adaptive layouts, accessibility, tablet/landscape behavior, and Material icon coverage.
7. If a separate installable plugin platform is required, design it as a distinct signed-manifest and permissioned extension system; the current app supports MCP remote connectors and compiled-in local tools, not arbitrary plugin packages.

## Compatibility and safety
Services differ. The reasoning-effort field is sent only when the selected setting is not none; some providers may reject it. Model discovery and chat use /v1/models and /v1/chat/completions.
Tool execution is denied unless a user has explicitly granted the registered tool. Remote MCP tool calls require an explicit confirmation and may send arguments to the configured server. Root commands require root access to be enabled and are presented for user confirmation. Browser and device-use permissions remain subject to Android system controls.

- Moved the agent execution journal to Room-primary suspend operations for run creation, event append, terminal status, interrupted-run recovery and clearing finished runs. Cancellation persistence executes in a non-cancellable section so stopping a task does not discard its final status.

- Moved conversation initialization and active-session persistence to Room-primary suspend operations. Session create/open/rename/clear/delete/import and message saves now commit to Room first; the SharedPreferences snapshot is refreshed only after a successful Room transaction for compatibility with remaining synchronous UI/export paths.
- Added Room schema version 2 with a normalized conversation message table, foreign-key cascade deletion, ordered message indexes and a 1-to-2 migration. Legacy session payloads are backfilled transactionally; list/open reads now reconstruct messages from normalized Room rows while JSON remains available for recovery.
- Added versioned database backup/restore (`aicn.database-backup` v1). Export includes sessions, normalized messages and task history, excludes credentials, and carries a SHA-256 integrity digest. Restore validates the entire file and record relationships before a single transactional replacement. Settings provides Android document-picker controls.
- Added read-only database diagnostics for SQLite quick-check, foreign-key violations, schema version, record counts and legacy-import state. Restore flushes pending Room writes before replacing records, and single-conversation export now reads the latest session from Room.
- Enabled Room schema export and added emulator instrumentation coverage for v1→v2 migration, backup round-trip, invalid digest safety, and message cascade deletion. CI executes storage tests before building and publishing debug/release APKs.


## Agent capabilities (active development)

- Implemented a sandboxed project workspace tool for listing, reading, writing, creating directories and deleting empty paths within the app-specific workspace. Absolute paths and traversal outside the workspace are rejected; operations are size-limited and require tool approval.
- Added fenced-code rendering in assistant messages with language labels, horizontal scrolling, selectable text, lightweight syntax highlighting and copy-code actions.


## Coding workspace

- Added a navigation-drawer project explorer for the agent's private workspace.
- Added a monospaced file editor, nested file creation, project-wide search, unified diff previews, a 1 MB editor limit, path confinement, concurrent-edit detection and backup-assisted replacement.
- Added staged multi-file writes/deletions, per-file previews, explicit apply/discard controls, SHA-256 conflict checks and rollback on apply failure.
- Added an opt-in workspace Gradle runner with a fixed task allow-list, per-tool permission, a 180-second timeout and bounded output. Device builds remain dependent on Java/Gradle/Android SDK availability; CI remains the authoritative APK build.


## Professional skills library
- Added an offline deterministic catalogue of exactly 10,000 professional workflow skills across 20 disciplines, generated on demand rather than bundled as a large asset.
- Skills catalogue supports text search, discipline filtering and paged browsing; users explicitly add catalogue entries to their personal skills library.
- Added RFC 4180 CSV import/export with quoted multiline instructions, duplicate-ID update semantics, required-column validation, UTF-8 document picker support, 20 MiB character and 10,000-row safety limits.
- Saved skills now retain their category; CSV includes id, name, description, instructions, category, enabled and updatedAt.

- CSV export now includes a dedicated streaming-by-page action for the complete 10,000-entry professional catalogue, in addition to exporting the user's selected/custom skill library. CSV import enforces the same 10,000-row and 20 MiB character limits with storage safeguards.
