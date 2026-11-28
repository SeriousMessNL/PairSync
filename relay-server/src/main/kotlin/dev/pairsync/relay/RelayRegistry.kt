package dev.pairsync.relay

import dev.pairsync.core.model.*
import dev.pairsync.protocol.*
import io.ktor.websocket.CloseReason
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.channels.Channel

internal class RelayPeer(capacity: Int) {
    val outgoing = Channel<ByteArray>(capacity)
    val participantId = ParticipantId.generate()
    var displayName = ""
    var version: Int? = null
    var sessionId: SessionId? = null
    val subscriptions = mutableSetOf<DocumentId>()
    val pendingSyncAcks = mutableMapOf<RequestId, DocumentId>()

    @Volatile
    var closing: CloseReason? = null
        private set

    // Only the registry calls this, while holding its state lock.
    fun finish(code: CloseReason.Codes, reason: String) {
        if (closing == null) {
            closing = CloseReason(code, reason)
            outgoing.close()
        }
    }
}

internal data class RelayCounts(val connections: Int, val sessions: Int, val snapshotBytes: Long)

/** Registry transitions and queue insertions share one lock, so peers see events in state order. */
internal class RelayRegistry(private val config: RelayConfig) {
    private class Room(var session: Session, val invitation: InvitationToken, val peers: MutableSet<RelayPeer>) {
        val snapshots = mutableMapOf<DocumentId, BinaryPayload>()
    }

    private val connections = mutableSetOf<RelayPeer>()
    private val rooms = mutableMapOf<SessionId, Room>()
    private val random = SecureRandom()
    private var retainedBytes = 0L
    private var stopping = false

    @Synchronized
    fun counts() = RelayCounts(connections.size, rooms.size, retainedBytes)

    @Synchronized
    fun open(): RelayPeer? {
        if (stopping || connections.size >= config.maxConnections) return null
        return RelayPeer(config.queueCapacity).also { connections.add(it) }
    }

    @Synchronized
    fun shutdown() {
        stopping = true
        connections.forEach { it.finish(CloseReason.Codes.GOING_AWAY, "Relay shutting down") }
    }

    @Synchronized
    fun disconnect(peer: RelayPeer) {
        peer.finish(CloseReason.Codes.NORMAL, "")
        if (!connections.remove(peer)) return
        val room = rooms[peer.sessionId]
        if (room != null) leave(peer, room, null)
    }

    @Synchronized
    fun rejectFrame(peer: RelayPeer, code: CloseReason.Codes, reason: String) {
        peer.finish(code, reason)
    }

    @Synchronized
    fun decodeFailure(peer: RelayPeer, failure: ProtocolDecodeException) {
        reject(peer, failure.requestId, failure.code)
        peer.finish(CloseReason.Codes.VIOLATED_POLICY, "Invalid protocol message")
    }

    @Synchronized
    fun receive(peer: RelayPeer, envelope: ProtocolEnvelope) {
        if (peer.closing != null) return
        val (message, id, version) = envelope
        if (peer.version == null) {
            if (message is ClientHandshake && version == ProtocolVersion.BOOTSTRAP) {
                handshake(peer, message, checkNotNull(id))
            } else {
                reject(peer, id, ProtocolErrorCode.INVALID_REQUEST)
                peer.finish(CloseReason.Codes.VIOLATED_POLICY, "Handshake required")
            }
            return
        }
        if (version != peer.version) {
            reject(peer, id, ProtocolErrorCode.UNSUPPORTED_VERSION)
            peer.finish(CloseReason.Codes.VIOLATED_POLICY, "Unexpected protocol version")
            return
        }
        when (message) {
            Ping -> send(peer, Pong, id)
            is CreateSessionRequest -> create(peer, message, checkNotNull(id))
            is JoinSessionRequest -> join(peer, message, checkNotNull(id))
            is LeaveSession -> inRoom(peer, message.sessionId, id) { leave(peer, it, id) }
            is UpdateParticipant -> inRoom(peer, message.sessionId, id) { update(peer, it, message, checkNotNull(id)) }
            is ChatSubmit -> inRoom(peer, message.sessionId, id) { chat(peer, it, message, checkNotNull(id)) }
            is PublishDocumentSnapshot -> inRoom(peer, message.sessionId, id) {
                publishSnapshot(peer, it, message, checkNotNull(id))
            }
            is DocumentSubscribe -> inRoom(peer, message.sessionId, id) { subscribe(peer, it, message, checkNotNull(id)) }
            is DocumentUnsubscribe -> inRoom(peer, message.sessionId, id) {
                peer.subscriptions.remove(message.documentId)
                peer.pendingSyncAcks.values.removeAll { doc -> doc == message.documentId }
                send(peer, CommandAcknowledgement(message.sessionId), id)
            }
            is SyncPayload -> inRoom(peer, message.sessionId, id) { sync(peer, it, message, checkNotNull(id)) }
            is SyncAcknowledgement -> inRoom(peer, message.sessionId, id) {
                if (peer.pendingSyncAcks[id] == message.documentId) peer.pendingSyncAcks.remove(id)
            }
            is CursorUpdate -> inRoom(peer, message.sessionId, null) {
                presence(peer, it, message.documentId, CursorUpdated(
                    message.sessionId, message.documentId, peer.participantId, message.position,
                ))
            }
            is SelectionUpdate -> inRoom(peer, message.sessionId, null) {
                presence(peer, it, message.documentId, SelectionUpdated(
                    message.sessionId, message.documentId, peer.participantId, message.selection,
                ))
            }
            is ProtocolError -> peer.finish(CloseReason.Codes.VIOLATED_POLICY, "Unexpected protocol error")
            else -> {
                reject(peer, id, ProtocolErrorCode.INVALID_REQUEST)
                peer.finish(CloseReason.Codes.VIOLATED_POLICY, "Invalid message direction")
            }
        }
    }

