# PairSync wire protocol v2

The protocol uses one UTF-8 JSON object per message. A transport defines framing and message size limits. In Kotlin, use `ProtocolCodec.encode` and `ProtocolCodec.decode` with `ProtocolEnvelope`.

## Envelope

| Field | Wire value |
| --- | --- |
| `version` | Required positive 32-bit JSON integer. Bootstrap messages use `1`, and negotiated traffic uses `2`. |
| `type` | Required case-sensitive message name from the table below. |
| `requestId` | UUID string. The message table specifies when it is required, optional, or forbidden. Omit it when absent. |
| `payload` | Required object containing the message fields. Use `{}` for messages without fields. |

A requester generates a fresh request ID. Its direct response or error echoes that ID. A broadcast has no request ID, even when sent as a result of a request. A caller matches responses by request ID on the same connection and checks the expected response type and session or document scope. The codec checks the envelope rules for each individual message.

## Version negotiation

The client sends `client_handshake` using the bootstrap envelope and offers a nonempty list of distinct positive versions. The server selects the highest common version via `ProtocolVersion.negotiate` and returns it in `server_handshake` using the bootstrap envelope and the original request ID. The client verifies that the selection was offered, then both peers use the selected version. On no overlap, the server sends a correlated `unsupported_version` error in the bootstrap envelope, with its own supported versions, and the connection remains unnegotiated.

The relay supports v2 application traffic. V2 adds mandatory invitation tokens and acknowledgement and session lifecycle messages. A v1-only peer receives an unsupported-version error during negotiation. The bootstrap envelope remains available for both handshakes and pre-negotiation errors.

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
| `document_snapshot` | S → C | Echo | `sessionId`, `documentId`, `payload` (binary) |
| `publish_document_snapshot` | C → S | Required | `sessionId`, `documentId`, `payload` (binary) |
| `sync_payload` | Either | Required | `sessionId`, `documentId`, `payload` (binary) |
| `sync_acknowledgement` | Either | Echo | `sessionId`, `documentId` from the acknowledged sync message |
| `cursor_update` | C → S | Forbidden | `sessionId`, `documentId`, `position` |
| `cursor_updated` | S → C | Forbidden | `sessionId`, `documentId`, `participantId`, `position` |
| `selection_update` | C → S | Forbidden | `sessionId`, `documentId`, `selection` (range or null) |
| `selection_updated` | S → C | Forbidden | `sessionId`, `documentId`, `participantId`, `selection` (range or null) |
| `chat_submit` | C → S | Required | `sessionId`, `text` |
| `chat_broadcast` | S → C | Forbidden | `sessionId`, `message` (chat message) |

`command_acknowledgement` answers `leave_session`, `document_unsubscribe`, `update_participant`, and `chat_submit`. `document_snapshot` answers `document_subscribe`. `sync_acknowledgement` answers `publish_document_snapshot` and `sync_payload`. An acknowledgement is scoped to that exchange. A relay that forwards an update starts a separate exchange with its own request ID.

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

Applications can also send structured `invalid_request`, `not_authorized`, `session_not_found`, `document_not_found`, `resource_limit`, and `internal_error` errors. The transport or server decides whether to reply or close the connection. It should avoid sending error replies to error messages.

The client's handshake identity is a claim. Client-supplied IDs select a requested resource. They convey no membership or authorization. The connection layer is responsible for authentication, allowed message directions, request matching, negotiation state, and authorization for each session and document. Client chat and presence updates omit sender identity. The server derives the participant from the authorized connection and assigns the chat message ID and timestamp when broadcasting.

## Examples

Client handshake and its correlated response

```json
{"version":1,"type":"client_handshake","requestId":"00000000-0000-0000-0000-000000000001","payload":{"supportedVersions":[2,1],"identity":{"id":"00000000-0000-0000-0000-000000000005","displayName":"Alex"}}}
```

```json
{"version":1,"type":"server_handshake","requestId":"00000000-0000-0000-0000-000000000001","payload":{"selectedVersion":2}}
```

Opaque synchronization update

```json
{"version":2,"type":"sync_payload","requestId":"00000000-0000-0000-0000-000000000009","payload":{"sessionId":"00000000-0000-0000-0000-000000000006","documentId":"00000000-0000-0000-0000-000000000007","payload":"AAH/gA=="}}
```
