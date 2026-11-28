package dev.pairsync.sync.automerge

import dev.pairsync.sync.InvalidSyncData
import dev.pairsync.sync.SyncLimitExceeded
import java.security.MessageDigest
import java.util.HexFormat

/**
 * The integration needs dependency hashes to distinguish missing predecessors from duplicates.
 * Inspect only the standard Automerge change header. Automerge decodes and applies all operations.
 */
internal class ChangeChunk private constructor(
    val hash: String,
    val dependencies: Set<String>,
    val bytes: ByteArray,
) {
    companion object {
        private val magic = byteArrayOf(0x85.toByte(), 0x6f, 0x4a, 0x83.toByte())
        private const val HASH_BYTES = 32

        fun readAll(bytes: ByteArray, limits: ReplicaLimits, maxChunks: Int = limits.maxChanges): List<ChangeChunk> {
            val chunks = mutableListOf<ChangeChunk>()
            val hex = HexFormat.of()
            val digest = MessageDigest.getInstance("SHA-256")
            var position = 0
            fun invalid(): Nothing = throw InvalidSyncData("Invalid Automerge change header")
            fun length(limit: Int): Int {
                var result = 0L
                for (shift in 0..28 step 7) {
                    if (position >= limit) invalid()
                    val octet = bytes[position++].toInt() and 255
                    result = result or ((octet and 127).toLong() shl shift)
                    if (octet < 128) {
                        if (result > Int.MAX_VALUE || (shift > 0 && octet == 0)) invalid()
                        return result.toInt()
                    }
                }
                invalid()
            }
            if (bytes.isEmpty()) invalid()
            while (position < bytes.size) {
                if (chunks.size == maxChunks) throw SyncLimitExceeded("Change count limit")
                val start = position
                if (bytes.size - start < 10 || !magic.indices.all { bytes[start + it] == magic[it] }) invalid()
                // Accept only uncompressed, individual changes (type 1), including in full snapshots.
                if (bytes[start + 8].toInt() != 1) invalid()
                position = start + 9
                val bodySize = length(bytes.size)
                if (bodySize > bytes.size - position) invalid()
                val end = position + bodySize
                if (end - start > limits.maxChangeBytes) throw SyncLimitExceeded("Change byte limit")
                digest.update(bytes, start + 8, end - start - 8)
                val hash = digest.digest()
                if (!(0 until 4).all { bytes[start + 4 + it] == hash[it] }) invalid()
                val count = length(end)
                if (count > (end - position) / HASH_BYTES) invalid()
                if (count > limits.maxDependenciesPerChange) throw SyncLimitExceeded("Change dependency limit")
                val dependencies = mutableSetOf<String>()
                repeat(count) {
                    if (!dependencies.add(hex.formatHex(bytes, position, position + HASH_BYTES))) invalid()
                    position += HASH_BYTES
                }
                if (position >= end) invalid()
                chunks.add(ChangeChunk(hex.formatHex(hash), dependencies, bytes.copyOfRange(start, end)))
                position = end
            }
            return chunks
        }
    }
}
