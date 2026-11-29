# Collaborative editing in RustRover

PairSync opens from **View → Tool Windows → PairSync**. Create a session with the default connection preferences, or choose **Join session** and paste the invitation into the field that opens. **Session options** exposes a one-session display name and relay URL override. The gear opens **Settings → Tools → PairSync**. The PairSync status bar widget opens an action menu. The same actions are available in the IDE keymap under PairSync.

The connected tool window has **Session**, **Files**, and **Chat** tabs. Files opens the project manifest as a tree and shows attached documents, workspace operations, byte progress and conflicts. The footer reflects attached document phases and pending updates. Measured relay round-trip time appears after a successful heartbeat.

## Settings and chat

| Category | Defaults and behavior |
| --- | --- |
| Appearance | IDE theme, PairSync accent `#9275ED`, compact spacing, initials avatars on. Six original three-color presets can be edited with a color picker or hex input. |
| Profile | IDE account name or Developer, with an optional local color for your own roster and chat entries. |
| Editor | Presence, cursors, names and selections visible. Cursor thickness 2 logical pixels, selection opacity 25%. |
| Collaboration | Follow shared file switches, preserve existing viewport behavior, and show active files in the roster. Centering the followed caret is optional. |
| Chat | Show timestamps and unread counts. Enter sends, Shift+Enter inserts a newline and Ctrl+Enter also sends. Keep up to 200 messages in memory per session. Notifications and sounds are off. |
| Connection | Loopback `ws://127.0.0.1:8080/ws`, 10-second connection timeout, 5-second request timeout, 15-second heartbeat interval and 5-second heartbeat timeout. |
| Privacy | Publish the active shared editor, caret, selection and focus. Additional project-relative exclusions default to empty. |
| Advanced | Diagnostic logging off. Displays plugin and protocol versions, connection latency and attachment status. |

The preview uses an isolated sample editor. **Apply** saves the draft. **Cancel** discards unapplied changes. Category defaults and full reset also edit the draft. JetBrains controls keep the IDE theme for visual consistency and accessibility. PairSync palettes change local accents and presence colors. Host project exclusions are project-specific. The remaining preferences are local to the IDE installation.

JSON import and export covers appearance and editor controls only. It accepts version 1 of the format and files up to 8 KiB. Import loads a draft after confirmation. Export omits profile and connection information, invitations, conversation data and workspace paths.

Chat messages support plain multiline text up to 4,000 UTF-16 units. The transcript displays messages broadcast by the relay. **Accepted by relay** confirms a send request reached the server. If acceptance is uncertain, the composer keeps the draft. Chat history and unread counts are local to the active session. **Clear local history** affects only your transcript. Optional alerts are generic, rate-limited and emitted while the IDE is inactive.

### Packaged Phase 8 UI exercise

Build the plugin and helper, and start the standalone loopback relay.

```powershell
.\gradlew.bat :plugin:buildPlugin :plugin:sandboxExercise :relay-server:installDist
.\relay-server\build\install\relay-server\bin\relay-server.bat
```

In another terminal, launch the two sandboxes and keep the clipboard available until B joins.

```powershell
$run = Join-Path $env:TEMP ("PairSync-ui-" + [guid]::NewGuid())
powershell -NoProfile -ExecutionPolicy Bypass -File .\plugin\demo.ps1 A -SandboxRoot $run -UiExercise
powershell -NoProfile -ExecutionPolicy Bypass -File .\plugin\demo.ps1 B -SandboxRoot $run -UiExercise
Get-ChildItem $run -File
```

The helper captures the actual disconnected, Session, Files, Chat, unread and settings views. It applies a palette and editor settings and exercises closing the host project. After the first A process has exited, launch A against the same sandbox with `-UiRestart` to verify restoration. The three earlier exercise modes remain available.

Before dynamically disabling or updating PairSync, leave any active session and wait for disconnection. PairSync asks the IDE to defer unloading while an editor or connection still needs session cleanup.

## Share a project

