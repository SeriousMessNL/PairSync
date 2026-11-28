package dev.pairsync.relay

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

data class RelayConfig(
    val host: String = "127.0.0.1",
    val port: Int = 8080,
    val maxConnections: Int = 32,
    val maxSessions: Int = 8,
    val maxParticipantsPerSession: Int = 8,
    val maxDocumentsPerSession: Int = 16,
    val maxRetainedSnapshotBytes: Int = 8 * 1024 * 1024,
    val maxMessageBytes: Int = 262_144,
    val queueCapacity: Int = 16,
    val maxPendingSyncAcks: Int = 32,
    val handshakeTimeout: Duration = 5.seconds,
    val heartbeatInterval: Duration = 15.seconds,
    val ioTimeout: Duration = 5.seconds,
    val shutdownTimeout: Duration = 2.seconds,
    val maxUpdatesPerDocument: Int = 256,
) {
    init {
        require(host.isNotBlank() && port in 0..65535)
        require(listOf(
            maxConnections, maxSessions, maxParticipantsPerSession, maxDocumentsPerSession, maxUpdatesPerDocument,
            maxRetainedSnapshotBytes, maxMessageBytes, queueCapacity, maxPendingSyncAcks,
        ).all { it > 0 })
        require(listOf(handshakeTimeout, heartbeatInterval, ioTimeout, shutdownTimeout)
            .all { it.isFinite() && it.inWholeMilliseconds > 0 })
    }

    companion object {
        fun fromEnvironment(environment: Map<String, String> = System.getenv()): RelayConfig {
            val defaults = RelayConfig()
            fun number(name: String, default: Int): Int =
                environment[name]?.let { requireNotNull(it.toIntOrNull()) { "Invalid integer for $name" } } ?: default
            return RelayConfig(
                host = environment["PAIRSYNC_HOST"] ?: defaults.host,
                port = number("PAIRSYNC_PORT", defaults.port),
                maxConnections = number("PAIRSYNC_MAX_CONNECTIONS", defaults.maxConnections),
                maxSessions = number("PAIRSYNC_MAX_SESSIONS", defaults.maxSessions),
                maxParticipantsPerSession = number("PAIRSYNC_MAX_PARTICIPANTS", defaults.maxParticipantsPerSession),
                maxDocumentsPerSession = number("PAIRSYNC_MAX_DOCUMENTS", defaults.maxDocumentsPerSession),
                maxUpdatesPerDocument = number("PAIRSYNC_MAX_UPDATES", defaults.maxUpdatesPerDocument),
                maxRetainedSnapshotBytes = number("PAIRSYNC_MAX_SNAPSHOT_BYTES", defaults.maxRetainedSnapshotBytes),
                maxMessageBytes = number("PAIRSYNC_MAX_MESSAGE_BYTES", defaults.maxMessageBytes),
                queueCapacity = number("PAIRSYNC_QUEUE_CAPACITY", defaults.queueCapacity),
                maxPendingSyncAcks = number("PAIRSYNC_MAX_PENDING_SYNC_ACKS", defaults.maxPendingSyncAcks),
                handshakeTimeout = number("PAIRSYNC_HANDSHAKE_TIMEOUT_MS", 5000).milliseconds,
                heartbeatInterval = number("PAIRSYNC_HEARTBEAT_INTERVAL_MS", 15000).milliseconds,
                ioTimeout = number("PAIRSYNC_IO_TIMEOUT_MS", 5000).milliseconds,
                shutdownTimeout = number("PAIRSYNC_SHUTDOWN_TIMEOUT_MS", 2000).milliseconds,
            )
        }
    }
}
