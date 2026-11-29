@file:UseSerializers(
    ChatMessageIdSerializer::class,
    CursorPositionSerializer::class,
    InstantSerializer::class,
    ParticipantIdSerializer::class,
    ParticipantSerializer::class,
    ProjectIdSerializer::class,
    SessionIdSerializer::class,
    UserIdSerializer::class,
)

package dev.pairsync.protocol

import java.time.Instant
import dev.pairsync.core.model.ChatMessage
import dev.pairsync.core.model.ChatMessageId
import dev.pairsync.core.model.ConnectionState
import dev.pairsync.core.model.CursorPosition
import dev.pairsync.core.model.Participant
import dev.pairsync.core.model.ParticipantId
import dev.pairsync.core.model.ProjectId
import dev.pairsync.core.model.SelectionRange
import dev.pairsync.core.model.Session
import dev.pairsync.core.model.SessionId
import dev.pairsync.core.model.SharedProject
import dev.pairsync.core.model.UserId
import dev.pairsync.core.model.UserIdentity
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

@Serializable
private data class WireIdentity(val id: UserId, val displayName: String)

internal object UserIdentitySerializer : KSerializer<UserIdentity> by mappedSerializer(
    WireIdentity.serializer(),
    { WireIdentity(it.id, it.displayName) },
    { UserIdentity(it.id, it.displayName) },
)

@Serializable
private data class WireProject(val id: ProjectId, val name: String)

internal object SharedProjectSerializer : KSerializer<SharedProject> by mappedSerializer(
    WireProject.serializer(),
    { WireProject(it.id, it.name) },
    { SharedProject(it.id, it.name) },
)

@Serializable
private enum class WireConnectionState(val domain: ConnectionState) {
    @SerialName("disconnected") DISCONNECTED(ConnectionState.DISCONNECTED),
    @SerialName("connecting") CONNECTING(ConnectionState.CONNECTING),
    @SerialName("connected") CONNECTED(ConnectionState.CONNECTED),
    @SerialName("reconnecting") RECONNECTING(ConnectionState.RECONNECTING),
    @SerialName("failed") FAILED(ConnectionState.FAILED),
}

@Serializable
private data class WireParticipant(
    val id: ParticipantId,
    val displayName: String,
    val connectionState: WireConnectionState,
    @Serializable(with = WireIntSerializer::class)
    val colorSlot: Int? = null,
)

internal object ParticipantSerializer : KSerializer<Participant> by mappedSerializer(
    WireParticipant.serializer(),
    { participant ->
        WireParticipant(
            participant.id,
            participant.displayName,
            WireConnectionState.entries.first { it.domain == participant.connectionState },
            participant.colorSlot,
        )
    },
    { Participant(it.id, it.displayName, it.connectionState.domain, it.colorSlot) },
)

@Serializable
private data class WireSession(
    val id: SessionId,
    val projectId: ProjectId,
    val hostId: ParticipantId,
    val participants: List<Participant>,
)

internal object SessionSerializer : KSerializer<Session> by mappedSerializer(
    WireSession.serializer(),
    { WireSession(it.id, it.projectId, it.hostId, it.participants.values.toList()) },
    { wire ->
        val participants = wire.participants.associateBy(Participant::id)
        require(wire.participants.size == participants.size) { "Duplicate participant IDs" }
        Session(wire.id, wire.projectId, wire.hostId, participants)
    },
)

@Serializable
private data class WireSelection(val start: CursorPosition, val endExclusive: CursorPosition)

internal object SelectionRangeSerializer : KSerializer<SelectionRange> by mappedSerializer(
    WireSelection.serializer(),
    { WireSelection(it.start, it.endExclusive) },
    { SelectionRange(it.start, it.endExclusive) },
)

@Serializable
private data class WireChatMessage(
    val id: ChatMessageId,
    val senderId: ParticipantId,
    val text: String,
    val sentAt: Instant,
)

internal object ChatMessageSerializer : KSerializer<ChatMessage> by mappedSerializer(
    WireChatMessage.serializer(),
    { WireChatMessage(it.id, it.senderId, it.text, it.sentAt) },
    { ChatMessage(it.id, it.senderId, it.text, it.sentAt) },
)
