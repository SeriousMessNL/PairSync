package dev.pairsync.core.model

import java.util.Collections

class Session(
    val id: SessionId,
    val projectId: ProjectId,
    val hostId: ParticipantId,
    participants: Map<ParticipantId, Participant>,
) {
    val participants: Map<ParticipantId, Participant> = Collections.unmodifiableMap(LinkedHashMap(participants))

    init {
        require(hostId in this.participants) { "Host participant not found in session participants" }
        require(this.participants.all { (id, participant) -> participant.id == id }) {
            "Participant map keys must match participant IDs"
        }
    }

    fun getParticipant(participantId: ParticipantId): Participant? = participants[participantId]

    fun hasParticipant(participantId: ParticipantId): Boolean = participants.containsKey(participantId)

    fun addParticipant(participant: Participant): Session {
        require(!hasParticipant(participant.id)) { "Participant already exists in session" }
        return copy(participants = participants + (participant.id to participant))
    }

    fun removeParticipant(participantId: ParticipantId): Session {
        require(hasParticipant(participantId)) { "Participant does not exist in session" }
        require(hostId != participantId) { "Host participant cannot leave session" }
        return copy(participants = participants - participantId)
    }

    fun updateParticipant(participant: Participant): Session {
        require(hasParticipant(participant.id)) { "Participant does not exist in session" }
        return copy(participants = participants + (participant.id to participant))
    }

    fun isHost(participantId: ParticipantId): Boolean = hostId == participantId

    fun copy(
        id: SessionId = this.id,
        projectId: ProjectId = this.projectId,
        hostId: ParticipantId = this.hostId,
        participants: Map<ParticipantId, Participant> = this.participants,
    ): Session = Session(id, projectId, hostId, participants)

    operator fun component1(): SessionId = id
    operator fun component2(): ProjectId = projectId
    operator fun component3(): ParticipantId = hostId
    operator fun component4(): Map<ParticipantId, Participant> = participants

    override fun equals(other: Any?): Boolean =
        this === other || (other is Session &&
            id == other.id &&
            projectId == other.projectId &&
            hostId == other.hostId &&
            participants == other.participants)

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + projectId.hashCode()
        result = 31 * result + hostId.hashCode()
        return 31 * result + participants.hashCode()
    }

    override fun toString(): String =
        "Session(id=$id, projectId=$projectId, hostId=$hostId, participants=$participants)"
}
