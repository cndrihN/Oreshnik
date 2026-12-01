# Oreshnik review notes

## How it was checked
No Kotlin compiler, Gradle or network was available, so nothing was compiled or run on a device. The review was static:
brace/paren balance on all 40 Kotlin files, every `R.drawable/string/color/menu/id/style` reference against `res/`,
cross-file class and member resolution, manifest/FileProvider wiring, and a line-by-line read of the new chat code
(attachments, camera/video, web search, thinking summary, retry, incognito, voice mode). **Run CI before trusting this.**

## Fixed in this zip
| Area | Problem | Fix |
| --- | --- | --- |
| Layout | Composer scrolled away on long chats; no scroll-to-bottom | Composer pinned outside the ScrollView; auto-scroll |
| Replies | No Markdown rendering | `MarkdownRenderer` (headings, emphasis, code, lists, quotes, links, tables) |
| Replies | Text + code block overlapped (children of a FrameLayout card) | Vertical column inside the card |
| Code panel | Highlight regexes never matched keywords/numbers; dark-theme colours on light panel | Rewritten, theme-aware |
| Drawer | Recents list built once, never refreshed | Refreshes on every open |
| Dialogs | Literal `\n` in root/MCP approval dialogs, agent list, provider cards | Real newlines |
| Gradle | `kotlinOptions {}` is removed in recent Kotlin Gradle plugins | `compilerOptions` DSL |

## Verified OK (no change needed)
All resource references resolve; both menus are handled (`action_new_chat` via the else branch); FileProvider authority and
`file_paths.xml` match the camera code; `<queries>` cover speech, TTS and camera; every screen resets the body; web tools are
only sent when the toggle is on; retry, incognito, thumbs and the thinking sheet are wired end to end; androidTest imports resolve.

## Recommended next (not done)
1. **Compile first.** Highest-risk new code: `ui/MarkdownRenderer.kt`, `proseView`/`addMessageContent`, `shell()`/`chat()` composer docking.
2. **Stream replies.** The agent loop uses non-streaming `completeWithTools`; `streamChat` is unused. Claude streams tokens. Add SSE with `tool_calls` delta accumulation.
3. **Survive rotation.** The agent job lives in `lifecycleScope`, so rotating the phone cancels a running task. Move it to a ViewModel or foreground service.
4. **Message list performance.** `chat()` rebuilds every bubble on each update. Move to RecyclerView and update only the changed row; split the 3.6k-line `MainActivity` into per-screen classes.
5. **Backup gap.** Attachments, thumbs feedback and thinking steps live in SharedPreferences (`MessageExtrasStore`), so database export/import loses them. Deleting a chat also leaves files in `filesDir/attachments`; add cleanup. Keys are `role_createdAt`, which can collide.
6. **Web search hardening.** `fetch` checks only the first host, so a redirect to a private address bypasses the check; `execute()` is not cancelled by Stop. DuckDuckGo HTML scraping is brittle: allow a configurable search API (SearXNG, Brave, Tavily).
7. **History hygiene.** "Request error: ..." and "Task stopped by you." are saved as assistant messages and sent back to the model. Filter them from model context.
8. **Modern APIs.** Replace `onActivityResult` with Activity Result contracts (photo picker, TakePicture, CaptureVideo).
9. **Dead code.** `bottomNavigation` is never created; `bottom_nav_menu.xml` and the drawables `ic_artifacts`, `ic_chevron_down`, `ic_new_chat`, `ic_send` are unused. Wire them (an Artifacts panel is a natural Claude feature) or remove.
10. **Claude parity still missing:** streaming, edit-and-resend of a user message, scroll-to-bottom button, artifacts panel, per-message model label.
11. **Toolchain versions** (Kotlin 2.2.21, KSP 2.2.21-2.0.4, Chaquopy 17.2.0, AGP 8.13.2) could not be verified offline; confirm they resolve in CI.
