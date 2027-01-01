// Native playback core: the Web Player's playback protocol (device registration, track
// resolution, Widevine licence transport, track-playback state reports, melody play reports)
// in plain Kotlin, with no Web Player page. Platforms plug in an HTTP client, a WebSocket, a
// token source and a small DRM player (see docs/api/NATIVE-PLAYBACK.md).
plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.kotlin.plugin.serialization")
}

kotlin {
    jvm {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
        }
        jvmTest.dependencies {
            implementation(project.dependencies.platform("org.junit:junit-bom:5.13.4"))
            implementation("org.junit.jupiter:junit-jupiter")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
            runtimeOnly("org.junit.platform:junit-platform-launcher")
        }
    }
}

tasks.named<Test>("jvmTest") {
    useJUnitPlatform()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
