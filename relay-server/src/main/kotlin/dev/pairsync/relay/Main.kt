package dev.pairsync.relay

import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.runBlocking

fun main() {
    val config = RelayConfig.fromEnvironment()
    val relay = runBlocking { RelayServer.start(config) }
    Runtime.getRuntime().addShutdownHook(Thread {
        runBlocking { relay.close() }
    })
    println("PairSync relay listening on ${config.host}:${relay.port}${RelayServer.ENDPOINT}")
    CountDownLatch(1).await()
}
