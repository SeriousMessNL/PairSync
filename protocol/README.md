# PairSync wire protocol

The protocol uses one UTF-8 JSON object per message. A transport defines framing and message size limits. In Kotlin, use `ProtocolCodec.encode` and `ProtocolCodec.decode` with `ProtocolEnvelope`.

## Envelope

| Field | Wire value |
| --- | --- |
| `version` | Required positive 32-bit JSON integer. Bootstrap messages use `1`. Negotiated traffic uses `2` through `6`. |
| `type` | Required case-sensitive message name from the table below. |
| `requestId` | UUID string. The message table specifies when it is required, optional, or forbidden. Omit it when absent. |
| `payload` | Required object containing the message fields. Use `{}` for messages without fields. |

A requester generates a fresh request ID. Its direct response or error echoes that ID. A broadcast has no request ID, even when sent as a result of a request. A caller matches responses by request ID on the same connection and checks the expected response type and session or document scope. The codec checks the envelope rules for each individual message.

## Version negotiation

The client sends `client_handshake` using the bootstrap envelope and offers a nonempty list of distinct positive versions. The server selects the highest common version via `ProtocolVersion.negotiate` and returns it in `server_handshake` using the bootstrap envelope and the original request ID. The client verifies that the selection was offered, then both peers use the selected version. On no overlap, the server sends a correlated `unsupported_version` error in the bootstrap envelope, with its own supported versions, and the connection remains unnegotiated.

V2 introduced invitations and the session lifecycle. V3 adds revisioned document replay, v4 adds project sharing, v5 adds CRDT-relative presence, and v6 adds the shared project name to session responses. A room created with v5 or v6 accepts both versions. The relay stamps each connection's negotiated version on events and replies. Earlier rooms retain their own schemas and reject mismatched versions with `unsupported_version` and their room version. The plugin retries with that version when joining a supported older room.

## Protocol v6 project name

The relay stores the name from the host's `create_session_request` and includes `projectName` in `create_session_response` and `join_session_response` for v6 connections. The fields for v5 and older connections stay as before.

Chat keeps its existing messages and acknowledgement rules. The relay rejects submissions above 4,000 UTF-16 code units with a correlated `resource_limit` error.

## Protocol v5 presence

| Type | Direction | Request ID | Payload fields |
| --- | --- | --- | --- |
| `presence_update` | C → S | Forbidden | `sessionId`, nullable `active` |
| `presence_updated` | S → C | Forbidden | `sessionId`, relay-assigned `participantId`, positive `sequence`, nullable `active` |

The `active` object contains `documentId`, up to 64 unique lowercase SHA-256 change `heads`, one to eight `carets` (primary first), and the boolean `focused`. A caret contains a native Automerge `caret` string and an optional pair of `start` and `end` strings. Each position is `s`, `e`, or a bounded decimal operation counter and hexadecimal actor ID joined by `@`. A leading minus sign denotes Automerge's before affinity. The relay checks the wire shape and the sender's subscription. The receiver checks the basis against its displayed CRDT history and resolves positions against that document. No filesystem paths are sent in presence messages.

An absent active document is represented by `active: null`. The relay generates sequences per participant connection, publishes only changed states, and replays current active states on join. It also clears presence on unsubscribe, manifest removal and departure. A participant record in v5 may include a relay-assigned `colorSlot`, a nonnegative integer preserved across display-name changes. A reconnect creates a new participant identity. Versions 2–4 keep the existing absolute cursor and selection schema. The v5 plugin renders relative presence only.

## Messages

C means client and S means server. Fields are required unless marked optional. Types in parentheses are objects described below.

