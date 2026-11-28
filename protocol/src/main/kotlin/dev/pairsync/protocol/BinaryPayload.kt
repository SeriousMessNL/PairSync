package dev.pairsync.protocol

import java.util.Base64
import kotlinx.serialization.Serializable

/** Opaque bytes stored as immutable, canonical Base64. */
@JvmInline
@Serializable(with = BinaryPayloadSerializer::class)
value class BinaryPayload private constructor(private val base64: String) {
    val byteSize: Int
        get() = (base64.length / 4) * 3 - if (base64.endsWith("==")) 2 else if (base64.endsWith('=')) 1 else 0

    fun toByteArray(): ByteArray = Base64.getDecoder().decode(base64)

    override fun toString(): String = "BinaryPayload"

    internal fun toBase64(): String = base64

    companion object {
        fun fromBytes(bytes: ByteArray): BinaryPayload =
            BinaryPayload(Base64.getEncoder().encodeToString(bytes))

        internal fun fromBase64(text: String): BinaryPayload {
            val canonical = fromBytes(Base64.getDecoder().decode(text))
            require(canonical.base64 == text) { "payload must be canonical Base64" }
            return canonical
        }
    }
}