1. In the host’s existing project, open **View → Tool Windows → PairSync** and choose **Create session**. In **Files**, enter optional project-relative files or directories in **Include paths**, separated with `;`. Leaving it empty selects eligible content under the current project root.
2. Choose **Share project**, review the exact on-disk file list, and choose **Publish Manifest**. Copy the invitation for the guest.
3. In the guest IDE, keep an existing project open to host the PairSync window. An unrelated project is sufficient. Join with the invitation and enter or choose a new or empty directory outside open IDE projects. Choose **Initialize workspace**. The destination's parent must exist.
4. Select a source file in the manifest and choose **Open shared file**, or double-click it. Open more files the same way. PairSync subscribes when an available text file opens. The manifest shows each active file's synchronization status and revision. Binary and unsupported text formats transfer as bytes.
5. To propagate a structural change, make it in the host project using RustRover, choose **Review and publish project changes**, and approve the preview. The guest chooses **Apply project changes** after reviewing the new manifest. Close the guest files being moved or removed and preserve any local edits before applying. Save files normally to compare the bytes on disk.
6. Leave the session in the host window to end collaboration. The guest workspace stays on disk.

PairSync opens individual files from the destination in the existing IDE window. Opening or importing the downloaded directory as a separate RustRover project is an explicit IDE action subject to normal project trust. The collaboration session belongs to the window where you joined it.

## Cursors, selections and following

With protocol v5 or newer, PairSync shows each participant's connection state, color and active collaborative file. It marks participants who have no available shared editor and distinguishes an unfocused editor from an unavailable one. In an attached editor, you see remote carets and translucent selections in each split. Overlapping remote selections blend their colors. The first caret displays the participant's name in an inline label. PairSync publishes the primary caret and up to seven secondary carets.

Select a participant and choose **Follow participant** to open their shared file and scroll to their primary caret. **Stop following** ends the action, as does departure or loss of the target's shared editor. Following uses the guest's installed workspace, or files already attached in an explicitly selected single-file session. It waits for the visible history to catch up and preserves the local caret and selection. An unsaved divergent document blocks a follow-triggered attachment. Existing-copy rooms can display an unknown file as **Shared file** until the local user attaches their copy. Older rooms continue to synchronize with their negotiated protocol.

PairSync samples the selected editor every 50 ms (up to 20 updates per second). That interval keeps navigation responsive and coalesces bursts of caret, selection and focus changes. Identical samples reuse their anchors and are sent every five seconds to recover a final state dropped by rate limiting. The client uses one pending outgoing presence value and a bounded incoming map. The relay uses one pending state per remote participant per receiving connection and gives reliable traffic priority. Presence is transient and ends with the session.

### Automated two-process presence exercise

Build the distributable, the optional exercise helper and the relay. Start the relay as described below, then run these commands from the repository root.

```powershell
.\gradlew.bat :plugin:buildPlugin :plugin:sandboxExercise :relay-server:installDist
$run = Join-Path $env:TEMP ("PairSync-presence-" + [guid]::NewGuid())
powershell -NoProfile -ExecutionPolicy Bypass -File .\plugin\demo.ps1 A -SandboxRoot $run -PresenceExercise
powershell -NoProfile -ExecutionPolicy Bypass -File .\plugin\demo.ps1 B -SandboxRoot $run -PresenceExercise
Get-ChildItem $run -File
```

The exercise creates a shared project in two independent IDE processes, drives the follow buttons and verifies the viewport and local caret. It asserts the cursor and selection ranges and saves painted editor images as `B-caret.png` in a dark editor scheme and `A-selection.png` in a light editor scheme. It also exercises an insertion before the cursor, switching active files, stopping follow and session cleanup. Both processes produce a `*-passed` marker on success or a `*-failed` marker with the failing step.

### Project synchronization limits

- Each manifest has at most 384 entries and 32 MiB of file data. Files larger than 4 MiB are omitted. Relative paths are limited to 180 UTF-16 code units and must use names safe on Windows. Collaborative text is restricted to recognized UTF-8 file types up to 96 KiB on disk at publication. The default relay retains 16 CRDT histories per room and the client attaches up to 16 documents at once.
- The scan excludes hidden paths, repository metadata, common dependencies and build outputs, environment and credential filenames, and recognizable private-key markers. It applies common non-negated root `.gitignore` glob rules. It does not read nested ignore files, and the preview is where the host checks the sharing scope and sensitive material that appears under ordinary filenames.
- Initial contents are the host’s saved bytes from the approved scan. Later shared text changes use Automerge. A guest can open a text document first and trigger host initialization. Hosting a file with a previously initialized history will prompt before replacing divergent local contents. Renames preserve document identity when the host VFS or filesystem can identify the move. External moves that cannot be identified appear as removal and creation.
- A guest structural update can apply some safe entries before discovering a conflict. Applied entries are tracked for retry. An occupied destination, case-only rename, path swap, moved or deleted open file, modified deletion candidate, or nonempty removed directory can block the operation. Publish path swaps as separate structural changes. Binary content changes within an existing file ID are reflected in new downloads. Existing workspaces preserve their installed copy.
- Transfers are cancellable and staged beside the destination. Each file is checked against its manifest SHA-256. The relay brokers one pending chunk per guest and keeps no file archive. The loopback relay is intended for local development.

