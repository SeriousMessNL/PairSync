@file:UseSerializers(SessionIdSerializer::class, DocumentIdSerializer::class)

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
) : CorrelatedMessage

@Serializable
@SerialName("publish_document_snapshot")
data class PublishDocumentSnapshot(
    val sessionId: SessionId,
    val documentId: DocumentId,
    val payload: BinaryPayload,
) : CorrelatedMessage

@Serializable
@SerialName("sync_payload")
data class SyncPayload(
    val sessionId: SessionId,
    val documentId: DocumentId,
    val payload: BinaryPayload,
) : CorrelatedMessage

@Serializable
@SerialName("sync_acknowledgement")
data class SyncAcknowledgement(val sessionId: SessionId, val documentId: DocumentId) : CorrelatedMessage
