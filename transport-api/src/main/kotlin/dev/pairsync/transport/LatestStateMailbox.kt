package dev.pairsync.transport

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select

/** One pending transient value per key, with reliable messages selected first. */
class LatestStateMailbox<K, V : Any>(reliableCapacity: Int, private val latestCapacity: Int) {
    init {
        require(reliableCapacity > 0 && latestCapacity > 0)
    }

    val reliable = Channel<V>(reliableCapacity)
    private val ready = Channel<Unit>(Channel.CONFLATED)
    private val latest = linkedMapOf<K, V>()
    private var accepting = true

    @Synchronized
    fun offer(key: K, value: V) {
        if (!accepting) return
        if (key !in latest && latest.size == latestCapacity) latest.remove(latest.keys.first())
        latest[key] = value
        ready.trySend(Unit)
    }

    @Synchronized
    fun remove(key: K) {
        latest.remove(key)
    }

    @Synchronized
    fun close() {
        accepting = false
        latest.clear()
        reliable.close()
        ready.close()
    }

    @Synchronized
    private fun poll(): V? {
        val next = latest.entries.firstOrNull() ?: return null
        val value = next.value
        latest.remove(next.key)
        if (latest.isNotEmpty()) ready.trySend(Unit)
        return value
    }

    suspend fun receive(): V? {
        while (true) {
            // Select is biased. The second check covers a reliable write racing the wake-up.
            select {
                reliable.onReceiveCatching { it.getOrNull() to true }
                ready.onReceiveCatching { null to it.isClosed }
            }.let { (value, done) ->
                if (done) return value
            }
            val durable = reliable.tryReceive()
            if (durable.isClosed) return null
            durable.getOrNull()?.let {
                ready.trySend(Unit)
                return it
            }
            poll()?.let { return it }
        }
    }
}
