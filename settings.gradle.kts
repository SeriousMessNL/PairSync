plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
rootProject.name = "pairsync"
include(
    "core",
    "protocol",
    "sync-api",
    "sync-crdt",
    "sync-session",
    "transport-api",
    "transport-websocket",
    "relay-server",
    "test-support",
    "plugin"
)
