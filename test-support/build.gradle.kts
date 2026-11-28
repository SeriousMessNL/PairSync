plugins {
    kotlin("jvm")
}

dependencies {
    implementation(project(":sync-session"))
    implementation(project(":sync-crdt"))
    implementation(project(":transport-websocket"))
    implementation(project(":relay-server"))
    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}

tasks.register<JavaExec>("collaborativeDemo") {
    group = "application"
    description = "Run two independent CRDT clients against an ephemeral loopback relay"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("dev.pairsync.demo.CollaborativeEditingKt")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
}
