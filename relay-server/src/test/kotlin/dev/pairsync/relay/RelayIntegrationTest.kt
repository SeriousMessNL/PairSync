package dev.pairsync.relay

import dev.pairsync.core.model.*
import dev.pairsync.protocol.*
import dev.pairsync.transport.*
import dev.pairsync.transport.websocket.WebSocketTransport
import dev.pairsync.transport.websocket.WebSocketTransportConfig
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCio
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.application.install
import io.ktor.server.cio.CIO as ServerCio
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.*
import java.net.URI
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.flow.first
import org.junit.jupiter.api.Test
import kotlin.test.*

class RelayIntegrationTest {
    @Test
    fun handshakeAndHeartbeatPingSucceed() = scenario {
        val client = connect("Alex")
        assertEquals(TransportState.Connected(2), client.state.value)
        assertEquals(Pong, client.request(Ping).message)
    }

    @Test
    fun incompatibleHandshakeGetsCorrelatedRejection() = scenario {
        val fault = assertFailsWith<TransportException> {
            WebSocketTransport().connect(endpoint, ClientHandshake(listOf(1), identity("Legacy")))
        }
        assertEquals(TransportError.REMOTE_REJECTION, fault.error)
        assertEquals(ProtocolErrorCode.UNSUPPORTED_VERSION, fault.protocolCode)
        raw { socket ->
            val id = RequestId.generate()
            socket.transmit(ClientHandshake(listOf(99), identity("Future")), id)
            val reply = socket.envelope()
            assertEquals(id, reply.requestId)
            val error = assertIs<ProtocolError>(reply.message)
            assertEquals(listOf(2, 3, 4, 5, 6), error.supportedVersions)
        }
    }

    @Test
    fun inviteJoinsAndServerAssignedParticipantsBroadcastLifecycleChanges() = scenario {
        val claimed = UserId.generate()
        val host = connect("Alex", claimed)
        val guest = connect("Sam", claimed)
        val created = host.create()
        val joined = guest.join(created)
        val sessionId = created.session.id
        val info = joined.session.participants.getValue(joined.selfId)
        assertNotEquals(created.selfId, joined.selfId)
        assertEquals(43, created.invitationToken.value.length)
        assertEquals(ParticipantJoined(sessionId, info), host.next())

        guest.request(UpdateParticipant(sessionId, "Sam Lee"))
        val updated = ParticipantUpdated(sessionId, info.copy(displayName = "Sam Lee"))
        assertEquals(updated, host.next())
        assertEquals(updated, guest.next())
        guest.request(LeaveSession(sessionId))
        assertEquals(ParticipantLeft(sessionId, joined.selfId), host.next())
        val rejoined = guest.join(created)
        assertEquals(joined.selfId, rejoined.selfId)
        assertEquals("Sam Lee", rejoined.session.participants.getValue(rejoined.selfId).displayName)
    }

    @Test
    fun invalidInvitationForEitherExistingOrMissingSessionIsDenied() = scenario {
        val created = connect("Alex").create()
        val guest = connect("Sam")
        val token = InvitationToken((if (created.invitationToken.value[0] == 'a') "b" else "a") +
            created.invitationToken.value.drop(1))
        rejected(ProtocolErrorCode.NOT_AUTHORIZED) { guest.request(JoinSessionRequest(created.session.id, token)) }
        rejected(ProtocolErrorCode.NOT_AUTHORIZED) { guest.request(JoinSessionRequest(SessionId.generate(), token)) }
        assertEquals(guest.join(created).session.id, created.session.id)
    }

    @Test
    fun chatIsBidirectionalAndCannotLeakToAnotherSession() = scenario {
        val host = connect("Alex")
        val guest = connect("Sam")
        val outsider = connect("Taylor")
        val room = host.create()
        val joined = guest.join(room)
        assertIs<ParticipantJoined>(host.next())
        val other = outsider.create()
        val id = room.session.id
        val before = java.time.Instant.now()
        host.request(ChatSubmit(id, "from host"))
        guest.request(ChatSubmit(id, "from guest"))

        for (client in listOf(host, guest)) {
            val first = assertIs<ChatBroadcast>(client.next())
            val second = assertIs<ChatBroadcast>(client.next())
            assertEquals(id, first.sessionId)
            assertEquals(room.selfId, first.message.senderId)
            assertEquals(joined.selfId, second.message.senderId)
            assertEquals(listOf("from host", "from guest"), listOf(first.message.text, second.message.text))
            assertNotEquals(first.message.id, second.message.id)
            assertTrue(first.message.sentAt >= before)
        }
        // A marker sent after both earlier requests have been processed exposes any leaked event ahead of it.
        outsider.request(ChatSubmit(other.session.id, "marker"))
        assertEquals("marker", assertIs<ChatBroadcast>(outsider.next()).message.text)
    }

