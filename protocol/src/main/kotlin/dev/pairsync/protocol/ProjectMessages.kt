@file:UseSerializers(SessionIdSerializer::class, DocumentIdSerializer::class, WireIntSerializer::class)

package dev.pairsync.protocol

import dev.pairsync.core.model.DocumentId
import dev.pairsync.core.model.SessionId
import java.util.Locale
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

object ProjectLimits {
    const val ENTRIES = 384
    const val PATH_LENGTH = 180
    const val FILE_BYTES = 4 * 1024 * 1024
    const val TOTAL_BYTES = 32 * 1024 * 1024
    const val TEXT_BYTES = 96 * 1024
    const val CHUNK_BYTES = 48 * 1024
}

private val reserved = Regex("(?i)(CON|PRN|AUX|NUL|COM[0-9¹²³]|LPT[0-9¹²³]|CONIN\\$|CONOUT\\$)")
private val digest = Regex("[0-9a-f]{64}")
private val identifier = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

fun validateProjectPath(path: String) {
    require(path.length in 1..ProjectLimits.PATH_LENGTH)
    require(path.split('/').all { segment ->
        segment.isNotEmpty() && segment !in listOf(".", "..") &&
            !segment.endsWith('.') && !segment.endsWith(' ') &&
            !reserved.matches(segment.substringBefore('.').trimEnd()) &&
            segment.none { it.isISOControl() || it.isSurrogate() || it in "\\:<>|?*\"" }
    }) { "Unsafe project path" }
}

fun projectPathKey(path: String): String =
    java.text.Normalizer.normalize(path, java.text.Normalizer.Form.NFC).uppercase(Locale.ROOT)

@Serializable
enum class ProjectEntryKind { DIRECTORY, TEXT, BINARY }

@Serializable
data class ProjectEntry(
    val path: String,
    val fileId: String,
    val kind: ProjectEntryKind,
    val bytes: Int = 0,
    val sha256: String? = null,
    val documentId: DocumentId? = null,
) {
    init {
        validateProjectPath(path)
        require(identifier.matches(fileId))
        require(bytes in 0..ProjectLimits.FILE_BYTES)
        require(if (kind == ProjectEntryKind.DIRECTORY) bytes == 0 && sha256 == null else sha256?.matches(digest) == true)
        require((kind == ProjectEntryKind.TEXT) == (documentId != null))
        require(kind != ProjectEntryKind.TEXT || bytes <= ProjectLimits.TEXT_BYTES)
    }
}

@Serializable
data class ProjectManifest(val revision: Int, val entries: List<ProjectEntry>) {
    init {
        require(revision >= 0 && entries.size <= ProjectLimits.ENTRIES)
        require(entries.sumOf { it.bytes.toLong() } <= ProjectLimits.TOTAL_BYTES)
        require(entries.zipWithNext().all { (a, b) -> a.path < b.path })
        require(entries.map { projectPathKey(it.path) }.toSet().size == entries.size)
        require(entries.map { it.fileId }.toSet().size == entries.size)
        val documents = entries.mapNotNull { it.documentId }
        require(documents.toSet().size == documents.size)
        val directories = entries.filter { it.kind == ProjectEntryKind.DIRECTORY }.mapTo(hashSetOf()) { it.path }
        require(entries.all { '/' !in it.path || it.path.substringBeforeLast('/') in directories })
        require(revision != 0 || entries.isEmpty())
    }

    companion object {
        val EMPTY = ProjectManifest(0, emptyList())
    }
}

@Serializable
sealed interface ProjectMessage : ProtocolMessage

@Serializable
@SerialName("project_manifest_get")
data class GetProjectManifest(val sessionId: SessionId) : CorrelatedMessage, ProjectMessage

@Serializable
@SerialName("project_manifest_publish")
data class PublishProjectManifest(val sessionId: SessionId, val manifest: ProjectManifest) : CorrelatedMessage, ProjectMessage

@Serializable
@SerialName("project_manifest")
data class ProjectManifestReply(val sessionId: SessionId, val manifest: ProjectManifest) : CorrelatedMessage, ProjectMessage

@Serializable
@SerialName("project_manifest_changed")
data class ProjectManifestChanged(val sessionId: SessionId, val manifest: ProjectManifest) : ProjectMessage

@Serializable
data class ProjectChunkKey(val revision: Int, val fileId: String, val transferId: String, val offset: Int) {
    init {
        require(revision > 0 && identifier.matches(fileId) && identifier.matches(transferId))
        require(offset in 0 until ProjectLimits.FILE_BYTES && offset % ProjectLimits.CHUNK_BYTES == 0)
    }
}

@Serializable
@SerialName("project_chunk_get")
data class GetProjectChunk(val sessionId: SessionId, val chunk: ProjectChunkKey) : CorrelatedMessage, ProjectMessage

@Serializable
@SerialName("project_chunk_demand")
data class ProjectChunkDemand(val sessionId: SessionId, val chunk: ProjectChunkKey, val ticket: String) : ProjectMessage {
    init { require(identifier.matches(ticket)) }
}

@Serializable
@SerialName("project_chunk_supply")
data class SupplyProjectChunk(val sessionId: SessionId, val ticket: String, val data: BinaryPayload?) : CorrelatedMessage, ProjectMessage {
    init { require(identifier.matches(ticket) && (data == null || data.byteSize in 1..ProjectLimits.CHUNK_BYTES)) }
}

@Serializable
@SerialName("project_chunk")
data class ProjectChunkReply(val sessionId: SessionId, val chunk: ProjectChunkKey, val data: BinaryPayload) : CorrelatedMessage, ProjectMessage {
    init { require(data.byteSize in 1..ProjectLimits.CHUNK_BYTES) }
}

@Serializable
@SerialName("project_transfer_cancel")
data class CancelProjectTransfer(val sessionId: SessionId, val transferId: String) : CorrelatedMessage, ProjectMessage {
    init { require(identifier.matches(transferId)) }
}


@Serializable
@SerialName("project_document_needed")
data class ProjectDocumentNeeded(val sessionId: SessionId, val documentId: DocumentId) : ProjectMessage
