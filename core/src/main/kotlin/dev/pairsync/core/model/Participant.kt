package dev.pairsync.core.model
data class Participant(
    val id: ParticipantId,
    val displayName: String,
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val colorSlot: Int? = null,
) {
    init {
        require(displayName.isNotBlank()) { "displayName cannot be blank" }
        require(colorSlot == null || colorSlot >= 0) { "Invalid participant color slot" }
    }
}