| Type | Direction | Request ID | Payload fields |
| --- | --- | --- | --- |
| `client_handshake` | C → S | Required | `supportedVersions`, `identity` (user identity) |
| `server_handshake` | S → C | Echo | `selectedVersion` |
| `ping` | Either | Required | Empty |
| `pong` | Either | Echo | Empty |
| `protocol_error` | Either | Optional echo | `code`, `message`, optional `supportedVersions` for `unsupported_version` only |
| `create_session_request` | C → S | Required | `project` (shared project) |
| `create_session_response` | S → C | Echo | `session` (session), `selfId` (the host's participant ID), `invitationToken` |
| `join_session_request` | C → S | Required | `sessionId`, `invitationToken` |
| `join_session_response` | S → C | Echo | `session` (session), `selfId` (participant ID present in the session) |
| `leave_session` | C → S | Required | `sessionId` |
| `participant_joined` | S → C | Forbidden | `sessionId`, `participant` (participant) |
| `participant_left` | S → C | Forbidden | `sessionId`, `participantId` |
| `participant_updated` | S → C | Forbidden | `sessionId`, `participant` (participant) |
| `update_participant` | C → S | Required | `sessionId`, `displayName` (updates the sender) |
| `session_ended` | S → C | Forbidden | `sessionId` |
| `command_acknowledgement` | S → C | Echo | `sessionId` |
| `document_subscribe` | C → S | Required | `sessionId`, `documentId` |
| `document_unsubscribe` | C → S | Required | `sessionId`, `documentId` |
| `document_snapshot` | S → C | Echo | `sessionId`, `documentId`, `payload` (binary). V3 requires `baseRevision` and permits an ordered `updates` array of binary values. |
| `publish_document_snapshot` | C → S | Required | `sessionId`, `documentId`, `payload` (binary). V3 permits `expectedRevision` for host checkpoint replacement. |
| `sync_payload` | Either | Required | `sessionId`, `documentId`, `payload` (binary). V3 delivery from the relay requires `revision`. Clients omit it on submission. |
| `sync_acknowledgement` | Either | Echo | `sessionId`, `documentId`. V3 requires the accepted or delivered `revision`. |
| `cursor_update` | C → S | Forbidden | `sessionId`, `documentId`, `position` |
| `cursor_updated` | S → C | Forbidden | `sessionId`, `documentId`, `participantId`, `position` |
| `selection_update` | C → S | Forbidden | `sessionId`, `documentId`, `selection` (range or null) |
| `selection_updated` | S → C | Forbidden | `sessionId`, `documentId`, `participantId`, `selection` (range or null) |
| `chat_submit` | C → S | Required | `sessionId`, `text` |
| `chat_broadcast` | S → C | Forbidden | `sessionId`, `message` (chat message) |

`command_acknowledgement` answers `leave_session`, `document_unsubscribe`, `update_participant`, and `chat_submit`. `document_snapshot` answers `document_subscribe`. `sync_acknowledgement` answers `publish_document_snapshot` and `sync_payload`. An acknowledgement is scoped to that exchange. A relay that forwards an update starts a separate exchange with its own request ID.

## V3 document history

1. The host publishes a new baseline with `expectedRevision` omitted. The relay accepts this only once per document ID and acknowledges revision zero. A joining client subscribes to this history.
2. The relay captures the current checkpoint and its complete ordered tail and installs the subscription in one registry operation. Tail entry zero belongs to `baseRevision + 1`. An omitted `updates` means an empty tail. The next live frame has revision `baseRevision + updates.size + 1`.
3. Each accepted update increments the per-document relay revision by one. Every subscriber, including the sender, receives the same revision under its own delivery request ID. The submitter also receives a correlated acknowledgement. Relay revisions order delivery. CRDT change hashes identify duplicate edits and causal dependencies.
4. To checkpoint, the host rebuilds exactly the accepted history through revision `r` and publishes it with `expectedRevision = r`. The relay atomically replaces the checkpoint and releases its tail if `r` is still current. A stale checkpoint or repeat initialization receives `revision_conflict`. Recovery is another subscription to the same document.
5. Revisions are nonnegative 32-bit JSON integers. Incremental updates start at one. A full tail, byte budget, frame size limit or exhausted revision counter yields `resource_limit` before accepting a new update. All previously accepted data remains replayable. V2 retains its original host-snapshot and peer-forwarding behavior.

The relay treats both checkpoint and update bytes as opaque. V3 PairSync editing clients use the binary profile in the [CRDT implementation notes](../sync-crdt/README.md).

## Payload conventions

- Identifiers use UUID strings in 8-4-4-4-12 form. Decoding accepts uppercase or lowercase hexadecimal. Encoding emits lowercase.
- Invitations are 43-character URL-safe Base64 strings without padding, generated by the relay from 32 random bytes. They are bearer credentials scoped to one live session.
- Timestamps are ISO-8601 instant strings. Encoding uses UTC with a `Z` suffix and preserves nanosecond precision.
- Opaque binary values use canonical RFC 4648 standard Base64, with padding where required. The empty string encodes zero bytes. The protocol assigns no meaning to decoded snapshot or synchronization bytes.
- User identities contain `id` and `displayName`. Shared projects contain `id` and `name`.
- Participants contain `id`, `displayName`, and `connectionState`. States are `disconnected`, `connecting`, `connected`, `reconnecting`, and `failed`.
- Sessions contain `id`, `projectId`, `hostId`, and a `participants` array. Participant IDs must be unique, and the host must be present.
- Positions are non-negative, zero-based UTF-16 offsets. A selection range contains `start` and `endExclusive`, with `start` at or before `endExclusive`. An explicit `null` clears the selection. Equal offsets describe an empty selection.
- Chat messages contain `id`, `senderId`, `text`, and `sentAt`. Display names, project names, chat text, and error messages must contain a non-whitespace character.

## Decode failures and trust

`ProtocolCodec.decode` throws `ProtocolDecodeException` with a stable error code and a request ID if one could be read and validated. It rejects malformed JSON, nesting deeper than 32 levels, invalid envelope fields, and payloads that violate the schema or core model invariants.

| Decode error | Meaning |
| --- | --- |
| `malformed_message` | Invalid JSON, missing or invalid fields, extra fields in an envelope or payload, or a request ID that violates the message's correlation rules. |
| `unsupported_version` | A well-formed envelope header names an unsupported positive version, or a server handshake selects a locally unsupported positive version. The envelope version is checked before the message type or payload schema. |
| `unknown_message_type` | The envelope uses a supported version but its type is unknown. |

Duplicate object member names cause a `malformed_message` error before a request ID is extracted. This applies at all nesting levels and includes equivalent escaped names.

Applications can also send structured `invalid_request`, `not_authorized`, `session_not_found`, `document_not_found`, `resource_limit`, and `internal_error` errors. V3 adds `revision_conflict`. The transport or server decides whether to reply or close the connection. It should avoid sending error replies to error messages.

The client's handshake identity is a claim. Client-supplied IDs select a requested resource. They convey no membership or authorization. The connection layer is responsible for authentication, allowed message directions, request matching, negotiation state, and authorization for each session and document. Client chat and presence updates omit sender identity. The server derives the participant from the authorized connection and assigns the chat message ID and timestamp when broadcasting.

## Examples

Client handshake and its correlated response

```json
{"version":1,"type":"client_handshake","requestId":"00000000-0000-0000-0000-000000000001","payload":{"supportedVersions":[3,2],"identity":{"id":"00000000-0000-0000-0000-000000000005","displayName":"Alex"}}}
```

```json
{"version":1,"type":"server_handshake","requestId":"00000000-0000-0000-0000-000000000001","payload":{"selectedVersion":3}}
```

Relay delivery of revision 7, with illustrative opaque bytes

```json
{"version":3,"type":"sync_payload","requestId":"00000000-0000-0000-0000-000000000009","payload":{"sessionId":"00000000-0000-0000-0000-000000000006","documentId":"00000000-0000-0000-0000-000000000007","payload":"AAH/gA==","revision":7}}
```


## Protocol v4 project sharing

Version 4 adds project sharing to the version 3 document schema. The relay still negotiates versions 2, 3, and 4. Participants in a room use the same negotiated version.

- `project_manifest_get` returns the current `project_manifest`. Only the room host can send `project_manifest_publish`, with a revision exactly one greater than the current revision. The relay broadcasts `project_manifest_changed`. The sorted manifest uses stable file and optional document IDs. Structural operations appear as additions, moves, and removals between revisions. Retired document IDs lose their relay histories and subscriptions.
- `project_chunk_get` identifies a file, manifest revision, transfer, and aligned byte offset. The relay authorizes the request and issues a host-only `project_chunk_demand` with a ticket. The host's `project_chunk_supply` must match the expected byte count before the relay sends a correlated `project_chunk` reply. The recipient verifies the complete file's SHA-256. Chunks are at most 48 KiB before Base64 encoding. Each guest has at most one outstanding chunk. A manifest advance invalidates outstanding chunk requests.
- `project_transfer_cancel` cancels a guest's outstanding request for the specified transfer ID. Late host replies are discarded. Outstanding requests are also rejected when the session ends. Room membership is bound to the connection.
- `project_document_needed` asks the host to initialize an advertised text document when a guest subscribes before its genesis exists. The guest retries the existing `document_subscribe` request. Manifest publication and chunk routing leave Automerge payloads opaque to the relay.