### Automated two-process project exercise

Build the plugin, helper, and relay. Run the relay from a separate terminal with Java on PATH or `JAVA_HOME` set.

```powershell
.\\gradlew.bat :plugin:buildPlugin :plugin:sandboxExercise :relay-server:installDist
.\\relay-server\\build\\install\\relay-server\\bin\\relay-server.bat
```

```powershell
$run = Join-Path $env:TEMP ("PairSync-project-" + [guid]::NewGuid())
powershell -NoProfile -ExecutionPolicy Bypass -File .\\plugin\\demo.ps1 A -SandboxRoot $run -ProjectExercise
powershell -NoProfile -ExecutionPolicy Bypass -File .\\plugin\\demo.ps1 B -SandboxRoot $run -ProjectExercise
Get-ChildItem $run -File
foreach ($path in 'src/main.rs','src/renamed.rs','data.bin') {
    Get-FileHash "$run/A/rust-project/$path", "$run/B/workspace/$path"
}
```

Dismiss any IDE startup dialogs and leave the clipboard available until B joins. Look for `A-passed` and `B-passed`. The helper exercises project sharing, binary and text download, lazy replica creation, concurrent editing in different files and in the same file, history retention across close and rename, and session teardown. The Phase 5 single-file regression exercise is still available below.

## Share selected files from existing copies

The active-file controls also support explicitly selected text files between existing project copies. Both copies must use the same case-sensitive, slash-separated path relative to the project directory. The local relay defaults to `ws://127.0.0.1:8080/ws`.

## Windows demonstration

Use the repository root in PowerShell with a JDK on PATH or in JAVA_HOME. The build uses Java 21 and 25 toolchains. The launcher expects RustRover 2026.3.1 in `$env:LOCALAPPDATA\Programs\RustRover`. Supply `-IdeHome 'C:\path\to\RustRover'` for another installation of the same build.

In terminal 1, build the plugin and start the standalone relay.

```powershell
.\gradlew.bat :plugin:buildPlugin :relay-server:installDist
.\relay-server\build\install\relay-server\bin\relay-server.bat
```

In terminal 2, launch the IDEs.

```powershell
$run = Join-Path $env:TEMP ("PairSync-" + [guid]::NewGuid())
powershell -NoProfile -ExecutionPolicy Bypass -File .\plugin\demo.ps1 A -SandboxRoot $run
powershell -NoProfile -ExecutionPolicy Bypass -File .\plugin\demo.ps1 B -SandboxRoot $run
```

Each launcher installs the built ZIP under its own plugins directory, supplies separate config, system and log paths through a process-specific VM options file, and creates a Rust project with `src/main.rs`. Existing sandbox directories are refused. Complete any first-launch dialogs in each IDE.

1. Open `src/main.rs` in A. Open **View → Tool Windows → PairSync**. Enter a display name and choose **Create session**.
2. Choose **Share active file**. Wait for `src/main.rs — READY (r0)`. Choose **Copy invitation**.
3. In B, open its own `src/main.rs`. Enter another display name in PairSync, paste the invitation, and choose **Join session**. Check the participant list in both windows.
4. Choose **Synchronize active file** in B. If the local contents differ, **Keep Local Contents** ends attachment and preserves the file. **Replace Local Contents** explicitly authorizes the initial replacement.
5. In A, change the value from 1 to 42. Check that B displays 42. Add a comment in B and verify that A displays it.
6. Edit separate lines in both windows close together. Wait for both to show READY at the same revision. Compare the entire source, including both edits.
7. Close and reopen the shared file in B. Edits made by A while B was closed should appear on resubscription after any required confirmation.
8. Choose **Leave session** in A. B should show that the host ended the session. Edit either file and verify that the other no longer changes. Close the sandbox IDEs and use Ctrl+C in terminal 1 to stop the relay.

### Automated two-process exercise

With the relay running, build the optional test plugin and use a fresh directory. The exercise opens the files, operates the collaboration buttons and uses the Windows clipboard for the copied invitation. Keep the clipboard available until B joins. Dismiss IDE startup dialogs if presented. The helper only runs inside the explicitly created exercise projects and ships separately from PairSync.

