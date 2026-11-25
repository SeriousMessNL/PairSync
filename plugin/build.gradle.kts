plugins {
    kotlin("jvm")
    id("org.jetbrains.intellij.platform")
}
repositories {
    intellijPlatform {
        defaultRepositories()
    }
}
dependencies {
    intellijPlatform {
        rustRover("2026.3.1")
    }
}
kotlin {
    jvmToolchain(25)
}