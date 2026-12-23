// The engine API as an app's Swift code calls it through a framework that exports it (run.sh type-checks this file):
// a name Kotlin/Native exports differently, or not at all, fails here before an app finds it.
import MpvEngineCore

func engineApi() {
    let classifier = ChapterMarkerClassifier.companion.bundled
    let picks = classifier.pick(spans: [
        ChapterMarkerClassifier.Span(title: "Opening", startMs: 0, endMs: 90_000),
        ChapterMarkerClassifier.Span(title: nil, startMs: 90_000, endMs: 1_200_000),
    ])
    let intro: KotlinInt? = picks.intro
    let credits: KotlinInt? = picks.credits
    let maxIntroMs: Int64 = ChapterMarkerClassifier.companion.MAX_INTRO_MS

    let devices: [AudioDevice] = MpvState.shared.audioDevices(deviceList: "[]")

    let fonts = ImportedSubtitleFonts(directory: "/tmp/fonts")
    let shaders = ShaderDirectories(
        renderer: ShaderRenderer.libplacebo,
        bundled: BundledShadersDirectory(path: "/tmp/shaders"),
        cacheDirectory: "/tmp/cache",
        customDirectory: "/tmp/custom"
    )

    let redacted: String = MpvRedactor.companion.DEFAULT.redact(text: "Authorization: Bearer x")

    let lifecycle = MpvLifecycle(log: EngineLog(logger: EngineLoggerCompanion.shared.PLATFORM, redact: { $0 }))
    lifecycle.load(id: 1, live: true)
    let fileProperties: [String: String] = lifecycle.fileProperties
    var delayMs: Int64 = 0
    if let reload = lifecycle.takeLiveEnd() as? LiveEndReload {
        delayMs = reload.delayMs
        let again: Bool = lifecycle.reload(reload: reload)
        _ = again
    } else if lifecycle.takeLiveEnd() is LiveEndPause {
        lifecycle.stop()
    }

    _ = (delayMs, fileProperties, intro, credits, maxIntroMs, devices, fonts, shaders, redacted)
}
