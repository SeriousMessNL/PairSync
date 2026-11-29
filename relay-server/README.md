# PairSync local relay

The relay is intended for local development and is not ready for public internet exposure. It binds to `127.0.0.1:8080` by default and serves `ws://127.0.0.1:8080/ws`.

## Build and run

From the repository root, with a JDK on `PATH` or set via `JAVA_HOME`, run the application's Java 21 toolchain through the wrapper.

```powershell
.\gradlew.bat :relay-server:run
```

Build a standalone distribution and run it with Java 21 or newer.

```powershell
.\gradlew.bat :relay-server:installDist
.\relay-server\build\install\relay-server\bin\relay-server.bat
```

```sh
./gradlew :relay-server:installDist
./relay-server/build/install/relay-server/bin/relay-server
```

Stop the relay with Ctrl+C. Its shutdown hook closes active sockets. To choose an ephemeral port, set `PAIRSYNC_PORT=0` and use the port printed on startup.

## Two-client demo

For collaborative source editing, run the following from the repository root. The command starts a loopback relay on an ephemeral port, creates two independent clients, checks both edits and closes the relay. The [editing guide](../sync-crdt/README.md) includes the expected output.

```powershell
.\gradlew.bat :test-support:collaborativeDemo
```

For the v2 chat and session demo, leave a standalone relay running and open a second PowerShell terminal at the repository root.

```powershell
.\relay-server\demo.ps1
```

If your PowerShell session disables local scripts and your environment permits running this one, invoke it with `powershell.exe -NoProfile -ExecutionPolicy RemoteSigned -File .\relay-server\demo.ps1`. This setting applies to the demo process.

For a relay on a different local port, pass `-Endpoint 'ws://127.0.0.1:8081/ws'`. The script opens two independent WebSockets, negotiates v2, creates and joins a session with its invitation, checks the join event and chat in both directions, and verifies that the host's departure ends the session. Invitations stay in memory during the demo.

## Configuration

Set environment variables before starting the relay. `RelayConfig` exposes the same settings for embedded use and tests.

| Environment variable | Default | Effect |
| --- | ---: | --- |
| `PAIRSYNC_HOST` | `127.0.0.1` | Bind address |
| `PAIRSYNC_PORT` | `8080` | Bind port, or `0` for an ephemeral port |
| `PAIRSYNC_MAX_CONNECTIONS` | `32` | Admitted WebSocket connections, including pending handshakes |
| `PAIRSYNC_MAX_SESSIONS` | `8` | Live sessions |
| `PAIRSYNC_MAX_PARTICIPANTS` | `8` | Participants per session, including the host |
| `PAIRSYNC_MAX_DOCUMENTS` | `16` | Published documents per session |
| `PAIRSYNC_MAX_SNAPSHOT_BYTES` | `8388608` | Combined bytes of all retained checkpoints and update tails before Base64 encoding |
| `PAIRSYNC_MAX_UPDATES` | `256` | Maximum v3 updates per document since its last checkpoint |
| `PAIRSYNC_MAX_MESSAGE_BYTES` | `262144` | UTF-8 bytes per incoming or outgoing protocol message |
| `PAIRSYNC_QUEUE_CAPACITY` | `16` | Relay outbound queue and Ktor frame queue capacities per connection |
| `PAIRSYNC_MAX_PENDING_SYNC_ACKS` | `32` | Outstanding forwarded updates per recipient |
| `PAIRSYNC_HANDSHAKE_TIMEOUT_MS` | `5000` | Time to send the first application message after upgrade |
| `PAIRSYNC_HEARTBEAT_INTERVAL_MS` | `15000` | Relay WebSocket control ping interval |
| `PAIRSYNC_IO_TIMEOUT_MS` | `5000` | Relay write deadline and control pong timeout |
| `PAIRSYNC_SHUTDOWN_TIMEOUT_MS` | `2000` | Engine shutdown grace period. The engine timeout is twice this value. |

## Connection and session lifecycle

- The client sends a protocol handshake after upgrade and checks the selected version. Client protocol pings and relay WebSocket control pings detect stalled connections. The transport correlates requests by UUID and expected reply scope. Cancellation or expiry stops the caller from waiting. A command already sent can still take effect.
- The relay assigns a participant ID to each connection. A connection can own or join one session at a time. The host receives a session ID and a 256-bit random bearer invitation. The invitation can be reused until the session ends.
- Guest departure removes the membership and its document subscriptions, then emits `participant_left`. A participant can update their own display name, which emits `participant_updated`. Host leave or disconnection ends the session, releases its snapshots and invitation, and emits `session_ended` to guests. The guests remain connected and can create or join another session.
- The host's negotiated protocol version sets the room version. The host publishes an opaque baseline before anyone can subscribe. Subscription enables presence and document traffic within the room. Chat reaches all current members, including its sender.
- In v3 a document starts at revision zero. The relay retains the checkpoint and every accepted incremental update after it. Subscription captures both and registers the socket under one lock. Subsequent increments reach every subscriber, including the submitter. The host can checkpoint the accepted history using a revision compare-and-set. An update that would make the next subscription exceed the frame, count or retained-byte limit receives `resource_limit`. V2 rooms retain only the latest host snapshot.
- A submission acknowledgement confirms relay acceptance. Each forwarded update has a fresh delivery request ID. The receiving transport acknowledges it when queued for the application. Neither acknowledgement establishes persistence or successful editor application.
- Each socket has one ordered writer. Bounded queues apply backpressure to clients, and the relay disconnects recipients that exceed their outbound or unacknowledged-update limits. An application consuming a connection's incoming flow should use a single collector and call `close()` when finished.

## Dependencies and security

The transport API uses Kotlin coroutines 1.11.0 and protocol types. Ktor 3.6.2 with the CIO client and server engines provides coroutine-native WebSockets and configurable bounded frame queues. Kotlinx Serialization 1.13.0 maps typed messages to JSON, and Jackson Core 2.22.4 validates input syntax and detects duplicate members before decoding. See the [wire protocol](../protocol/README.md).

Handshake identities and display names are client claims. Membership is authorized on the server against the connection, and the relay assigns chat authors and timestamps. Invalid directions, malformed envelopes, and unsupported versions are rejected. The relay emits no logs containing message contents or invitation tokens.

The development endpoint uses cleartext WebSockets. Public operation requires TLS, authenticated identities, an explicit authorization and invitation policy, origin validation for browser clients, and admission and rate limiting before WebSocket upgrade. The configured connection cap applies after upgrade. Replay lasts for the lifetime of the room. Host departure or relay restart discards the room. The relay trusts the host to supply a valid checkpoint and forwards subscriber bytes without interpreting CRDT operations. Clients validate their histories and surface recovery failures.


Protocol v4 rooms can keep a bounded project manifest and broker requester-correlated file chunks from the host. The relay keeps its existing in-memory CRDT retention policy. It stores no project file archive. See [protocol v4](../protocol/README.md#protocol-v4-project-sharing).

Protocol v5 rooms keep one current active presence per connection and one pending state per remote participant in each recipient's mailbox. Presence is room-scoped, tied to a subscribed document and sent with the relay-assigned identity and sequence. Late participants receive the room's current active states. The relay admits up to 25 client presence updates per second per connection, with a burst allowance of four. Replacing a pending presence value does not enqueue another durable message. Document, membership and control traffic take priority. See [protocol v5](../protocol/README.md#protocol-v5-presence).

The relay supports v5 and v6 peers in the same room. V6 clients receive the host's shared-project name. Chat submissions are limited to 4,000 UTF-16 units. The relay broadcasts chat live and keeps no transcript.
