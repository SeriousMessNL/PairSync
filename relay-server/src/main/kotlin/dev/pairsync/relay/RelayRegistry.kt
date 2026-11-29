package dev.pairsync.relay

import dev.pairsync.core.model.*
import dev.pairsync.protocol.*
import dev.pairsync.transport.LatestStateMailbox
import io.ktor.websocket.CloseReason
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64

internal class RelayPeer(capacity: Int, participantLimit: Int) {
    val outgoing = LatestStateMailbox<ParticipantId, ByteArray>(capacity, participantLimit)
    val participantId = ParticipantId.generate()
    var displayName = ""
    var version: Int? = null
    var sessionId: SessionId? = null
    val subscriptions = mutableSetOf<DocumentId>()
    val pendingSyncAcks = mutableMapOf<RequestId, SyncAcknowledgement>()
    var presence: PresenceUpdated? = null
    var presenceSequence = 0
    private var presenceBudget = 4L * PRESENCE_INTERVAL_NS
    private var presenceTime = System.nanoTime()

    fun allowPresence(now: Long = System.nanoTime()): Boolean {
        presenceBudget = minOf(4 * PRESENCE_INTERVAL_NS, presenceBudget + (now - presenceTime))
        presenceTime = now
        if (presenceBudget < PRESENCE_INTERVAL_NS) return false
        presenceBudget -= PRESENCE_INTERVAL_NS
        return true
    }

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

    private companion object {
        const val PRESENCE_INTERVAL_NS = 40_000_000L
    }
}

internal data class RelayCounts(val connections: Int, val sessions: Int, val snapshotBytes: Long)

/** Registry transitions and queue insertions share one lock, so peers see events in state order. */
internal class RelayRegistry(private val config: RelayConfig) {
    private data class PendingChunk(val requestId: RequestId, val key: ProjectChunkKey, val ticket: String,
        val bytes: Int, val started: Long = System.nanoTime())

    private class Room(
        var session: Session, val invitation: InvitationToken, val peers: MutableSet<RelayPeer>, val version: Int,
        val projectName: String,
    ) {
        var manifest = ProjectManifest.EMPTY
        val pendingChunks = mutableMapOf<RelayPeer, PendingChunk>()
        val snapshots = mutableMapOf<DocumentId, RetainedDocument>()
    }

    private class RetainedDocument(val base: BinaryPayload, val baseRevision: Int, val baseFrameBytes: Int) {
        val updates = mutableListOf<BinaryPayload>()
        var bytes = base.byteSize.toLong()
        var replayFrameBytes = baseFrameBytes.toLong()
        val revision get() = baseRevision + updates.size

