package dev.pairsync.core.model
data class Participant(val id: ParticipantId, val displayName: String, val connectionState: ConnectionState = ConnectionState.DISCONNECTED) {
    init {
        require(displayName.isNotBlank()) { "displayName cannot be blank" }
    }
}