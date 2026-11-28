@file:UseSerializers(SessionIdSerializer::class, DocumentIdSerializer::class, WireIntSerializer::class)

package dev.pairsync.protocol

import dev.pairsync.core.model.DocumentId
import dev.pairsync.core.model.SessionId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

@Serializable
@SerialName("document_subscribe")
data class DocumentSubscribe(val sessionId: SessionId, val documentId: DocumentId) : CorrelatedMessage

@Serializable
@SerialName("document_unsubscribe")
data class DocumentUnsubscribe(val sessionId: SessionId, val documentId: DocumentId) : CorrelatedMessage

@Serializable
@SerialName("document_snapshot")
data class DocumentSnapshot(
    val sessionId: SessionId,
    val documentId: DocumentId,
    val payload: BinaryPayload,
    val baseRevision: Int? = null,
    val updates: List<BinaryPayload> = emptyList(),
) : CorrelatedMessage {
    init {
        require(baseRevision != null || updates.isEmpty())
        require(baseRevision == null || baseRevision in 0..(Int.MAX_VALUE - updates.size))
    }
}

@Serializable
@SerialName("publish_document_snapshot")
data class PublishDocumentSnapshot(
    val sessionId: SessionId,
    val documentId: DocumentId,
    val payload: BinaryPayload,
    val expectedRevision: Int? = null,
) : CorrelatedMessage {
    init { require(expectedRevision == null || expectedRevision >= 0) }
}

@Serializable
@SerialName("sync_payload")
data class SyncPayload(
    val sessionId: SessionId,
    val documentId: DocumentId,
    val payload: BinaryPayload,
    val revision: Int? = null,
) : CorrelatedMessage {
    init { require(revision == null || revision > 0) }
}

@Serializable
@SerialName("sync_acknowledgement")
data class SyncAcknowledgement(
    val sessionId: SessionId,
    val documentId: DocumentId,
    val revision: Int? = null,
) : CorrelatedMessage {
    init { require(revision == null || revision >= 0) }
}
