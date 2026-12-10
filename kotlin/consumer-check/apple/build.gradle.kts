plugins {
    kotlin("multiplatform") version "2.4.21"
}

kotlin {
    macosArm64 { binaries.executable() }
    macosX64 { binaries.executable() }
    iosSimulatorArm64 { binaries.executable() }

    sourceSets {
        commonMain.dependencies {
            implementation("dev.edde746:mpv-engine-core:${providers.gradleProperty("mpvVersion").get()}")
        }
    }
}