        fun append(update: BinaryPayload, maxCount: Int, maxFrameBytes: Int): Boolean {
            // JSON array delimiters, quotes and standard padded Base64. UUID widths are fixed.
            val addition = (update.byteSize.toLong() + 2) / 3 * 4 + 3 + if (updates.isEmpty()) 12 else 0
            if (revision == Int.MAX_VALUE || updates.size >= maxCount || replayFrameBytes + addition > maxFrameBytes) {
                return false
            }
            updates.add(update)
            replayFrameBytes += addition
            bytes += update.byteSize
            return true
        }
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
        return RelayPeer(config.queueCapacity, config.maxParticipantsPerSession).also { connections.add(it) }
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
            is GetProjectManifest -> inRoom(peer, message.sessionId, id) {
                send(peer, ProjectManifestReply(message.sessionId, it.manifest), id)
            }
            is PublishProjectManifest -> inRoom(peer, message.sessionId, id) {
                publishProject(peer, it, message.manifest, checkNotNull(id))
            }
            is GetProjectChunk -> inRoom(peer, message.sessionId, id) {
                requestChunk(peer, it, message, checkNotNull(id))
            }
            is SupplyProjectChunk -> inRoom(peer, message.sessionId, id) {
                supplyChunk(peer, it, message, checkNotNull(id))
            }
            is CancelProjectTransfer -> inRoom(peer, message.sessionId, id) {
                val pending = it.pendingChunks[peer]
                if (pending?.key?.transferId == message.transferId) {
                    it.pendingChunks.remove(peer)
                    reject(peer, pending.requestId, ProtocolErrorCode.INVALID_REQUEST)
                }
                send(peer, CommandAcknowledgement(message.sessionId), id)
            }
            is PublishDocumentSnapshot -> inRoom(peer, message.sessionId, id) {
                publishSnapshot(peer, it, message, checkNotNull(id))
            }
            is DocumentSubscribe -> inRoom(peer, message.sessionId, id) { subscribe(peer, it, message, checkNotNull(id)) }
            is DocumentUnsubscribe -> inRoom(peer, message.sessionId, id) {
                peer.subscriptions.remove(message.documentId)
                peer.pendingSyncAcks.values.removeAll { it.documentId == message.documentId }
                if (peer.presence?.active?.documentId == message.documentId) updatePresence(peer, it, null)
                send(peer, CommandAcknowledgement(message.sessionId), id)
            }
            is SyncPayload -> inRoom(peer, message.sessionId, id) { sync(peer, it, message, checkNotNull(id)) }
            is SyncAcknowledgement -> inRoom(peer, message.sessionId, id) {
                if (peer.pendingSyncAcks[id] == message) peer.pendingSyncAcks.remove(id)
            }
            is PresenceUpdate -> inRoom(peer, message.sessionId, null) { room ->
                val active = message.active
                if (active != null && active.documentId !in peer.subscriptions) {
                    reject(peer, null, ProtocolErrorCode.NOT_AUTHORIZED)
                } else if (peer.allowPresence()) {
                    updatePresence(peer, room, active)
                }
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
        val host = participant(peer, colorSlot = 0)
        val session = Session(SessionId.generate(), message.project.id, host.id, mapOf(host.id to host))
        val token = InvitationToken(Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes)))
        val version = checkNotNull(peer.version)
        val name = message.project.name
        if (send(peer, CreateSessionResponse(session, host.id, token, name.takeIf { version >= ProtocolVersion.PROJECT_NAME }), id)) {
            rooms[session.id] = Room(session, token, mutableSetOf(peer), version, name)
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
        val version = checkNotNull(peer.version)
        if (room.version != version && minOf(room.version, version) < ProtocolVersion.PRESENCE) {
            send(peer, ProtocolError(ProtocolErrorCode.UNSUPPORTED_VERSION, "Session version differs", listOf(room.version)), id)
            return
        }
        if (room.peers.size >= config.maxParticipantsPerSession) return reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)

