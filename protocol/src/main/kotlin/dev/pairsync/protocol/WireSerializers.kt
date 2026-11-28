package dev.pairsync.protocol

import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID
import dev.pairsync.core.model.ChatMessageId
import dev.pairsync.core.model.CursorPosition
import dev.pairsync.core.model.DocumentId
import dev.pairsync.core.model.ParticipantId
import dev.pairsync.core.model.ProjectId
import dev.pairsync.core.model.SessionId
import dev.pairsync.core.model.UserId
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive

internal fun <T, W> mappedSerializer(
    wire: KSerializer<W>,
    toWire: (T) -> W,
    fromWire: (W) -> T,
): KSerializer<T> = object : KSerializer<T> {
    override val descriptor = wire.descriptor

    override fun serialize(encoder: Encoder, value: T) = wire.serialize(encoder, toWire(value))

    override fun deserialize(decoder: Decoder): T = fromWire(wire.deserialize(decoder))
}

private object WireStringSerializer : KSerializer<String> {
    override val descriptor = PrimitiveSerialDescriptor("pairsync.String", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: String) = encoder.encodeString(value)

    override fun deserialize(decoder: Decoder): String {
        val primitive = (decoder as JsonDecoder).decodeJsonElement()
        if (primitive is JsonPrimitive && primitive.isString) return primitive.content
        throw SerializationException("Expected a JSON string")
    }
}

internal object WireIntSerializer : KSerializer<Int> {
    override val descriptor = PrimitiveSerialDescriptor("pairsync.Int", PrimitiveKind.INT)
    private val integer = Regex("-?(0|[1-9][0-9]*)")

    override fun serialize(encoder: Encoder, value: Int) = encoder.encodeInt(value)

    override fun deserialize(decoder: Decoder): Int {
        val primitive = (decoder as JsonDecoder).decodeJsonElement()
        if (primitive is JsonPrimitive && !primitive.isString && integer.matches(primitive.content)) {
            primitive.content.toIntOrNull()?.let { return it }
        }
        throw SerializationException("Expected a 32-bit JSON integer")
    }
}

private val uuidPattern = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

private object UuidSerializer : KSerializer<UUID> by mappedSerializer(
    WireStringSerializer,
    UUID::toString,
    {
        require(uuidPattern.matches(it)) { "Expected a UUID in 8-4-4-4-12 form" }
        UUID.fromString(it)
    },
)

internal object RequestIdSerializer : KSerializer<RequestId> by
    mappedSerializer(UuidSerializer, RequestId::value, ::RequestId)

internal object SessionIdSerializer : KSerializer<SessionId> by
    mappedSerializer(UuidSerializer, SessionId::value, ::SessionId)

internal object ParticipantIdSerializer : KSerializer<ParticipantId> by
    mappedSerializer(UuidSerializer, ParticipantId::value, ::ParticipantId)

internal object UserIdSerializer : KSerializer<UserId> by
    mappedSerializer(UuidSerializer, UserId::value, ::UserId)

internal object ProjectIdSerializer : KSerializer<ProjectId> by
    mappedSerializer(UuidSerializer, ProjectId::value, ::ProjectId)

internal object DocumentIdSerializer : KSerializer<DocumentId> by
    mappedSerializer(UuidSerializer, DocumentId::value, ::DocumentId)

internal object ChatMessageIdSerializer : KSerializer<ChatMessageId> by
    mappedSerializer(UuidSerializer, ChatMessageId::value, ::ChatMessageId)

internal object InstantSerializer : KSerializer<Instant> by mappedSerializer(
    WireStringSerializer,
    Instant::toString,
    {
        try {
            Instant.parse(it)
        } catch (_: DateTimeParseException) {
            throw SerializationException("Expected an ISO-8601 instant")
        }
    },
)

internal object CursorPositionSerializer : KSerializer<CursorPosition> by
    mappedSerializer(WireIntSerializer, CursorPosition::offset, ::CursorPosition)

internal object BinaryPayloadSerializer : KSerializer<BinaryPayload> by
    mappedSerializer(WireStringSerializer, BinaryPayload::toBase64, BinaryPayload::fromBase64)

internal object InvitationTokenSerializer : KSerializer<InvitationToken> by
    mappedSerializer(WireStringSerializer, InvitationToken::value, ::InvitationToken)
