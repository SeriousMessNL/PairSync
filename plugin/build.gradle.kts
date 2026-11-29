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
    implementation("com.fasterxml.jackson.core:jackson-core:2.22.4")
    for (module in listOf("sync-session", "sync-crdt", "transport-websocket")) {
        implementation(project(":$module")) {
            exclude(group = "org.jetbrains.kotlin")
            exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core")
            exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core-jvm")
            exclude(group = "org.slf4j")
        }
    }
    testImplementation("junit:junit:4.13.2")
    testImplementation(project(":relay-server")) {
        exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core")
        exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core-jvm")
    }
    intellijPlatform {
        rustRover("2026.3.1")
        testFramework(org.jetbrains.intellij.platform.gradle.TestFrameworkType.Platform)
    }
}

intellijPlatform {
    pluginVerification {
        ides { create(org.jetbrains.intellij.platform.gradle.IntelliJPlatformType.RustRover, "2026.3.1") }
    }
}
kotlin {
    jvmToolchain(25)
    compilerOptions { jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.NO_COMPATIBILITY) }
}

tasks.processResources {
    val pluginVersion = project.version.toString()
    inputs.property("pairsyncVersion", pluginVersion)
    filesMatching("pairsync-version.txt") { expand("version" to pluginVersion) }
}

tasks.register<Jar>("sandboxExercise") {
    dependsOn(tasks.testClasses)
    archiveFileName.set("sandbox-exercise.jar")
    from(sourceSets.test.get().output) { include("dev/pairsync/plugin/SandboxExercise*.class") }
    from("src/demo/resources")
}