        val occupied = room.session.participants.values.mapNotNullTo(mutableSetOf()) { it.colorSlot }
        val guest = participant(peer, (1..room.peers.size).first { it !in occupied })
        val updated = room.session.addParticipant(guest)
        val name = room.projectName.takeIf { version >= ProtocolVersion.PROJECT_NAME }
        if (!send(peer, JoinSessionResponse(updated, guest.id, name), id)) {
            if (peer.closing == null) reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)
            return
        }
        room.session = updated
        broadcast(room, ParticipantJoined(updated.id, guest), except = peer)
        room.peers.add(peer)
        peer.sessionId = updated.id
        if (room.version >= ProtocolVersion.PRESENCE) {
            room.peers.mapNotNull { it.presence }.filter { it.active != null }.forEach { replay ->
                encode(replay, null, version)?.let { peer.outgoing.offer(replay.participantId, it) }
            }
        }
    }

    private fun leave(peer: RelayPeer, room: Room, id: RequestId?) {
        val sessionId = room.session.id
        if (id != null) send(peer, CommandAcknowledgement(sessionId), id)
        clearMembership(peer)
        room.peers.remove(peer)
        room.peers.forEach { it.outgoing.remove(peer.participantId) }
        room.pendingChunks.remove(peer)
        if (room.session.isHost(peer.participantId)) {
            rooms.remove(sessionId)
            retainedBytes -= room.snapshots.values.sumOf { it.bytes }
            for ((guest, pending) in room.pendingChunks) reject(guest, pending.requestId, ProtocolErrorCode.NOT_AUTHORIZED)
            room.pendingChunks.clear()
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
        peer.presence = null
    }

    private fun update(peer: RelayPeer, room: Room, message: UpdateParticipant, id: RequestId) {
        if (message.displayName.length > MAX_NAME_LENGTH) return reject(peer, id, ProtocolErrorCode.INVALID_REQUEST)
        val updated = room.session.participants.getValue(peer.participantId).copy(displayName = message.displayName)
        if (!broadcast(room, ParticipantUpdated(room.session.id, updated))) {
            return reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)
        }
        peer.displayName = updated.displayName
        room.session = room.session.updateParticipant(updated)
        send(peer, CommandAcknowledgement(room.session.id), id)
    }

    private fun chat(peer: RelayPeer, room: Room, message: ChatSubmit, id: RequestId) {
        if (message.text.length > MAX_CHAT_UNITS) return reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)
        val chat = ChatMessage(ChatMessageId.generate(), peer.participantId, message.text, Instant.now())
        if (!broadcast(room, ChatBroadcast(room.session.id, chat))) return reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)
        send(peer, CommandAcknowledgement(room.session.id), id)
    }

    private fun publishProject(peer: RelayPeer, room: Room, next: ProjectManifest, id: RequestId) {
        if (!room.session.isHost(peer.participantId)) return reject(peer, id, ProtocolErrorCode.NOT_AUTHORIZED)
        if (next.revision.toLong() != room.manifest.revision.toLong() + 1) {
            return reject(peer, id, ProtocolErrorCode.REVISION_CONFLICT)
        }
        val documents = next.entries.mapNotNull { it.documentId }.toSet()
        val oldEntries = room.manifest.entries.associateBy { it.fileId }
        if (next.entries.any {
                val old = oldEntries[it.fileId]
                old != null && (it.kind != old.kind || it.documentId != old.documentId)
            }
        ) return reject(peer, id, ProtocolErrorCode.INVALID_REQUEST)
        // Keep both correlated and broadcast forms within the negotiated frame limit.
        if (encode(ProjectManifestReply(room.session.id, next), id, room.version) == null ||
            !broadcast(room, ProjectManifestChanged(room.session.id, next))
        ) return reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)
        room.manifest = next
        val retired = room.snapshots.keys - documents
        for (document in retired) retainedBytes -= room.snapshots.remove(document)!!.bytes
        for (member in room.peers) {
            member.subscriptions.removeAll(retired)
            if (member.presence?.active?.documentId in retired) updatePresence(member, room, null)
        }
        // Outstanding acknowledgement tickets remain valid after retirement.
        for ((guest, pending) in room.pendingChunks) reject(guest, pending.requestId, ProtocolErrorCode.REVISION_CONFLICT)
        room.pendingChunks.clear()
        send(peer, CommandAcknowledgement(room.session.id), id)
    }

    private fun requestChunk(peer: RelayPeer, room: Room, message: GetProjectChunk, id: RequestId) {
        val host = room.peers.firstOrNull { room.session.isHost(it.participantId) }
        if (host == null || host == peer) return reject(peer, id, ProtocolErrorCode.NOT_AUTHORIZED)
        val key = message.chunk
        if (key.revision != room.manifest.revision) return reject(peer, id, ProtocolErrorCode.REVISION_CONFLICT)
        val entry = room.manifest.entries.firstOrNull { it.fileId == key.fileId }
            ?: return reject(peer, id, ProtocolErrorCode.NOT_AUTHORIZED)
        if (key.offset >= entry.bytes) return reject(peer, id, ProtocolErrorCode.INVALID_REQUEST)
        val previous = room.pendingChunks[peer]
        if (previous != null && System.nanoTime() - previous.started < config.ioTimeout.inWholeNanoseconds) {
            return reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)
        }
        val pending = PendingChunk(id, key, RequestId.generate().value.toString(),
            minOf(ProjectLimits.CHUNK_BYTES, entry.bytes - key.offset))
        if (!send(host, ProjectChunkDemand(message.sessionId, key, pending.ticket), null)) {
            return reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)
        }
        room.pendingChunks[peer] = pending
    }

    private fun supplyChunk(peer: RelayPeer, room: Room, message: SupplyProjectChunk, id: RequestId) {
        if (!room.session.isHost(peer.participantId)) return reject(peer, id, ProtocolErrorCode.NOT_AUTHORIZED)
        val match = room.pendingChunks.entries.firstOrNull { it.value.ticket == message.ticket }
        if (match != null) {
            val (guest, pending) = match
            room.pendingChunks.remove(guest)
            val data = message.data
            if (data == null || data.byteSize != pending.bytes ||
                System.nanoTime() - pending.started >= config.ioTimeout.inWholeNanoseconds
            ) {
                reject(guest, pending.requestId, ProtocolErrorCode.INVALID_REQUEST)
            } else if (!send(guest, ProjectChunkReply(message.sessionId, pending.key, data), pending.requestId)) {
                reject(guest, pending.requestId, ProtocolErrorCode.RESOURCE_LIMIT)
            }
        }
        send(peer, CommandAcknowledgement(message.sessionId), id)
    }

    private fun publishSnapshot(peer: RelayPeer, room: Room, message: PublishDocumentSnapshot, id: RequestId) {
        if (!room.session.isHost(peer.participantId)) return reject(peer, id, ProtocolErrorCode.NOT_AUTHORIZED)
        if (room.manifest.revision > 0 && room.manifest.entries.none { it.documentId == message.documentId }) {
            return reject(peer, id, ProtocolErrorCode.NOT_AUTHORIZED)
        }
        val old = room.snapshots[message.documentId]
        if (room.version >= 3 && old?.revision != message.expectedRevision) {
            return reject(peer, id, ProtocolErrorCode.REVISION_CONFLICT)
        }
        val total = retainedBytes - (old?.bytes ?: 0) + message.payload.byteSize
        if (total > config.maxRetainedSnapshotBytes ||
            (old == null && room.snapshots.size >= config.maxDocumentsPerSession)
        ) return reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)
        val revision = old?.revision ?: 0
        val wireRevision = revision.takeIf { room.version >= 3 }
        val base = DocumentSnapshot(message.sessionId, message.documentId, message.payload, wireRevision)
        val frameBytes = encode(base, id, room.version)?.size ?: return reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)
        room.snapshots[message.documentId] = RetainedDocument(message.payload, revision, frameBytes)
        retainedBytes = total
        send(peer, SyncAcknowledgement(message.sessionId, message.documentId, wireRevision), id)
    }

    private fun subscribe(peer: RelayPeer, room: Room, message: DocumentSubscribe, id: RequestId) {
        val snapshot = room.snapshots[message.documentId]
        if (snapshot == null) {
            if (!room.session.isHost(peer.participantId) &&
                room.manifest.entries.any { it.documentId == message.documentId }
            ) {
                val host = room.peers.first { room.session.isHost(it.participantId) }
                send(host, ProjectDocumentNeeded(message.sessionId, message.documentId), null)
            }
            return reject(peer, id, ProtocolErrorCode.DOCUMENT_NOT_FOUND)
        }
        val reply = DocumentSnapshot(message.sessionId, message.documentId, snapshot.base,
            snapshot.baseRevision.takeIf { room.version >= 3 }, snapshot.updates)
        if (send(peer, reply, id)) {
            peer.subscriptions.add(message.documentId)
        } else if (peer.closing == null) reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)
    }

    private fun sync(peer: RelayPeer, room: Room, message: SyncPayload, id: RequestId) {
        if (message.documentId !in peer.subscriptions) return reject(peer, id, ProtocolErrorCode.NOT_AUTHORIZED)
        if (message.revision != null) return reject(peer, id, ProtocolErrorCode.INVALID_REQUEST)
        var forwarded = message
        if (room.version >= 3) {
            val document = room.snapshots.getValue(message.documentId)
            if (document.revision == Int.MAX_VALUE || retainedBytes + message.payload.byteSize > config.maxRetainedSnapshotBytes) {
                return reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)
            }
            forwarded = message.copy(revision = document.revision + 1)
            if (encode(forwarded, id, room.version) == null ||
                !document.append(message.payload, config.maxUpdatesPerDocument, config.maxMessageBytes)
            ) return reject(peer, id, ProtocolErrorCode.RESOURCE_LIMIT)
            retainedBytes += message.payload.byteSize
        }
        for (recipient in room.peers) {
            if ((room.version == 2 && recipient == peer) || recipient.closing != null ||
                message.documentId !in recipient.subscriptions) continue
            if (recipient.pendingSyncAcks.size >= config.maxPendingSyncAcks) {
                recipient.finish(CloseReason.Codes.VIOLATED_POLICY, "Sync acknowledgement limit")
                continue
            }
            val forwardId = RequestId.generate()
            if (send(recipient, forwarded, forwardId)) {
                recipient.pendingSyncAcks[forwardId] = SyncAcknowledgement(message.sessionId, message.documentId, forwarded.revision)
            }
        }
        send(peer, SyncAcknowledgement(message.sessionId, message.documentId, forwarded.revision), id)
    }

    private fun presence(peer: RelayPeer, room: Room, documentId: DocumentId, message: ProtocolMessage) {
        if (room.version >= ProtocolVersion.PRESENCE) return reject(peer, null, ProtocolErrorCode.INVALID_REQUEST)
        if (documentId !in peer.subscriptions) return reject(peer, null, ProtocolErrorCode.NOT_AUTHORIZED)
        if (!peer.allowPresence()) return
        if (!broadcast(room, message, except = peer, documentId = documentId)) {
            reject(peer, null, ProtocolErrorCode.RESOURCE_LIMIT)
        }
    }

    private fun updatePresence(peer: RelayPeer, room: Room, active: ActiveDocumentPresence?) {
        if (peer.presence?.active == active || peer.presenceSequence == Int.MAX_VALUE) return
        val event = PresenceUpdated(room.session.id, peer.participantId, ++peer.presenceSequence, active)
        val bytes = encode(event, null, room.version) ?: return
        peer.presence = event.takeIf { active != null }
        val frames = mutableMapOf(room.version to bytes)
        for (recipient in room.peers) {
            if (recipient == peer) continue
            val version = checkNotNull(recipient.version)
            val frame = frames.getOrPut(version) { checkNotNull(encode(event, null, version)) }
            recipient.outgoing.offer(peer.participantId, frame)
        }
    }

    private inline fun inRoom(peer: RelayPeer, sessionId: SessionId, id: RequestId?, action: (Room) -> Unit) {
        val room = rooms[sessionId]
        if (peer.sessionId != sessionId || room == null || peer !in room.peers) {
            reject(peer, id, ProtocolErrorCode.NOT_AUTHORIZED)
        } else action(room)
    }

    private fun participant(peer: RelayPeer, colorSlot: Int) = Participant(peer.participantId, peer.displayName,
        ConnectionState.CONNECTED, colorSlot.takeIf { (peer.version ?: 0) >= ProtocolVersion.PRESENCE })

    private fun broadcast(
        room: Room, message: ProtocolMessage, except: RelayPeer? = null, documentId: DocumentId? = null,
    ): Boolean {
        val bytes = encode(message, null, room.version) ?: return false
        val frames = mutableMapOf(room.version to bytes)
        for (recipient in room.peers) {
            if (recipient == except || documentId != null && documentId !in recipient.subscriptions) continue
            val version = checkNotNull(recipient.version)
            offer(recipient, frames.getOrPut(version) { checkNotNull(encode(message, null, version)) })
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
        if (peer.outgoing.reliable.trySend(bytes).isSuccess) return true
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
