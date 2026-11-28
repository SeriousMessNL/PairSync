# PairSync collaborative text

Two independent clients can edit the same source file concurrently. The host initializes one Automerge history, each client writes with its own actor, and the relay retains the binary changes needed by late subscribers.

## Run it on Windows

From the repository root in PowerShell, with a JDK on `PATH` or in `JAVA_HOME`, run the Gradle wrapper. Gradle uses the Java 21 toolchain for the demo. It starts its own loopback WebSocket relay on an ephemeral port and closes both clients and the relay on exit.

```powershell
.\gradlew.bat :test-support:collaborativeDemo
```

The first client changes a value. The second inserts a print statement. Both edits are staged against the same starting revision before either is transmitted. The demo checks the complete expected source on both clients. A successful run prints the following output.

```text
Host document
fn main() {
    let value = 42;
    println!("{value}");
}

Guest document
fn main() {
    let value = 42;
    println!("{value}");
}

Converged at relay revision 2 with both independent edits.
```

The following command runs the full test suite and repeats the CRDT suite on Java 25.

```powershell
.\gradlew.bat test :sync-crdt:testJava25
```

## Library decision

**PairSync uses `org.automerge:automerge:0.0.9`**. The public Maven Central JVM artifact contains the Rust implementation and covers the major desktop architectures in one JAR. Its Java API exposes transactions, shared text, heads, incremental changes and document save/load. The binding is pre-1.0. The tagged release pins Automerge Rust 0.8.0. The Java artifact declares MIT, and its JVM runtime dependency is SLF4J API 2.0.9 (MIT). The existing relay classpath resolves SLF4J API 2.0.20. The build retains Kotlin 2.4.21, coroutines 1.11.0 and Gradle 9.8.0. End users on the packaged targets need a JVM and an executable native extraction directory. They can run the library without installing Rust, Node or another service. [Published artifact and metadata](https://repo.maven.apache.org/maven2/org/automerge/automerge/0.0.9/) · [Tagged release](https://github.com/automerge/automerge-java/releases/tag/v0.0.9) · [Pinned Rust dependencies](https://github.com/automerge/automerge-java/blob/v0.0.9/rust/Cargo.lock) · [SLF4J license](https://www.slf4j.org/license.html)

| Candidate | Text and binary support | Verification and decision |
| --- | --- | --- |
| Automerge Java 0.0.9, MIT | Concurrent text splices, hash-addressed changes, full history, idempotent merges. Native text offsets count Unicode scalar values. | Before selection, a standalone two-document probe loaded the published JAR on Windows Java 21 and 25, restored common history, exchanged concurrent splices and reapplied a duplicate. The adapter and its tests cover missing dependencies and UTF-16 conversion. [Java API](https://javadoc.io/doc/org.automerge/automerge/0.0.9/) |
| Y-CRDT JNI 0.3.0, Apache-2.0 | Yrs shared text, state vectors, binary differences, full-state updates and update observers. The tested JNI build counted 7 units for `A😀BC`, matching UTF-8 bytes. | A two-client probe using `JniYDoc.encodeDiff` and `applyUpdate` converged on Windows Java 21 and 25, including repeat delivery. The published JNI JAR ships Windows x64, Linux x64 and macOS arm64. Intel macOS and Linux arm64 would need additional native distribution. The separate Panama binding is experimental and requires Java 22+. [Tagged upstream](https://github.com/edpaget/y-crdt-jni/tree/ycrdt-jni/0.3.0) · [Maven artifact](https://repo.maven.apache.org/maven2/net/carcdr/ycrdt-jni/0.3.0/) |
| Ykt, MIT | Kotlin bindings around Yrs. | Upstream marks the project inactive and points to a work-in-progress successor focused on Swift. A maintained desktop JVM distribution, offset contract and classloader behavior could not be verified for Ykt. [Ykt](https://github.com/y-crdt/ykt) · [Successor](https://github.com/y-crdt/y-uniffi) |
| YKS 0.2.20, MIT | Pure Kotlin/JVM on Java 21. Upstream tests UTF-16 Yrs interoperability and documents text edits, V1/V2 updates, snapshots and state vectors. No JNI packaging. | Active tagged release. Its published dependency `dev.yks:yks:0.2.20` requires authenticated GitHub Packages access. Picking it would introduce package credentials into clean contributor builds. Its interoperability results are upstream claims. PairSync did not benchmark it or execute it on Java 25. [Release and installation](https://github.com/hwisu/yks/blob/v0.2.20/README.md) · [License](https://github.com/hwisu/yks/blob/v0.2.20/LICENSE) |
| Yjs4j, MIT in its POM | Java 21 port of Yjs 13.6.29 with shared text, encoding and snapshots. | The April 2026 source release has no binary assets. Its declared `cn.timegap:yjs4j:1.0.0` POM was unavailable on Maven Central. Its core module also brings a logging backend and bridges, which complicate IDE packaging. Desktop runtime and interoperation were not tested. [Tagged source](https://github.com/cat-keeper/yjs4j/releases/tag/13.6.29) · [Module dependencies](https://github.com/cat-keeper/yjs4j/blob/13.6.29/yjs4j/pom.xml) |
| Loro FFI, MIT | Native Loro supports collaborative text, binary updates, snapshots and pending imports. | The maintained FFI project lists Swift, Python, React Native and community C#/Go bindings. A published desktop JVM artifact with the required native targets and loader could not be verified from its distribution. [Upstream FFI targets](https://github.com/loro-dev/loro-ffi) |

The permissive upstream licenses allow redistribution subject to their terms and notices. The project-level license for PairSync still needs confirmation before distribution because this checkout has no top-level license file. The relay depends only on its networking and protocol stack.

## Compatibility and source-file measurements

The selected JAR is 17,234,831 bytes, SHA-256 `7629272a27287b675cd26209cb53ec9aaf4b0e3ecb464fb4df7e7a08b9e24c8e`. It contains Windows x86/x64/arm64, GNU Linux x64/arm64 and macOS x64/arm64 native binaries. Platform support outside the executed configurations below is based on artifact inspection.

| Runtime exercised | Result |
| --- | --- |
| Windows 11 x64, Temurin 21.0.13.1+2 and 25.0.5+8 | Full replica suite including two isolated classloaders, native initialization, Unicode splices and resource cleanup. The full network suite ran on Java 21. |
| Ubuntu 26.04.1 x64 under WSL, Temurin 21.0.13.1+2 | The bundled Linux library loaded. Two isolated adapter loaders independently created, restored and edited replicas. Both the 116,000-unit source check and the real two-WebSocket editing demo converged. |
| RustRover 2026.3.1, build 263.7307.313, Windows x64 JetBrains Runtime 25.0.4.1+1-b635.79 | Two instances of the installed IDE's actual `PluginClassLoader` independently loaded Automerge and the adapter in a headless process. Each created, restored and edited replicas. The probe also verified restoration of the caller's context loader. |

The binding resolves Java types through the calling thread's context classloader. The adapter temporarily installs the loader that owns Automerge for every native operation and restores the caller's loader in a `finally` block. The upstream loader extracts uniquely named libraries. The RustRover probe passed with the IDE providing Kotlin, coroutines and SLF4J. Including a private second SLF4J API in the simulated plugin produced a provider type mismatch and disabled native-library logging. Java 25 emits its native-access warning with default flags. IDE plugin installation, dynamic unloading, macOS, ARM hardware and musl Linux remain unverified. [Upstream loader source](https://github.com/automerge/automerge-java/blob/v0.0.9/lib/src/main/java/org/automerge/LoadLibrary.java) · [JDK native-access changes](https://openjdk.org/jeps/472)

For a local sizing check, two independent replicas used 4,000 copies of the Rust source line `fn calculate() -> i32 { 42 }`, each followed by a newline. The 116,000 UTF-16 units encoded into a 116,165-byte initial snapshot. Inserting four ASCII characters at the midpoint produced a 113-byte incremental update. The following wall-clock times are medians in milliseconds across seven fresh pairs after two warmups. They include the PairSync adapter. Both clients' final text was compared each time.

| Runtime | Create + snapshot | Local insertion | Restore baseline | Apply + materialize remote text |
| --- | ---: | ---: | ---: | ---: |
| Windows x64 Java 21 | 75.71 | 0.41 | 139.57 | 28.77 |
| Windows x64 Java 25 | 74.52 | 0.36 | 139.64 | 27.64 |
| WSL Linux x64 Java 21 | 62.45 | 0.46 | 107.09 | 25.86 |

The adapter materializes a Kotlin string on remote changes and counts code points in the prefix of a local edit. Those costs depend on document length. These observations cover one source file, one machine and a short history. Interactive typing latency over long histories and comparative throughput across libraries remain unmeasured.

## Document model

- `sync-api` defines `TextDocumentFactory`, `TextDocument`, immutable `SyncBytes` and a conflated `StateFlow<TextView>`. Create a document once or restore a snapshot. Local inserts, deletes and replacements return incremental bytes. A no-op returns null. Applying a remote update reports applied, duplicate or waiting for dependencies. Only a local edit returns outbound bytes.
- `sync-crdt` owns the native document. The genesis transaction stores the core document UUID and creates one collaborative text object under the root. Restoring uses a fresh actor with the original text object and history. A replacement of that object or a different document UUID fails validation.
- Editor ranges are half-open UTF-16 indices. The adapter translates valid boundaries and deletion lengths to Unicode code points for `spliceText`. It rejects a split surrogate pair or unpaired surrogate. It preserves newlines, combining sequences and emoji without normalization.
- A network increment is one standard, uncompressed Automerge change chunk (type 1). A PairSync checkpoint concatenates the complete sequence of those chunks in causal order, starting at the unique genesis. This profile supports bounded parsing and independent restoration with the native `applyEncodedChanges` API. PairSync reads the standard checksum, change hash and predecessor hashes for framing and bounded buffering. Automerge interprets and merges every operation. A compressed change or a native `Document.save()` chunk falls outside this wire profile. [Automerge binary format](https://automerge.org/automerge-binary-format-spec/)
- Missing predecessors enter a bounded queue and temporarily block local edits and snapshots. Delivering them drains the queue in causal order. Duplicates preserve the view and local revision. An invalid or oversized transaction leaves the previous accepted history intact. `close()` frees native state and clears the standalone document. A text view's revision is local to that instance. The relay revision is a separate per-document delivery counter.

## Network lifecycle

`sync-session` depends on the sync and transport APIs. Supply a negotiated v3 connection, session ID, document factory and coroutine scope. The manager owns the connection's single incoming collector and passes unrelated events to `onEvent`. The caller owns the socket. This lets the relay, protocol, core and both transport modules operate independently of the native binding.

1. The host calls `initialize(id, source)`. Other clients call `subscribe(id)`. The relay accepts one initialization. A host reopening an existing document can call `subscribe(id, maintainCheckpoints = true)`.
2. A new subscriber registers its local receiver before asking for a snapshot. The relay registers the socket and captures a checkpoint plus all accepted subsequent updates under the same lock. During restoration the client buffers live frames. Under one client lock it skips covered revisions, applies contiguous later frames and switches to live delivery.
3. Local changes become immediately visible in `SharedText.state`. Call `flush()` to submit the outbox. The relay returns an accepted revision and echoes the change to every subscriber. An echo advances delivery tracking and never creates an outbound edit.
4. A revision gap or missing CRDT dependency triggers a fresh subscription. `recover()` rebuilds the accepted replica and deduplicates uncertain local edits by native change hash. It preserves unsent edits for another flush. If accepted history is invalid or still incomplete, the client keeps its last materialized text and reports `RECOVERY_REQUIRED`. A later live delivery schedules another recovery, with at most one automatic recovery in flight per document. The caller can also retry explicitly. Repairing an invalid retained payload requires a trustworthy complete checkpoint from the host.
5. The host periodically checkpoints the relay's accepted history, excluding speculative edits. A racing update causes a revision conflict and leaves the earlier checkpoint and tail intact. `checkpoint()` returns false on that race. A rejected update stays in the client's outbox. After a count-limit rejection, the host can checkpoint and the client can `recover()` and `flush()` again.
6. The observable phases are `OPENING`, `READY`, `LOCAL_CHANGES`, `SENDING`, `RECOVERING`, `RECOVERY_REQUIRED` and `CLOSED`. Unsubscribe, parent cancellation, session end and connection close release native handles. The final session view retains the last visible text and count of unconfirmed edits. Session closure ends the in-memory outbox.

Local defaults per replica are 1,000,000 UTF-16 units, 4 MiB per change, 8 MiB of encoded history, 32,768 changes and 256 direct dependencies per change. Pending predecessors are limited to 64 changes and 512 KiB. Each sync manager opens at most 16 documents, with 64 unconfirmed local edits and a 64-update/2 MiB installation buffer per document. The default checkpoint interval is 32 accepted updates.

The relay defaults to a 256 KiB encoded frame, 256 updates per checkpoint and 8 MiB of retained binary data across rooms. The entire checkpoint plus tail must fit in a single frame. A checkpoint releases relay tail entries but retains complete CRDT history. Binary history, even for a short visible file, can eventually exhaust a byte limit. There is no automatic history truncation, durable offline outbox or restart persistence. CRDT validation and byte limits do not isolate native execution from hostile participants. The development relay assumes trusted local collaborators and uses cleartext loopback WebSockets. [Wire protocol](../protocol/README.md) · [Relay configuration and security](../relay-server/README.md)