    @Test
    fun chatLimitAndNamedRoomsSupportMixedV5AndV6Peers() = scenario {
        val host = connect("Host", version = 6)
        val oldGuest = connect("Guest", version = 5)
        val namedGuest = connect("Named guest", version = 6)
        val room = host.create()
        assertEquals("Demo", room.projectName)
        assertNull(oldGuest.join(room).projectName)
        assertIs<ParticipantJoined>(host.next())
        assertEquals("Demo", namedGuest.join(room).projectName)
        assertIs<ParticipantJoined>(host.next())
        assertIs<ParticipantJoined>(oldGuest.next())
        rejected(ProtocolErrorCode.RESOURCE_LIMIT) { oldGuest.request(ChatSubmit(room.session.id, "a".repeat(MAX_CHAT_UNITS + 1))) }
        val text = "multi\nline <message>"
        assertIs<CommandAcknowledgement>(oldGuest.request(ChatSubmit(room.session.id, text)).message)
        assertEquals(text, assertIs<ChatBroadcast>(host.next()).message.text)
        assertEquals(text, assertIs<ChatBroadcast>(oldGuest.next()).message.text)
        assertEquals(text, assertIs<ChatBroadcast>(namedGuest.next()).message.text)
    }

    @Test
    fun anchoredPresenceIsAuthorizedReplayedAndClearedAcrossFileSwitches() = scenario {
        val host = connect("Same name", version = 5)
        val guest = connect("Same name", version = 5)
        val outsider = connect("Outsider", version = 5)
        val room = host.create()
        val member = guest.join(room)
        val id = room.session.id
        assertIs<ParticipantJoined>(host.next())
        assertEquals(0, member.session.participants[room.selfId]?.colorSlot)
        assertEquals(1, member.session.participants[member.selfId]?.colorSlot)
        val first = DocumentId.generate()
        val second = DocumentId.generate()
        val basis = listOf("0".repeat(64))
        val active = ActiveDocumentPresence(first, basis, listOf(PresenceCaret("e")), true)
        guest.send(PresenceUpdate(id, active))
        assertEquals(ProtocolErrorCode.NOT_AUTHORIZED, assertIs<ProtocolError>(guest.next()).code)
        val other = outsider.create()
        outsider.send(PresenceUpdate(id, active))
        assertEquals(ProtocolErrorCode.NOT_AUTHORIZED, assertIs<ProtocolError>(outsider.next()).code)
        for (doc in listOf(first, second)) {
            host.request(PublishDocumentSnapshot(id, doc, BinaryPayload.fromBytes(byteArrayOf(1))))
            host.request(DocumentSubscribe(id, doc))
        }
        host.send(PresenceUpdate(id, active))
        assertEquals(PresenceUpdated(id, room.selfId, 1, active), guest.next())
        val late = connect("Late", version = 5)
        late.join(room)
        assertIs<ParticipantJoined>(guest.next())
        assertIs<ParticipantJoined>(host.next())
        assertEquals(PresenceUpdated(id, room.selfId, 1, active), late.next())
        val switched = active.copy(documentId = second, focused = false)
        host.send(PresenceUpdate(id, switched))
        assertEquals(PresenceUpdated(id, room.selfId, 2, switched), guest.next())
        host.request(DocumentUnsubscribe(id, second))
        assertEquals(PresenceUpdated(id, room.selfId, 3, null), guest.next())
        outsider.request(ChatSubmit(other.session.id, "isolated"))
        assertEquals("isolated", assertIs<ChatBroadcast>(outsider.next()).message.text)
    }

    @Test
    fun legacyRoomsAdvertiseTheirVersionForACompatibleRetry() = scenario {
        val host = connect("Host", version = 4)
        val room = host.create()
        val newClient = connect("New client", version = 5)
        val error = assertFailsWith<TransportException> { newClient.join(room) }
        assertEquals(ProtocolErrorCode.UNSUPPORTED_VERSION, error.protocolCode)
        assertEquals(listOf(4), error.supportedVersions)
        val guest = connect("New client", version = 4).join(room)
        assertNull(guest.session.participants[guest.selfId]?.colorSlot)
    }

