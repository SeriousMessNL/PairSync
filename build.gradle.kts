plugins {
    kotlin("jvm") version "2.4.21" apply false
    kotlin("plugin.serialization") version "2.4.21" apply false
    id("org.jetbrains.intellij.platform") version "2.20.1" apply false
}
allprojects {
    group = "dev.pairsync"
    version = "0.1.0-SNAPSHOT"
    repositories {
        mavenCentral()
    }
}