```powershell
.\gradlew.bat :plugin:buildPlugin :plugin:sandboxExercise
$run = Join-Path $env:TEMP ("PairSync-test-" + [guid]::NewGuid())
powershell -NoProfile -ExecutionPolicy Bypass -File .\plugin\demo.ps1 A -SandboxRoot $run -Exercise
powershell -NoProfile -ExecutionPolicy Bypass -File .\plugin\demo.ps1 B -SandboxRoot $run -Exercise
Get-ChildItem $run -File
```

Look for both `A-passed` and `B-passed` after the run. Each process checks and saves its editor's complete contents at revision 4. B closes and reopens the shared file before A leaves. A `*-failed` file describes an error or timeout. Sandboxes remain available for inspection. Compare the saved files with `Get-FileHash "$run/A/rust-project/src/main.rs","$run/B/rust-project/src/main.rs"`.

The Windows exercise passed on RustRover build 263.7307.313 with separate IDE processes, project copies and a standalone loopback relay. Both saved files had SHA-256 `BFB46FDA1019552DAFF69F6B62D47ECAEE22ABC57C1F162A4604A77674542DA3`. The IDE exercise starts the final pair of edits at a common barrier. The IntelliJ fixture test separately forces a stale displayed revision to verify the concurrent-edit race deterministically.

## Architecture and limits

- The project service owns the socket, invitation, participant model and per-document attachment jobs. Session and view jobs follow the IntelliJ service coroutine scope. Closing the last editor for a file removes its binding and unsubscribes it. Reopening the tracked file subscribes to retained history. The room retains documents until it ends.
- File selection resolves real paths and requires an existing regular file beneath the real project root. Both participants derive the document UUID from the same UTF-8 relative path. This lets a guest explicitly select a file without an extra discovery protocol or a network-supplied filesystem path.
- The host first subscribes. Only a missing document permits initialization, and the relay enforces single genesis. Editing continues locally during loading. The initial comparison uses the current document, including unsaved text, and rechecks it after a confirmation dialog.
- The binding attaches one listener to the platform Document shared by all editor splits. It keeps an Automerge fork of the displayed history. Every local event checks the old range and resulting text, splices the displayed fork at UTF-16 offsets, then merges that exact binary change into the network replica's outbox. A queued repaint cannot redirect an edit to a different character.
- Presence captures native Automerge cursor strings and change heads from the displayed fork. Each receiving split uses the same displayed history and waits until it contains those heads. IntelliJ uses UTF-16 offsets and Automerge uses Unicode code points. The adapter validates and converts boundaries in both directions. Interior cursors use Automerge's default after affinity and deleted anchors use its native lookup behavior. The serialized native end cursor handles EOF and empty files. Positions that cannot be resolved are hidden. Carets use inline inlays and selections use editor-scoped markup below the local selection layer.
- A conflated signal wakes a background flush worker. The session layer sequences updates, detects gaps, reconciles checkpoints and recognizes echoes. Painting a remote revision uses an EDT write command and a common-prefix/suffix replacement. A listener guard suppresses feedback. IntelliJ range markers track unaffected carets and selections. Disjoint changes can span one replacement and move intermediate carets.
- Remote replacements disable undo recording and install a non-undoable boundary. Local undo/redo events synchronize like other edits until a remote replacement invalidates the old offsets. CRDT-aware selective undo across collaborators is outside this milestone.
- The binding accepts editor-generated changes, including paste, indent and formatting. Unsupported Unicode, carriage returns in remote materializations, mismatched state and resource limits stop normal editing synchronization with a status message. Edits in the local document survive detachment. A lost connection ends collaboration. Rejoin and explicitly reconcile differing local text.
- Materializing and restoring complete displayed histories costs CPU on the EDT. Use small text files for this demonstration. Existing outbox, snapshot and relay limits still apply. Invitations remain in memory and are copied on request. Clipboard history is managed by the operating system and IDE.

## Verification commands

```powershell
.\gradlew.bat test :sync-crdt:testJava25 :plugin:buildPlugin
.\gradlew.bat :plugin:verifyPluginProjectConfiguration :plugin:verifyPluginStructure :plugin:verifyPlugin
```

The IntelliJ test binds real IDE documents to two WebSocket clients and a loopback relay. It deliberately keeps an old view displayed while editing it after remote delivery. The optional exercise tests the packaged classloader and independent running IDEs. The Phase 4 suites cover protocol handling, CRDT history, limits, recovery and late subscribers. [CRDT design and limits](../sync-crdt/README.md) · [IntelliJ document API](https://plugins.jetbrains.com/docs/intellij/documents.html) · [IntelliJ threading model](https://plugins.jetbrains.com/docs/intellij/threading-model.html)
