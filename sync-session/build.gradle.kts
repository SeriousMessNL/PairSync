plugins {
    `java-library`
    kotlin("jvm")
}

dependencies {
    api(project(":sync-api"))
    api(project(":transport-api"))
}

kotlin { jvmToolchain(21) }