    @Test
    fun presenceRateLimitAllowsABurstThenRefills() {
        val peer = RelayPeer(4, 8)
        val now = System.nanoTime()
        repeat(4) { assertTrue(peer.allowPresence(now)) }
        repeat(1000) { assertFalse(peer.allowPresence(now)) }
        assertTrue(peer.allowPresence(now + 40_000_000))
        assertFalse(peer.allowPresence(now + 40_000_000))
    }

    @Test
    fun snapshotsPresenceAndOpaqueUpdatesStayWithinDocumentSubscriptions() = scenario {
        val host = connect("Alex")
        val guest = connect("Sam")
        val observer = connect("Taylor")
        val room = host.create()
        val member = guest.join(room)
        assertIs<ParticipantJoined>(host.next())
        observer.join(room)
        assertIs<ParticipantJoined>(host.next())
        assertIs<ParticipantJoined>(guest.next())
        val sessionId = room.session.id
        val doc = DocumentId.generate()
        val snapshot = BinaryPayload.fromBytes(byteArrayOf(0, -1, 42))
        rejected(ProtocolErrorCode.DOCUMENT_NOT_FOUND) { guest.request(DocumentSubscribe(sessionId, doc)) }
        rejected(ProtocolErrorCode.NOT_AUTHORIZED) { guest.request(PublishDocumentSnapshot(sessionId, doc, snapshot)) }
        assertIs<SyncAcknowledgement>(host.request(PublishDocumentSnapshot(sessionId, doc, snapshot)).message)
        for (client in listOf(host, guest)) {
            assertEquals(DocumentSnapshot(sessionId, doc, snapshot), client.request(DocumentSubscribe(sessionId, doc)).message)
        }

        val cursor = CursorPosition(13)
        val selection = SelectionRange(cursor, CursorPosition(18))
        guest.send(CursorUpdate(sessionId, doc, cursor))
        guest.send(SelectionUpdate(sessionId, doc, selection))
        guest.send(SelectionUpdate(sessionId, doc, null))
        assertEquals(CursorUpdated(sessionId, doc, member.selfId, cursor), host.next())
        assertEquals(SelectionUpdated(sessionId, doc, member.selfId, selection), host.next())
        assertEquals(SelectionUpdated(sessionId, doc, member.selfId, null), host.next())

        val update = SyncPayload(sessionId, doc, BinaryPayload.fromBytes(ByteArray(256) { it.toByte() }))
        val acknowledged = guest.request(update)
        assertEquals(SyncAcknowledgement(sessionId, doc), acknowledged.message)
        val forwarded = host.incoming.first()
        assertEquals(update, forwarded.message)
        assertNotNull(forwarded.requestId)
        assertNotEquals(acknowledged.requestId, forwarded.requestId)
        val back = update.copy(payload = BinaryPayload.fromBytes(byteArrayOf(4, 0)))
        host.request(back)
        assertEquals(back, guest.next())

        observer.request(ChatSubmit(sessionId, "marker"))
        assertEquals("marker", assertIs<ChatBroadcast>(observer.next()).message.text)
        assertIs<ChatBroadcast>(host.next())
        assertIs<ChatBroadcast>(guest.next())
        guest.request(DocumentUnsubscribe(sessionId, doc))
        rejected(ProtocolErrorCode.NOT_AUTHORIZED) { guest.request(update) }
        host.request(back)
        guest.request(ChatSubmit(sessionId, "after unsubscribe"))
        assertEquals("after unsubscribe", assertIs<ChatBroadcast>(guest.next()).message.text)
    }

    @Test
    fun authorizationUsesConnectionMembershipAndRejectsForgedMessageDirection() = scenario {
        val host = connect("Alex")
        val room = host.create()
        val outsider = connect("Sam")
        outsider.create()
        val id = room.session.id
        val doc = DocumentId.generate()
        rejected(ProtocolErrorCode.NOT_AUTHORIZED) { outsider.request(ChatSubmit(id, "unauthorized")) }
        rejected(ProtocolErrorCode.NOT_AUTHORIZED) { outsider.request(DocumentSubscribe(id, doc)) }
        rejected(ProtocolErrorCode.NOT_AUTHORIZED) { outsider.request(LeaveSession(id)) }
        outsider.send(CursorUpdate(id, doc, CursorPosition(0)))
        assertEquals(ProtocolErrorCode.NOT_AUTHORIZED, assertIs<ProtocolError>(outsider.next()).code)

        raw { socket ->
            socket.handshake()
            socket.transmit(ParticipantLeft(id, room.selfId))
            assertEquals(ProtocolErrorCode.INVALID_REQUEST, assertIs<ProtocolError>(socket.envelope().message).code)
            assertTrue(socket.incoming.receiveCatching().isClosed)
        }
        host.request(ChatSubmit(id, "marker"))
        assertEquals("marker", assertIs<ChatBroadcast>(host.next()).message.text)
    }

