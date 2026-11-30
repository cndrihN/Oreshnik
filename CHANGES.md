# Claude Projects workspace v3 (bottom navigation, Code, Artifacts)

- New Claude-style bottom navigation bar: Chat · Projects · Code · Artifacts. It hides while the keyboard is open and on full-screen viewers. Opening a project chat highlights Projects; tapping Chat from a project chat starts an ordinary chat.
- "Projects" removed from the navigation drawer (Chat, Agents, Sessions, Tools & runtime, Skills & memory, Settings remain).
- Main chat: "Let’s have a think" welcome with a model pill (tap to change model), "Type or hold to talk" composer hint (empty chat) / "Reply or hold to talk" (conversation); the workspace-folder line inside the composer and the disclaimer under it are gone (folder selection lives in the Code tab). A new empty chat shows only the hamburger and the incognito ghost; an empty project chat shows only the project name.
- Code tab = the former Workspace folder: files, search, editor, staged-change review, build/test. The "Workspace folder" row and menu entry were removed from Projects.
- Artifacts tab: pages (HTML/SVG), slide decks, documents (Markdown) and long code files from assistant replies are collected automatically (also from older chats). Search, filter dropdown (All / Pinned / Yours / Shared with you · All types / Design / Docs / Slides / Other), thumbnails, pin, rename, copy, share, "Save to Code folder", go to chat, delete.
- In chats, HTML/SVG/Markdown code blocks become artifact cards (tap = full-screen viewer with Preview / Code toggle; pages run in a sandboxed WebView, links open in the browser). A document icon in the top bar lists the artifacts of the open chat. Incognito artifacts are shown but never stored.

# Projects follow-up
- Automatic project memory: every 3rd message in a project chat the model folds durable facts into the project's memory (toggle + "Refresh from latest chat" in the Memory screen).
- Project context accepts PDF (pdfbox-android) and DOCX (built-in zip/XML reader) as well as text/code; scanned PDFs are rejected with a message.
- Conversations keep up to 500 messages (was 100); only the newest ~200k characters are sent to the model.

# Claude-style Projects (workspace UI update)

- Project workspace replaced by Claude-style Projects: project list (search, pinned first, archive), "New project" bottom sheet, project detail with Context (text files: upload or create), Custom instructions, Memory and Chats, floating "New chat" button, overflow menu (Pin, Edit details, Archive, Delete).
- Project chats: "How can I help with <project>?" welcome, back arrow + "Project / Chat" breadcrumb, overflow menu (Pin, Share, Rename, Conversation outline, Change project, Remove from project, Delete).
- Project instructions, context files and memory are injected into the system prompt of chats inside that project (context capped at 60k chars). "Use account memory" off skips the agent memory for project chats.
- The old file browser/editor/build/review tools are unchanged and now live under "Workspace folder" inside each project (also in the Projects overflow menu).
- Drawer item renamed "Projects"; chat "+ > Add to project" now assigns the current chat to a project.

# Oreshnik UI + multimodal update (v5)

UI
- Cards: no border, 0dp elevation, same white surface as the chat input card (composer is now 1dp, no border).
- Accent: light green -> blue (#8AB4F8 fills, #1E6FD9 text/icons; dark variants #9CC2FF). Code-syntax string colour unchanged.
- Composer card shadow 3dp -> 1dp.
- Code/table blocks: text "Copy table"/"Copy code" button replaced by a copy icon.
- MCP: seeded default connectors (GitHub, Gmail, Google Drive, LinkedIn, Composio, Dropbox, Figma), disabled by default; connector details screen; fixed bearer token not being saved.
- Settings: 3 cards (General, Provider, Device & data). Inputs live inside cards; Save/Test/Discover are icons or overflow menu items.
- Tools: one card with status chips + overflow menu. Tools are ON by default (switch individual tools off via menu). Device Use, root and MCP calls still ask each time.
- Skills: no per-skill enable toggle (all enabled), compact rows with icon actions, paged 40/page, add via + icon.
- Agents, Sessions, Provider profiles, MCP, Workspace: single cards, compact rows, icon buttons, overflow menus.

Multimodal
- network/ModelCapabilities.kt: auto-detects vision/audio from the model id, overridable (Auto/On/Off) in Settings.
- Text-only models (e.g. nvidia/nemotron-3-ultra) get plain string content, never image_url/input_audio parts.
- If a server still answers "multimodal processing is not enabled", the request is retried once as text and a note is shown.
- Audio attachments (wav/mp3, <=20 MB) are sent as input_audio to audio-capable models; new "Audio" tile in the + sheet.

# UI polish (30 November 2026)

- Reduced overflow-menu width, row height, padding and shadow across Sessions, Projects and Artifacts filters.
- Reduced the About dialog app icon size and enforced the configured dialog surface tint.
- Aligned the custom agent-step-limit description and input in one padded column.
- Changed the Create Project focused-field outline to blue and reserved navigation/keyboard inset space so the bottom action remains visible.
- Slightly reduced the Projects "New project" floating action button.
- Removed the chat composer border while keeping the composer flat with zero elevation.

# Incognito icon states (30 November 2026)

- Added the supplied filled ghost icon for active Incognito mode and the supplied outlined ghost icon when Incognito is inactive.
- The toolbar action switches icons immediately with the mode; both use the normal theme-aware text color in light and dark themes.
- The empty Incognito welcome illustration uses the filled active icon as well.

# App logo refresh (30 November 2026)

- Replaced the Oreshnik adaptive launcher foreground with the supplied Remix mark, rendered in near-black on the existing pure-white background.
- Updated the adaptive launcher monochrome mask to the same mark; both standard and round launcher resources continue to reference the shared adaptive icon layers.
- Added a standalone vector logo for app UI use and replaced the custom splash-screen starburst with the new mark on a white rounded tile.
- The About screen uses the launcher resource, so it automatically displays the refreshed application logo.
