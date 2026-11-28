package dev.pairsync.core.model
import java.util.UUID

@JvmInline
value class ParticipantId(val value: UUID) {
    companion object {
        fun generate(): ParticipantId = ParticipantId(UUID.randomUUID())
    }
}
@JvmInline
value class SessionId(val value: UUID) {
    companion object {
        fun generate(): SessionId = SessionId(UUID.randomUUID())
    }
}
@JvmInline
value class ProjectId(val value: UUID) {
    companion object {
        fun generate(): ProjectId = ProjectId(UUID.randomUUID())
    }
}
@JvmInline
value class FileId(val value: UUID) {
    companion object {
        fun generate(): FileId = FileId(UUID.randomUUID())
    }
}
@JvmInline
value class DocumentId(val value: UUID) {
    companion object {
        fun generate(): DocumentId = DocumentId(UUID.randomUUID())
    }
}

@JvmInline
value class UserId(val value: UUID) {
    companion object {
        fun generate(): UserId = UserId(UUID.randomUUID())
    }
}

@JvmInline
value class ChatMessageId(val value: UUID) {
    companion object {
        fun generate(): ChatMessageId = ChatMessageId(UUID.randomUUID())
    }
}
