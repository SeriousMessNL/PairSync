plugins {
    `java-library`
    kotlin("jvm")
}

dependencies {
    api(project(":transport-api"))
    implementation("io.ktor:ktor-client-cio:3.6.2")
    implementation("io.ktor:ktor-client-websockets:3.6.2")
    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}
