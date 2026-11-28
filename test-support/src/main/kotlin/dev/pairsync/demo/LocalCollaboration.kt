package dev.pairsync.demo

import dev.pairsync.core.model.*
import dev.pairsync.protocol.*
import dev.pairsync.relay.RelayConfig
import dev.pairsync.relay.RelayServer
import dev.pairsync.sync.automerge.AutomergeTextDocuments
import dev.pairsync.sync.session.DocumentSyncSession
import dev.pairsync.sync.session.SessionSyncLimits
import dev.pairsync.transport.TransportConnection
import dev.pairsync.transport.websocket.WebSocketTransport
import java.net.URI
import kotlinx.coroutines.*

/** Headless demo and integration-test fixture. All clients open their own real WebSocket. */
internal class LocalCollaboration(val relay: RelayServer, private val scope: CoroutineScope) {
    private val connections = mutableListOf<TransportConnection>()
    private val sessions = mutableListOf<DocumentSyncSession>()

    suspend fun connect(name: String, version: Int = 3): TransportConnection {
        val endpoint = URI.create("ws://127.0.0.1:${relay.port}/ws")
        return WebSocketTransport().connect(endpoint, ClientHandshake(listOf(version), UserIdentity(UserId.generate(), name)))
            .also(connections::add)
    }

    suspend fun create(host: TransportConnection): CreateSessionResponse =
        host.request(CreateSessionRequest(SharedProject(ProjectId.generate(), "PairSync demo"))).message as CreateSessionResponse

    suspend fun join(client: TransportConnection, room: CreateSessionResponse) {
        check(client.request(JoinSessionRequest(room.session.id, room.invitationToken)).message is JoinSessionResponse)
    }

    fun documents(client: TransportConnection, room: CreateSessionResponse, limits: SessionSyncLimits = SessionSyncLimits()) =
        DocumentSyncSession(client, room.session.id, AutomergeTextDocuments(), scope, limits).also(sessions::add)

    suspend fun close() {
        try {
            sessions.asReversed().forEach { it.close() }
        } finally {
            try {
                connections.asReversed().forEach { it.close() }
            } finally {
                relay.close()
            }
        }
    }
}

internal suspend fun withLocalRelay(
    config: RelayConfig = RelayConfig(port = 0),
    block: suspend LocalCollaboration.() -> Unit,
) = coroutineScope {
    val local = LocalCollaboration(RelayServer.start(config), this)
    try {
        local.block()
    } finally {
        withContext(NonCancellable) { local.close() }
    }
}