    @Test
    fun malformedDuplicateAndUnsupportedMessagesCloseTheConnection() = scenario {
        val samples = listOf(
            "{" to ProtocolErrorCode.MALFORMED_MESSAGE,
            """{"version":1,"type":"ping","type":"pong","payload":{}}""" to ProtocolErrorCode.MALFORMED_MESSAGE,
            """{"version":1,"type":"ping","payload":{}}""" to ProtocolErrorCode.UNSUPPORTED_VERSION,
        )
        for ((text, code) in samples) raw { socket ->
            socket.handshake()
            socket.send(Frame.Text(text))
            assertEquals(code, assertIs<ProtocolError>(socket.envelope().message).code)
            assertTrue(socket.incoming.receiveCatching().isClosed)
        }
    }

    @Test
    fun messageLimitsRejectLocalSendsAndOversizedRemoteFrames() = scenario(RelayConfig(port = 0, maxMessageBytes = 1024)) {
        val client = connect("Alex", config = WebSocketTransportConfig(maxMessageBytes = 1024))
        val room = client.create()
        val tooLarge = assertFailsWith<TransportException> {
            client.request(ChatSubmit(room.session.id, "x".repeat(2048)))
        }
        assertEquals(TransportError.MESSAGE_TOO_LARGE, tooLarge.error)
        assertEquals(Pong, client.request(Ping).message)
        raw { socket ->
            socket.handshake()
            socket.send(Frame.Text("x".repeat(2048)))
            assertTrue(socket.incoming.receiveCatching().isClosed)
            assertEquals(CloseReason.Codes.TOO_BIG.code, socket.closeReason.await()?.code)
        }
        raw { socket ->
            socket.handshake()
            val chunk = ByteArray(600) { 'x'.code.toByte() }
            socket.send(Frame.Text(false, chunk))
            socket.send(Frame.Text(true, chunk))
            assertTrue(socket.incoming.receiveCatching().isClosed)
            assertEquals(CloseReason.Codes.TOO_BIG.code, socket.closeReason.await()?.code)
        }
    }

    @Test
    fun connectionAndResourceLimitsRejectFurtherAdmission() = scenario(
        RelayConfig(port = 0, maxConnections = 3, maxSessions = 1, maxParticipantsPerSession = 2,
            maxDocumentsPerSession = 1, maxRetainedSnapshotBytes = 3),
    ) {
        val host = connect("Alex")
        val guest = connect("Sam")
        val observer = connect("Taylor")
        val room = host.create()
        guest.join(room)
        rejected(ProtocolErrorCode.RESOURCE_LIMIT) { observer.create() }
        rejected(ProtocolErrorCode.RESOURCE_LIMIT) { observer.join(room) }
        val doc = DocumentId.generate()
        val bytes = BinaryPayload.fromBytes(byteArrayOf(1, 2, 3))
        val publish = PublishDocumentSnapshot(room.session.id, doc, bytes)
        host.request(publish)
        rejected(ProtocolErrorCode.RESOURCE_LIMIT) { host.request(publish.copy(documentId = DocumentId.generate())) }
        rejected(ProtocolErrorCode.RESOURCE_LIMIT) {
            host.request(publish.copy(payload = BinaryPayload.fromBytes(ByteArray(4))))
        }
        raw { socket ->
            assertTrue(socket.incoming.receiveCatching().isClosed)
            assertEquals(CloseReason.Codes.TRY_AGAIN_LATER.code, socket.closeReason.await()?.code)
        }
        host.request(LeaveSession(room.session.id))
        assertEquals(0L, relay.counts().snapshotBytes)
        assertEquals(1, observer.create().session.participants.size)
    }

