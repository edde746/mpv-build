plugins {
    id("dev.edde746.mpv-artifacts")
}

mpvArtifacts {
    group.set("windows")
    lockFile.set(layout.buildDirectory.file("mpv-build.lock.json"))
}
