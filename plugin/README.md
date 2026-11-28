# Collaborative editing in RustRover

The plugin shares an explicitly selected text file between existing project copies. Both copies must use the same case-sensitive, slash-separated path relative to the project directory. The local relay defaults to `ws://127.0.0.1:8080/ws`.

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

- The project service owns the socket, invitation, participant model and a single selected file. Session and view jobs follow the IntelliJ service coroutine scope. Switching the shared file or closing its last editor removes its binding and unsubscribes. Reopening the tracked file subscribes to retained history. The room retains documents until it ends.
- File selection resolves real paths and requires an existing regular file beneath the real project root. Both participants derive the document UUID from the same UTF-8 relative path. This lets a guest explicitly select a file without an extra discovery protocol or a network-supplied filesystem path.
- The host first subscribes. Only a missing document permits initialization, and the relay enforces single genesis. Editing continues locally during loading. The initial comparison uses the current document, including unsaved text, and rechecks it after a confirmation dialog.
- The binding attaches one listener to the platform Document shared by all editor splits. It keeps an Automerge fork of the displayed history. Every local event checks the old range and resulting text, splices the displayed fork at UTF-16 offsets, then merges that exact binary change into the network replica's outbox. A queued repaint cannot redirect an edit to a different character.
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

