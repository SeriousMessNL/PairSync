@file:UseSerializers(
    SessionIdSerializer::class,
    DocumentIdSerializer::class,
    ParticipantIdSerializer::class,
    CursorPositionSerializer::class,
    SelectionRangeSerializer::class,
)

package dev.pairsync.protocol

import dev.pairsync.core.model.CursorPosition
import dev.pairsync.core.model.DocumentId
import dev.pairsync.core.model.ParticipantId
import dev.pairsync.core.model.SelectionRange
import dev.pairsync.core.model.SessionId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

const val MAX_PRESENCE_CARETS = 8
const val MAX_PRESENCE_HEADS = 64

// Automerge 0.8 cursor string format used by the Java 0.0.9 binding.
private val operationAnchor = Regex("-?([1-9][0-9]{0,19})@(?:[0-9a-f]{2}){1,64}")
private val changeHash = Regex("[0-9a-f]{64}")

private fun validAnchor(value: String): Boolean {
    if (value == "s" || value == "e") return true
    val match = operationAnchor.matchEntire(value) ?: return false
    return match.groupValues[1].toULongOrNull() != null
}

@Serializable
data class PresenceCaret(val caret: String, val start: String? = null, val end: String? = null) {
    init {
        require(validAnchor(caret))
        require((start == null) == (end == null))
        require(start == null || validAnchor(start) && validAnchor(checkNotNull(end)))
    }
}

@Serializable
data class ActiveDocumentPresence(
    val documentId: DocumentId,
    val heads: List<String>,
    val carets: List<PresenceCaret>,
    val focused: Boolean,
) {
    init {
        require(heads.size in 1..MAX_PRESENCE_HEADS && heads.all(changeHash::matches))
        require(heads.toSet().size == heads.size)
        require(carets.size in 1..MAX_PRESENCE_CARETS)
    }
}

@Serializable
@SerialName("presence_update")
data class PresenceUpdate(val sessionId: SessionId, val active: ActiveDocumentPresence?) : ProtocolMessage

@Serializable
@SerialName("presence_updated")
data class PresenceUpdated(
    val sessionId: SessionId,
    val participantId: ParticipantId,
    @Serializable(with = WireIntSerializer::class)
    val sequence: Int,
    val active: ActiveDocumentPresence?,
) : ProtocolMessage {
    init {
        require(sequence > 0)
    }
}

@Serializable
@SerialName("cursor_update")
data class CursorUpdate(
    val sessionId: SessionId,
    val documentId: DocumentId,
    val position: CursorPosition,
) : ProtocolMessage

@Serializable
@SerialName("cursor_updated")
data class CursorUpdated(
    val sessionId: SessionId,
    val documentId: DocumentId,
    val participantId: ParticipantId,
    val position: CursorPosition,
) : ProtocolMessage

@Serializable
@SerialName("selection_update")
data class SelectionUpdate(
    val sessionId: SessionId,
    val documentId: DocumentId,
    val selection: SelectionRange?,
) : ProtocolMessage

@Serializable
@SerialName("selection_updated")
data class SelectionUpdated(
    val sessionId: SessionId,
    val documentId: DocumentId,
    val participantId: ParticipantId,
    val selection: SelectionRange?,
) : ProtocolMessage
