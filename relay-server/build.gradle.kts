plugins {
    application
    kotlin("jvm")
}

dependencies {
    implementation(project(":protocol"))
    implementation(project(":transport-api"))
    implementation("io.ktor:ktor-server-cio:3.6.2")
    implementation("io.ktor:ktor-server-websockets:3.6.2")
    runtimeOnly("org.slf4j:slf4j-nop:2.0.20")
    testImplementation(project(":transport-websocket"))
    testImplementation("io.ktor:ktor-client-cio:3.6.2")
    testImplementation("io.ktor:ktor-client-websockets:3.6.2")
    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(21)
}

application {
    mainClass.set("dev.pairsync.relay.MainKt")
}

tasks.test {
    useJUnitPlatform()
}
