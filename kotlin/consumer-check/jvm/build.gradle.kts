plugins {
    kotlin("jvm") version "2.4.21"
    application
}

kotlin { jvmToolchain(25) }

dependencies {
    implementation("dev.edde746:mpv-engine-desktop:${providers.gradleProperty("mpvVersion").get()}")
}

// Compose Multiplatform 1.12.1's org.jetbrains.compose.runtime:runtime-desktop and runtime-saveable-desktop are jars
// without classes named like androidx.compose.runtime's, which hold them: two files of one name in lib/. Every app on
// that Compose gets both, whatever the engine's own modules; dropping the empty ones leaves the check to them.
configurations.runtimeClasspath {
    exclude(group = "org.jetbrains.compose.runtime", module = "runtime-desktop")
    exclude(group = "org.jetbrains.compose.runtime", module = "runtime-saveable-desktop")
}

application {
    mainClass = "consumer.MainKt"
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}
