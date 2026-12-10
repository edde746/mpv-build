plugins {
    kotlin("multiplatform") version "2.4.21"
}

val engineCore = "dev.edde746:mpv-engine-core:${providers.gradleProperty("mpvVersion").get()}"

kotlin {
    macosArm64 {
        binaries.executable()
        // The engine API as Swift sees it: an app's framework exports it, and run.sh type-checks swift/ against it.
        binaries.framework {
            baseName = "MpvEngineCore"
            export(engineCore)
        }
    }
    macosX64 { binaries.executable() }
    iosSimulatorArm64 { binaries.executable() }

    sourceSets {
        commonMain.dependencies {
            api(engineCore)
        }
    }
}