    @Test
    fun concurrentJoinsAndDeparturesPreserveMembershipAndFreeSlots() = scenario {
        val host = connect("Alex")
        val room = host.create()
        val guests = (1..5).map { connect("Guest $it") }
        val joined = coroutineScope { guests.map { async { it.join(room) } }.awaitAll() }
        assertEquals(5, joined.map { it.selfId }.toSet().size)
        assertEquals(listOf(2, 3, 4, 5, 6), joined.map { it.session.participants.size }.sorted())
        val joinEvents = (1..5).map { assertIs<ParticipantJoined>(host.next()).participant.id }
        assertEquals(joined.map { it.selfId }.toSet(), joinEvents.toSet())

        coroutineScope {
            guests.mapIndexed { index, guest ->
                async { if (index % 2 == 0) guest.close() else guest.request(LeaveSession(room.session.id)) }
            }.awaitAll()
        }
        val leaveEvents = (1..5).map { assertIs<ParticipantLeft>(host.next()).participantId }
        assertEquals(joinEvents.toSet(), leaveEvents.toSet())
        val replacement = connect("Replacement").join(room)
        assertEquals(setOf(room.selfId, replacement.selfId), replacement.session.participants.keys)
    }

    @Test
    fun hostDisconnectEndsSessionAndAllowsRemainingClientsToCreateAnother() = scenario {
        val host = connect("Alex")
        val guest = connect("Sam")
        val room = host.create()
        guest.join(room)
        host.request(PublishDocumentSnapshot(room.session.id, DocumentId.generate(), BinaryPayload.fromBytes(byteArrayOf(1))))
        host.close()
        assertEquals(SessionEnded(room.session.id), guest.next())
        assertEquals(RelayCounts(1, 0, 0), relay.counts())
        rejected(ProtocolErrorCode.NOT_AUTHORIZED) { guest.join(room) }
        assertEquals(1, guest.create().session.participants.size)
    }

    @Test
    fun relayShutdownClosesActiveClientsAndIsIdempotent() = scenario {
        val host = connect("Alex")
        val guest = connect("Sam")
        guest.join(host.create())
        relay.close()
        relay.close()
        for (client in listOf(host, guest)) {
            val terminal = client.state.first { it is TransportState.Disconnected }
            assertEquals(TransportState.Disconnected(DisconnectReason(remote = true)), terminal)
        }
        assertEquals(RelayCounts(0, 0, 0), relay.counts())
    }

    @Test
    fun timedOutRequestReleasesItsSlotAndLateResponseIsIgnored() = scripted(
        script = { socket ->
            val first = socket.envelope()
            val second = socket.envelope()
            socket.transmit(Pong, first.requestId)
            socket.transmit(Pong, second.requestId)
            socket.incoming.consumeEach { }
        },
    ) { endpoint ->
        val client = WebSocketTransport(WebSocketTransportConfig(maxPendingRequests = 1))
            .connect(endpoint, ClientHandshake(listOf(2), identity("Alex")))
        try {
            val error = assertFailsWith<TransportException> { client.request(Ping, 150.milliseconds) }
            assertEquals(TransportError.REQUEST_TIMEOUT, error.error)
            assertEquals(Pong, client.request(Ping).message)
        } finally {
            client.close()
        }
    }

    @Test
    fun heartbeatTimeoutDisconnectsAnUnresponsivePeer() = scripted(
        script = { socket ->
            assertEquals(Ping, socket.envelope().message)
            socket.incoming.consumeEach { }
        },
    ) { endpoint ->
        val client = WebSocketTransport(
            WebSocketTransportConfig(heartbeatInterval = 50.milliseconds, heartbeatTimeout = 150.milliseconds),
        ).connect(endpoint, ClientHandshake(listOf(2), identity("Alex")))
        try {
            val state = assertIs<TransportState.Disconnected>(client.state.first { it is TransportState.Disconnected })
            assertEquals(TransportError.HEARTBEAT_TIMEOUT, state.reason.error)
        } finally {
            client.close()
        }
    }

    @Test
    fun cancellingDuringHandshakeClosesTheSocket() {
        val handshakeArrived = CompletableDeferred<Unit>()
        val socketClosed = CompletableDeferred<Unit>()
        scripted(
            replyToHandshake = false,
            script = { socket ->
                handshakeArrived.complete(Unit)
                assertTrue(socket.incoming.receiveCatching().isClosed)
                socketClosed.complete(Unit)
            },
        ) { endpoint ->
            coroutineScope {
                val opening = launch {
                    WebSocketTransport().connect(endpoint, ClientHandshake(listOf(2), identity("Alex")))
                }
                handshakeArrived.await()
                opening.cancelAndJoin()
                socketClosed.await()
                assertTrue(opening.isCancelled)
            }
        }
    }

