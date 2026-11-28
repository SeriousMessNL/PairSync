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
