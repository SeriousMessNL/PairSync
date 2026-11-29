@file:UseSerializers(
    SharedProjectSerializer::class,
    SessionSerializer::class,
    SessionIdSerializer::class,
    ParticipantSerializer::class,
    ParticipantIdSerializer::class,
    InvitationTokenSerializer::class,
)

package dev.pairsync.protocol

import dev.pairsync.core.model.Participant
import dev.pairsync.core.model.ParticipantId
import dev.pairsync.core.model.Session
import dev.pairsync.core.model.SessionId
import dev.pairsync.core.model.SharedProject
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

@Serializable
@SerialName("create_session_request")
data class CreateSessionRequest(val project: SharedProject) : CorrelatedMessage

@Serializable
@SerialName("create_session_response")
data class CreateSessionResponse(
    val session: Session,
    val selfId: ParticipantId,
    val invitationToken: InvitationToken,
    val projectName: String? = null,
) : CorrelatedMessage {
    init {
        require(selfId == session.hostId) { "selfId must be the new session host" }
        require(projectName == null || projectName.isNotBlank() && projectName.length <= 80)
    }
}

@Serializable
@SerialName("join_session_request")
data class JoinSessionRequest(val sessionId: SessionId, val invitationToken: InvitationToken) : CorrelatedMessage

@Serializable
@SerialName("join_session_response")
data class JoinSessionResponse(val session: Session, val selfId: ParticipantId, val projectName: String? = null) : CorrelatedMessage {
    init {
        require(session.hasParticipant(selfId)) { "selfId must be in the session" }
        require(projectName == null || projectName.isNotBlank() && projectName.length <= 80)
    }
}

@Serializable
@SerialName("leave_session")
data class LeaveSession(val sessionId: SessionId) : CorrelatedMessage

@Serializable
@SerialName("participant_joined")
data class ParticipantJoined(val sessionId: SessionId, val participant: Participant) : ProtocolMessage

@Serializable
@SerialName("participant_left")
data class ParticipantLeft(val sessionId: SessionId, val participantId: ParticipantId) : ProtocolMessage

@Serializable
@SerialName("participant_updated")
data class ParticipantUpdated(val sessionId: SessionId, val participant: Participant) : ProtocolMessage

@Serializable
@SerialName("update_participant")
data class UpdateParticipant(val sessionId: SessionId, val displayName: String) : CorrelatedMessage {
    init {
        require(displayName.isNotBlank())
    }
}

@Serializable
@SerialName("session_ended")
data class SessionEnded(val sessionId: SessionId) : ProtocolMessage

@Serializable
@SerialName("command_acknowledgement")
data class CommandAcknowledgement(val sessionId: SessionId) : CorrelatedMessage
