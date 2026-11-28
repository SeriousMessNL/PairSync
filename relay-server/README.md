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

Leave the relay running and open a second PowerShell terminal at the repository root.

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
| `PAIRSYNC_MAX_SNAPSHOT_BYTES` | `8388608` | Total retained snapshot bytes before Base64 encoding |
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
- The host publishes an opaque snapshot before anyone subscribes to a document. Subscribing returns that snapshot and enables presence and sync traffic for the subscriber. Presence and sync reach subscribed peers in the same session. Chat reaches all current members of the session, including its sender.
- Sync acknowledgements confirm relay processing of the submission. A forwarded update uses a separate request ID, and the client transport acknowledges it when queued for the application. Acknowledgements provide no guarantee of editor application or persistence. The relay retains the latest snapshot supplied by the host and no replay history. A host must refresh the snapshot if late subscribers need a newer baseline.
- Each socket has one ordered writer. Bounded queues apply backpressure to clients, and the relay disconnects recipients that exceed their outbound or unacknowledged-update limits. An application consuming a connection's incoming flow should use a single collector and call `close()` when finished.

## Dependencies and security

The transport API uses Kotlin coroutines 1.11.0 and protocol types. Ktor 3.6.2 with the CIO client and server engines provides coroutine-native WebSockets and configurable bounded frame queues. Kotlinx Serialization 1.13.0 maps typed messages to JSON, and Jackson Core 2.22.4 validates input syntax and detects duplicate members before decoding. See the [wire protocol](../protocol/README.md).

Handshake identities and display names are client claims. Membership is authorized on the server against the connection, and the relay assigns chat authors and timestamps. Invalid directions, malformed envelopes, and unsupported versions are rejected. The relay emits no logs containing message contents or invitation tokens.

The development endpoint uses cleartext WebSockets. Public operation requires TLS, authenticated identities, an explicit authorization and invitation policy, origin validation for browser clients, and admission and rate limiting before WebSocket upgrade. The configured connection cap applies after upgrade. Session state is in memory, and the relay has no reconnect or resume protocol, persistence, document replay, CRDT engine, or editor integration.
