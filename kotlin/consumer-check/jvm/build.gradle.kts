plugins {
    kotlin("jvm") version "2.4.21"
    application
}

kotlin { jvmToolchain(25) }

dependencies {
    implementation("dev.edde746:mpv-engine-desktop:${providers.gradleProperty("mpvVersion").get()}")
}

application {
    mainClass = "consumer.MainKt"
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}
