plugins {
    `java-library`
    kotlin("jvm")
}

dependencies {
    api(project(":sync-api"))
    implementation("org.automerge:automerge:0.0.9")
    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}

tasks.register<Test>("testJava25") {
    description = "Run the CRDT suite and isolated classloader probe on Java 25"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
    useJUnitPlatform()
}
