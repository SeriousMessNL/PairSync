package dev.pairsync.protocol

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.StreamReadConstraints
import com.fasterxml.jackson.core.StreamReadFeature
import java.io.IOException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import kotlinx.serialization.modules.SerializersModule

class ProtocolDecodeException internal constructor(
    val code: ProtocolErrorCode,
    val requestId: RequestId?,
    message: String,
) : IllegalArgumentException(message)

/** Encodes and decodes one complete protocol envelope. */
object ProtocolCodec {
    private class UnknownType : SerializationException()

    @OptIn(ExperimentalSerializationApi::class)
    private val json = Json {
        // Use the generated sealed serializer to resolve the names carried in the envelope.
        useArrayPolymorphism = true
        maxNestingDepth = 32
        serializersModule = SerializersModule {
            polymorphicDefaultDeserializer(ProtocolMessage::class) { throw UnknownType() }
        }
    }

    private val envelopeFields = setOf("version", "type", "requestId", "payload")
    private val bootstrapTypes = setOf(CLIENT_HANDSHAKE_TYPE, SERVER_HANDSHAKE_TYPE, PROTOCOL_ERROR_TYPE)
    private val messageSerializer = ProtocolMessage.serializer()
    private val strictJson = JsonFactory.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
        .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32).build())
        .build()

    fun encode(envelope: ProtocolEnvelope): String {
        val message = when (val original = envelope.message) {
            is ClientHandshake -> original.copy(supportedVersions = original.supportedVersions.toList())
            is ProtocolError -> original.copy(supportedVersions = original.supportedVersions?.toList())
            is DocumentSnapshot -> original.copy(updates = original.updates.toList())
            is PresenceUpdate -> original.copy(active = original.active?.let(::copyPresence))
            is PresenceUpdated -> original.copy(active = original.active?.let(::copyPresence))
            is ServerHandshake -> {
                require(original.selectedVersion in ProtocolVersion.supportedVersions) { "Unsupported selected version" }
                original
            }
            else -> original
        }
        val (type, payload) = json.encodeToJsonElement(messageSerializer, message).jsonArray
        require(supportsEnvelope(envelope.version, (type as JsonPrimitive).content)) { "Unsupported envelope version" }
        return buildJsonObject {
            put("version", envelope.version)
            put("type", type)
            envelope.requestId?.let { put("requestId", json.encodeToJsonElement(RequestIdSerializer, it)) }
            put("payload", payload)
        }.toString()
    }

    fun decode(text: String): ProtocolEnvelope {
        var requestId: RequestId? = null
        try {
            strictJson.createParser(text).use { parser ->
                while (parser.nextToken() != null) parser.finishToken()
            }
            val envelope = json.parseToJsonElement(text) as? JsonObject
                ?: throw SerializationException("Expected an envelope object")
            requestId = envelope["requestId"]?.let { json.decodeFromJsonElement(RequestIdSerializer, it) }
            val version = json.decodeFromJsonElement(WireIntSerializer, envelope.getValueOrThrow("version"))
            val type = envelope["type"] as? JsonPrimitive
            require(type != null && type.isString && type.content.isNotBlank())
            val payload = envelope["payload"] as? JsonObject
                ?: throw SerializationException("Expected a payload object")
            require(version > 0)
            if (!supportsEnvelope(version, type.content)) {
                throw unsupportedVersion(requestId)
            }
            require(envelope.keys.all { it in envelopeFields })
            if (version < ProtocolVersion.PROJECT_NAME &&
                type.content in setOf("create_session_response", "join_session_response")) {
                require("projectName" !in payload)
            }
            if (version == 2) {
                // The v2 schema also rejects the new member names when explicitly null or empty.
                when (type.content) {
                    "document_snapshot" -> require("baseRevision" !in payload && "updates" !in payload)
                    "publish_document_snapshot" -> require("expectedRevision" !in payload)
                    "sync_payload", "sync_acknowledgement" -> require("revision" !in payload)
                }
            }
            val message = json.decodeFromJsonElement(messageSerializer, JsonArray(listOf(type, payload)))
            if (message is ServerHandshake && message.selectedVersion !in ProtocolVersion.supportedVersions) {
                throw unsupportedVersion(requestId)
            }
            return ProtocolEnvelope(message, requestId, version)
        } catch (error: ProtocolDecodeException) {
            throw error
        } catch (_: UnknownType) {
            throw ProtocolDecodeException(ProtocolErrorCode.UNKNOWN_MESSAGE_TYPE, requestId, "Unknown message type")
        } catch (_: IOException) {
            throw ProtocolDecodeException(ProtocolErrorCode.MALFORMED_MESSAGE, null, "Malformed message")
        } catch (_: IllegalArgumentException) {
            throw ProtocolDecodeException(ProtocolErrorCode.MALFORMED_MESSAGE, requestId, "Malformed message")
        }
    }

    private fun JsonObject.getValueOrThrow(name: String) =
        this[name] ?: throw SerializationException("Missing envelope field")

    private fun copyPresence(active: ActiveDocumentPresence) =
        active.copy(heads = active.heads.toList(), carets = active.carets.toList())

    private fun unsupportedVersion(requestId: RequestId?) =
        ProtocolDecodeException(ProtocolErrorCode.UNSUPPORTED_VERSION, requestId, "Unsupported protocol version")

    private fun supportsEnvelope(version: Int, type: String): Boolean =
        (version in ProtocolVersion.supportedVersions && (!type.startsWith("project_") || version >= 4) &&
            (!type.startsWith("presence_") || version >= ProtocolVersion.PRESENCE)) ||
            (version == ProtocolVersion.BOOTSTRAP && type in bootstrapTypes)
}