    private fun handshake(peer: RelayPeer, message: ClientHandshake, id: RequestId) {
        val selected = ProtocolVersion.negotiate(message.supportedVersions)
        if (selected == null || message.identity.displayName.length > MAX_NAME_LENGTH) {
            reject(peer, id, if (selected == null) ProtocolErrorCode.UNSUPPORTED_VERSION else ProtocolErrorCode.INVALID_REQUEST)
            peer.finish(CloseReason.Codes.VIOLATED_POLICY, "Handshake rejected")
            return
        }
        // The reported user ID is a claim and is irrelevant to relay membership.
        peer.displayName = message.identity.displayName
        if (send(peer, ServerHandshake(selected), id)) peer.version = selected
    }

    private fun create(peer: RelayPeer, message: CreateSessionRequest, id: RequestId) {
        if (peer.sessionId != null || message.project.name.length > MAX_NAME_LENGTH) {
            return reject(peer, id, ProtocolErrorCode.INVALID_REQUEST)
        }
        if (rooms.size >= config.maxSessions) return reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)
        val host = participant(peer)
        val session = Session(SessionId.generate(), message.project.id, host.id, mapOf(host.id to host))
        val token = InvitationToken(Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes)))
        if (send(peer, CreateSessionResponse(session, host.id, token), id)) {
            rooms[session.id] = Room(session, token, mutableSetOf(peer))
            peer.sessionId = session.id
        } else if (peer.closing == null) reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)
    }

    private fun join(peer: RelayPeer, message: JoinSessionRequest, id: RequestId) {
        if (peer.sessionId != null) return reject(peer, id, ProtocolErrorCode.INVALID_REQUEST)
        val room = rooms[message.sessionId]
        if (room == null || !MessageDigest.isEqual(
                room.invitation.value.encodeToByteArray(), message.invitationToken.value.encodeToByteArray(),
            )
        ) return reject(peer, id, ProtocolErrorCode.NOT_AUTHORIZED)
        if (room.peers.size >= config.maxParticipantsPerSession) return reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)

        val guest = participant(peer)
        val updated = room.session.addParticipant(guest)
        if (!send(peer, JoinSessionResponse(updated, guest.id), id)) {
            if (peer.closing == null) reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)
            return
        }
        room.session = updated
        broadcast(room, ParticipantJoined(updated.id, guest), except = peer)
        room.peers.add(peer)
        peer.sessionId = updated.id
    }

    private fun leave(peer: RelayPeer, room: Room, id: RequestId?) {
        val sessionId = room.session.id
        if (id != null) send(peer, CommandAcknowledgement(sessionId), id)
        clearMembership(peer)
        room.peers.remove(peer)
        if (room.session.isHost(peer.participantId)) {
            rooms.remove(sessionId)
            retainedBytes -= room.snapshots.values.sumOf { it.byteSize.toLong() }
            broadcast(room, SessionEnded(sessionId))
            room.peers.forEach(::clearMembership)
        } else {
            room.session = room.session.removeParticipant(peer.participantId)
            broadcast(room, ParticipantLeft(sessionId, peer.participantId))
        }
    }

    private fun clearMembership(peer: RelayPeer) {
        peer.sessionId = null
        peer.subscriptions.clear()
        peer.pendingSyncAcks.clear()
    }

    private fun update(peer: RelayPeer, room: Room, message: UpdateParticipant, id: RequestId) {
        if (message.displayName.length > MAX_NAME_LENGTH) return reject(peer, id, ProtocolErrorCode.INVALID_REQUEST)
        val updated = participant(peer).copy(displayName = message.displayName)
        if (!broadcast(room, ParticipantUpdated(room.session.id, updated))) {
            return reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)
        }
        peer.displayName = updated.displayName
        room.session = room.session.updateParticipant(updated)
        send(peer, CommandAcknowledgement(room.session.id), id)
    }

    private fun chat(peer: RelayPeer, room: Room, message: ChatSubmit, id: RequestId) {
        val chat = ChatMessage(ChatMessageId.generate(), peer.participantId, message.text, Instant.now())
        if (!broadcast(room, ChatBroadcast(room.session.id, chat))) return reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)
        send(peer, CommandAcknowledgement(room.session.id), id)
    }

    private fun publishSnapshot(peer: RelayPeer, room: Room, message: PublishDocumentSnapshot, id: RequestId) {
        if (!room.session.isHost(peer.participantId)) return reject(peer, id, ProtocolErrorCode.NOT_AUTHORIZED)
        val old = room.snapshots[message.documentId]
        val total = retainedBytes - (old?.byteSize ?: 0) + message.payload.byteSize
        if (total > config.maxRetainedSnapshotBytes ||
            (old == null && room.snapshots.size >= config.maxDocumentsPerSession)
        ) return reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)
        room.snapshots[message.documentId] = message.payload
        retainedBytes = total
        send(peer, SyncAcknowledgement(message.sessionId, message.documentId), id)
    }

    private fun subscribe(peer: RelayPeer, room: Room, message: DocumentSubscribe, id: RequestId) {
        val snapshot = room.snapshots[message.documentId]
            ?: return reject(peer, id, ProtocolErrorCode.DOCUMENT_NOT_FOUND)
        if (send(peer, DocumentSnapshot(message.sessionId, message.documentId, snapshot), id)) {
            peer.subscriptions.add(message.documentId)
        } else if (peer.closing == null) reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)
    }

    private fun sync(peer: RelayPeer, room: Room, message: SyncPayload, id: RequestId) {
        if (message.documentId !in peer.subscriptions) return reject(peer, id, ProtocolErrorCode.NOT_AUTHORIZED)
        for (recipient in room.peers) {
            if (recipient == peer || recipient.closing != null || message.documentId !in recipient.subscriptions) continue
            if (recipient.pendingSyncAcks.size >= config.maxPendingSyncAcks) {
                recipient.finish(CloseReason.Codes.VIOLATED_POLICY, "Sync acknowledgement limit")
                continue
            }
            val forwardId = RequestId.generate()
            if (send(recipient, message, forwardId)) recipient.pendingSyncAcks[forwardId] = message.documentId
        }
        send(peer, SyncAcknowledgement(message.sessionId, message.documentId), id)
    }

    private fun presence(peer: RelayPeer, room: Room, documentId: DocumentId, message: ProtocolMessage) {
        if (documentId !in peer.subscriptions) return reject(peer, null, ProtocolErrorCode.NOT_AUTHORIZED)
        if (!broadcast(room, message, except = peer, documentId = documentId)) {
            reject(peer, null, ProtocolErrorCode.RESOURCE_LIMIT)
        }
    }

    private inline fun inRoom(peer: RelayPeer, sessionId: SessionId, id: RequestId?, action: (Room) -> Unit) {
        val room = rooms[sessionId]
        if (peer.sessionId != sessionId || room == null || peer !in room.peers) {
            reject(peer, id, ProtocolErrorCode.NOT_AUTHORIZED)
        } else action(room)
    }

    private fun participant(peer: RelayPeer) = Participant(peer.participantId, peer.displayName, ConnectionState.CONNECTED)

    private fun broadcast(
        room: Room, message: ProtocolMessage, except: RelayPeer? = null, documentId: DocumentId? = null,
    ): Boolean {
        // Every member negotiated the current application version. Encode once for the fan-out.
        val bytes = encode(message, null, ProtocolVersion.CURRENT) ?: return false
        for (recipient in room.peers) {
            if (recipient != except && (documentId == null || documentId in recipient.subscriptions)) offer(recipient, bytes)
        }
        return true
    }

    private fun send(peer: RelayPeer, message: ProtocolMessage, id: RequestId?): Boolean {
        val bytes = encode(message, id, peer.version ?: ProtocolVersion.BOOTSTRAP) ?: return false
        return offer(peer, bytes)
    }

    private fun encode(message: ProtocolMessage, id: RequestId?, version: Int): ByteArray? =
        ProtocolCodec.encode(ProtocolEnvelope(message, id, version)).encodeToByteArray()
            .takeIf { it.size <= config.maxMessageBytes }

    private fun offer(peer: RelayPeer, bytes: ByteArray): Boolean {
        if (peer.closing != null) return false
        if (peer.outgoing.trySend(bytes).isSuccess) return true
        peer.finish(CloseReason.Codes.VIOLATED_POLICY, "Outbound queue limit")
        return false
    }

    private fun reject(peer: RelayPeer, requestId: RequestId?, code: ProtocolErrorCode) {
        val versions = ProtocolVersion.supportedVersions.toList().takeIf { code == ProtocolErrorCode.UNSUPPORTED_VERSION }
        send(peer, ProtocolError(code, "Request rejected", versions), requestId)
    }

    private companion object {
        const val MAX_NAME_LENGTH = 80
    }
}