    @Test
    fun unsolicitedApplicationEventsUseBoundedBackpressure() = scripted(
        script = { socket ->
            val session = SessionId.generate()
            repeat(2) { socket.transmit(ParticipantLeft(session, ParticipantId.generate())) }
            socket.incoming.consumeEach { }
        },
    ) { endpoint ->
        val client = WebSocketTransport(WebSocketTransportConfig(queueCapacity = 1, requestTimeout = 150.milliseconds))
            .connect(endpoint, ClientHandshake(listOf(2), identity("Alex")))
        try {
            val state = assertIs<TransportState.Disconnected>(client.state.first { it is TransportState.Disconnected })
            assertEquals(TransportError.BACKPRESSURE, state.reason.error)
            assertIs<ParticipantLeft>(client.next())
        } finally {
            client.close()
        }
    }

    private class Scenario(val relay: RelayServer) {
        val endpoint: URI = URI.create("ws://127.0.0.1:${relay.port}${RelayServer.ENDPOINT}")
        val clients = mutableListOf<TransportConnection>()

        suspend fun connect(
            name: String,
            claimedId: UserId = UserId.generate(),
            config: WebSocketTransportConfig = WebSocketTransportConfig(),
            version: Int = 2,
        ): TransportConnection = WebSocketTransport(config)
            .connect(endpoint, ClientHandshake(listOf(version), UserIdentity(claimedId, name))).also(clients::add)

        suspend fun raw(action: suspend (DefaultWebSocketSession) -> Unit) {
            HttpClient(ClientCio) { install(ClientWebSockets) }.use { http ->
                http.webSocket(endpoint.toString()) { action(this) }
            }
        }
    }

    private fun scenario(config: RelayConfig = RelayConfig(port = 0), action: suspend Scenario.() -> Unit) = runBlocking {
        withTimeout(15.seconds) {
            val relay = RelayServer.start(config)
            val scenario = Scenario(relay)
            try {
                scenario.action()
            } finally {
                withContext(NonCancellable) {
                    scenario.clients.forEach { it.close() }
                    relay.close()
                }
            }
        }
    }

    private fun scripted(
        script: suspend (DefaultWebSocketSession) -> Unit,
        replyToHandshake: Boolean = true,
        action: suspend (URI) -> Unit,
    ) = runBlocking {
        withTimeout(10.seconds) {
            val server = embeddedServer(ServerCio, host = "127.0.0.1", port = 0) {
                install(ServerWebSockets)
                routing {
                    webSocket("/test") {
                        val offer = envelope()
                        assertIs<ClientHandshake>(offer.message)
                        if (replyToHandshake) transmit(ServerHandshake(2), offer.requestId)
                        script(this)
                    }
                }
            }.start(wait = false)
            try {
                action(URI.create("ws://127.0.0.1:${server.engine.resolvedConnectors().single().port}/test"))
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { server.stop(100, 1000) }
            }
        }
    }

    private suspend fun TransportConnection.create(): CreateSessionResponse =
        assertIs<CreateSessionResponse>(request(CreateSessionRequest(SharedProject(ProjectId.generate(), "Demo"))).message)

    private suspend fun TransportConnection.join(created: CreateSessionResponse): JoinSessionResponse =
        assertIs<JoinSessionResponse>(request(JoinSessionRequest(created.session.id, created.invitationToken)).message)

    private suspend fun TransportConnection.next(): ProtocolMessage = incoming.first().message

    private suspend fun DefaultWebSocketSession.handshake() {
        val id = RequestId.generate()
        transmit(ClientHandshake(listOf(2), identity("Raw client")), id)
        assertEquals(ProtocolEnvelope(ServerHandshake(2), id), envelope())
    }

    private suspend fun DefaultWebSocketSession.transmit(message: ProtocolMessage, id: RequestId? = null) {
        val version = if (message is ClientHandshake || message is ServerHandshake) ProtocolVersion.BOOTSTRAP else 2
        send(Frame.Text(ProtocolCodec.encode(ProtocolEnvelope(message, id, version))))
    }

    private suspend fun DefaultWebSocketSession.envelope(): ProtocolEnvelope =
        ProtocolCodec.decode(assertIs<Frame.Text>(incoming.receive()).readText())

    private suspend fun rejected(code: ProtocolErrorCode, action: suspend () -> Unit) {
        val error = assertFailsWith<TransportException> { action() }
        assertEquals(TransportError.REMOTE_REJECTION, error.error)
        assertEquals(code, error.protocolCode)
    }

    private fun identity(name: String) = UserIdentity(UserId.generate(), name)
}
