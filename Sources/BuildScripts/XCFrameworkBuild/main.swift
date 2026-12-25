import Foundation

do {
    let options = try ArgumentOptions.parse(CommandLine.arguments)
    // Pins live in versions.json at the repository root; load them before
    // performCommand() changes the working directory to dist/.
    try Versions.load()
    try Build.performCommand(options)

    // Dependency order matters: every library links against the ones before it.
    // `ZipBaseBuild` is a concrete class whose only parameter is the library, so
    // the prebuilt-download libraries need no named subclass.
    let builds: [BaseBuild] = [
        // libass
        ZipBaseBuild(library: .libunibreak),
        BuildFreetype(),
        ZipBaseBuild(library: .libfribidi),
        ZipBaseBuild(library: .libharfbuzz),
        BuildASS(),

        // libbluray
        ZipBaseBuild(library: .libbluray),

        // ffmpeg
        BuildOpenSSL(),
        ZipBaseBuild(library: .libuavs3d),
        ZipBaseBuild(library: .libdovi),
        BuildVulkan(),
        ZipBaseBuild(library: .libshaderc),
        ZipBaseBuild(library: .lcms2),
        ZipBaseBuild(library: .libplacebo),
        ZipBaseBuild(library: .libdav1d),
        BuildFFMPEG(),

        // mpv
        ZipBaseBuild(library: .libuchardet),
        ZipBaseBuild(library: .libluajit),
        BuildMPV(),
    ]

    if !options.libs.isEmpty {
        print("libs=\(options.libs.map(\.rawValue).joined(separator: ",")): only these libraries are compiled from source")
    }
    if options.usePrebuilt {
        print("use-prebuilt: self-built libraries outside libs= are restored from artifacts.json when it covers them")
    }

    // No library is ever skipped: `buildALL()` restores it from the manifest when that is
    // possible and compiles it otherwise, so an unlisted, unpublished library still builds.
    for build in builds {
        try build.buildALL()
    }
} catch {
    print(error.localizedDescription)
    exit(1)
}

/// One component entry of `versions.json`. Unknown keys (platforms, overrides,
/// provenance, ...) are ignored here: the Swift driver only consumes the pins
/// it clones or downloads from.
struct ComponentPin: Decodable {
    let kind: String
    let version: String
    let url: String
    let sha256: String?
    let ref: String?
    let commit: String?
}

/// Reader for the repository-root `versions.json`, the single source of truth
/// for every component's version and acquisition URL across all platform
/// drivers. Loaded once at tool startup, while the working directory is still
/// the repository root.
enum Versions {
    private struct Root: Decodable {
        let formatVersion: Int
        let components: [String: ComponentPin]
    }

    private static var components: [String: ComponentPin] = [:]

    static func load(from url: URL = URL.currentDirectory + "versions.json") throws {
        let data = try Data(contentsOf: url)
        components = try JSONDecoder().decode(Root.self, from: data).components
    }

    static func pin(_ name: String) -> ComponentPin {
        guard let pin = components[name] else {
            fatalError("versions.json has no component named \(name)")
        }
        return pin
    }
}

enum Library: String, CaseIterable {
    case libmpv, FFmpeg, libshaderc, vulkan, lcms2, libdovi, openssl, libunibreak, libfreetype,
        libfribidi, libharfbuzz, libass, libplacebo, libdav1d, libuchardet, libbluray, libluajit, libuavs3d

    /// Component name in `versions.json` and `patches/`. The only mapping
    /// between Swift raw values and canonical component names.
    var canonicalName: String {
        switch self {
        case .libmpv:
            return "mpv"
        case .FFmpeg:
            return "ffmpeg"
        case .libfreetype:
            return "freetype"
        default:
            return rawValue.lowercased()
        }
    }

    var version: String {
        Versions.pin(canonicalName).version
    }

    var url: String {
        Versions.pin(canonicalName).url
    }

    /// The git ref a source build clones.
    var ref: String {
        guard let ref = Versions.pin(canonicalName).ref else {
            fatalError("versions.json pins \(canonicalName) without a ref")
        }
        return ref
    }

    /// The xcframework names this library publishes, in the order `Package.swift`
    /// lists them. `artifacts.json` keys its framework entries by these names, and
    /// a prebuilt restore is only taken when every one of them is present.
    var frameworks: [String] {
        switch self {
        case .libmpv:
            return ["Libmpv"]
        case .FFmpeg:
            return [
                "Libavcodec", "Libavdevice", "Libavformat", "Libavfilter", "Libavutil",
                "Libswresample", "Libswscale",
            ]
        case .openssl:
            return ["Libcrypto", "Libssl"]
        case .libass:
            return ["Libass"]
        case .libunibreak:
            return ["Libunibreak"]
        case .libfreetype:
            return ["Libfreetype"]
        case .libfribidi:
            return ["Libfribidi"]
        case .libharfbuzz:
            return ["Libharfbuzz"]
        case .lcms2:
            return ["lcms2"]
        case .libplacebo:
            return ["Libplacebo"]
        case .libdav1d:
            return ["Libdav1d"]
        case .libdovi:
            return ["Libdovi"]
        case .vulkan:
            return ["MoltenVK"]
        case .libshaderc:
            return ["Libshaderc_combined"]
        case .libuchardet:
            return ["Libuchardet"]
        case .libbluray:
            return ["Libbluray"]
        case .libluajit:
            return ["Libluajit"]
        case .libuavs3d:
            return ["Libuavs3d"]
        }
    }
}

private class BuildMPV: BaseBuild {
    init() {
        super.init(library: .libmpv)
    }

    private func spatialTarget(platform: PlatformType, arch: ArchType) -> String? {
        switch (platform, arch) {
        case (.ios, .arm64): return "aarch64-apple-ios"
        case (.isimulator, .arm64): return "aarch64-apple-ios-sim"
        case (.isimulator, .x86_64): return "x86_64-apple-ios"
        case (.tvos, .arm64): return "aarch64-apple-tvos"
        case (.tvsimulator, .arm64): return "aarch64-apple-tvos-sim"
        // macOS includes LuaJIT; adding Rust exceeds its unwind personality limit.
        default: return nil // macOS, Catalyst and unsupported Rust targets keep PCM.
        }
    }

    private func spatialDirectory(platform: PlatformType, arch: ArchType) -> URL {
        scratch(platform: platform, arch: arch) + "spatial"
    }

    override func environment(platform: PlatformType, arch: ArchType) -> [String: String] {
        var environment = super.environment(platform: platform, arch: arch)
        if spatialTarget(platform: platform, arch: arch) != nil {
            environment["PKG_CONFIG_LIBDIR"] = (spatialDirectory(platform: platform, arch: arch) + "pkgconfig").path
                + ":" + (environment["PKG_CONFIG_LIBDIR"] ?? "")
        }
        return environment
    }

    override func build(platform: PlatformType, arch: ArchType) throws {
        let spatial = spatialDirectory(platform: platform, arch: arch)
        if let target = spatialTarget(platform: platform, arch: arch) {
            // Utility.launch passes only HOME and a default PATH; keep a
            // non-default Rust installation reachable.
            let rust = ProcessInfo.processInfo.environment.filter { ["CARGO_HOME", "RUSTUP_HOME"].contains($0.key) }
            try Utility.launch(path: "python3", arguments: [
                (URL.currentDirectory + "../scripts/build_spatial.py").path,
                "--source", (URL.currentDirectory + "SpatialAudioBridge-\(Versions.pin("spatialaudiobridge").commit!)").path,
                "--output", spatial.path, "--mpv", directoryURL.path,
                "--target", platform.deploymentTarget(arch), "--sdk", platform.isysroot,
                "--rust-target", target,
            ], environment: rust)
        }
        try super.build(platform: platform, arch: arch)
        if spatialTarget(platform: platform, arch: arch) != nil {
            let library = thinDir(platform: platform, arch: arch) + "lib/libmpv.a"
            let combined = spatial + "libmpv.a"
            try Utility.launch(path: "/usr/bin/libtool", arguments: [
                "-static", "-o", combined.path, library.path,
                (spatial + "libmpv_spatial.a").path, (spatial + "libspatial_audio_core.a").path,
            ], environment: ["ZERO_AR_DATE": "1"])
            try FileManager.default.removeItem(at: library)
            try FileManager.default.moveItem(at: combined, to: library)
            let notices = thinDir(platform: platform, arch: arch) + "share/licenses/SpatialAudioBridge"
            try FileManager.default.createDirectory(at: notices, withIntermediateDirectories: true)
            try FileManager.default.copyItem(at: spatial + "ThirdPartyNotices.txt", to: notices + "ThirdPartyNotices.txt")
            // The private libraries are now inside libmpv.a; installed clients
            // must not need the build-only pkg-config dependency.
            let pkgConfig = thinDir(platform: platform, arch: arch) + "lib/pkgconfig/mpv.pc"
            let swiftCompiler = try Utility.launch(path: "/usr/bin/xcrun", arguments: ["--find", "swiftc"], isOutput: true)
            let swiftToolchain = URL(fileURLWithPath: swiftCompiler)
                .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            let swiftLinkFlags = " -L\"${swift_toolchain}/usr/lib/swift/\(platform.sdk.lowercased())\""
                + " -L/usr/lib/swift -framework Accelerate"
            let text = try String(contentsOf: pkgConfig, encoding: .utf8)
            let lines = text.components(separatedBy: "\n").map { line in
                if line.hasPrefix("Libs.private:") {
                    return line + swiftLinkFlags
                }
                guard line.hasPrefix("Requires:") || line.hasPrefix("Requires.private:"),
                      let colon = line.firstIndex(of: ":") else { return line }
                let dependencies = line[line.index(after: colon)...].components(separatedBy: ",")
                    .map { $0.trimmingCharacters(in: .whitespaces) }
                    .filter { $0 != "mpv-spatial" }
                return String(line[...colon]) + " " + dependencies.joined(separator: ", ")
            }
            let extra = lines.contains { $0.hasPrefix("Libs.private:") }
                ? "" : "Libs.private:" + swiftLinkFlags + "\n"
            try ("swift_toolchain=\(swiftToolchain.path)\n" + lines.joined(separator: "\n") + extra)
                .write(to: pkgConfig, atomically: true, encoding: .utf8)
        }
    }

    override func createFramework(framework: String, platform: PlatformType) throws -> String? {
        guard let path = try super.createFramework(framework: framework, platform: platform) else { return nil }
        let notices = spatialDirectory(platform: platform, arch: .arm64) + "ThirdPartyNotices.txt"
        if FileManager.default.fileExists(atPath: notices.path) {
            try FileManager.default.copyItem(at: notices, to: URL(fileURLWithPath: path) + "LICENSE.SpatialAudioBridge")
        }
        return path
    }

    override func packagePkgConfigRelease() throws {
        try super.packagePkgConfigRelease()
        // This hook runs after the release tree is created, before it is zipped.
        for platform in BaseBuild.platforms {
            for arch in architectures(platform) where spatialTarget(platform: platform, arch: arch) != nil {
                let pkgConfig = URL.currentDirectory
                    + ["release/libmpv/pkgconfig-example", platform.rawValue, arch.rawValue, "mpv.pc"]
                let text = try String(contentsOf: pkgConfig, encoding: .utf8)
                // Consumers select their toolchain; never distribute the builder's Xcode path.
                try text.replacingOccurrences(of: "(?m)^swift_toolchain=.*$",
                    with: "swift_toolchain=/path/to/Swift.xctoolchain", options: .regularExpression)
                    .write(to: pkgConfig, atomically: true, encoding: .utf8)
            }
        }
        for platform in BaseBuild.platforms {
            let notices = spatialDirectory(platform: platform, arch: .arm64) + "ThirdPartyNotices.txt"
            if FileManager.default.fileExists(atPath: notices.path) {
                try FileManager.default.copyItem(at: notices,
                    to: URL.currentDirectory + "release/libmpv/LICENSE.SpatialAudioBridge")
                break
            }
        }
    }

    override func arguments(platform: PlatformType, arch: ArchType) -> [String] {
        var array = [
            "-Dlibmpv=true",
            // No __DATE__/__TIME__ stamp: a rebuild of a published content key
            // has to reproduce its bytes (keys.py publish-assets checks). The
            // android and linux drivers pass the same flag.
            "-Dbuild-date=false",
            "-Dgl=enabled",
            "-Dplain-gl=enabled",
            "-Diconv=enabled",
            "-Duchardet=enabled",
            "-Dvulkan=enabled",
            "-Dmoltenvk=enabled",  // from patch option

            "-Djavascript=disabled",
            "-Dzimg=disabled",
            "-Djpeg=disabled",
            "-Dvapoursynth=disabled",
            "-Drubberband=disabled",
            // HTTP goes through FFmpeg, whose connection reuse and TLS the
            // engines rely on, never through a libcurl or subrandr the build
            // Mac happens to have.
            "-Dlibcurl=disabled",
            "-Dsubrandr=disabled",
        ]
        array.append("-Dgpl=true")
        array.append("-Dspatial-audio=\(spatialTarget(platform: platform, arch: arch) == nil ? "disabled" : "enabled")")
        let blurayLibPath =
            URL.currentDirectory + [
                Library.libbluray.rawValue, platform.rawValue, "thin", arch.rawValue,
            ]
        if FileManager.default.fileExists(atPath: blurayLibPath.path) {
            array.append("-Dlibbluray=enabled")
        } else {
            array.append("-Dlibbluray=disabled")
        }
        if !(platform == .macos && arch.executable) {
            array.append("-Dcplayer=false")
        }
        if platform == .macos {
            array.append(
                "-Dswift-flags=-sdk \(platform.isysroot) -target \(platform.deploymentTarget(arch))"
            )
            array.append("-Dcocoa=enabled")
            array.append("-Dcoreaudio=enabled")
            array.append("-Davfoundation=enabled")
            array.append("-Dvo-avfoundation=enabled")
            array.append("-Dgl-cocoa=enabled")
            array.append("-Dvideotoolbox-gl=enabled")
            array.append("-Dvideotoolbox-pl=enabled")
            array.append("-Dmacos-touchbar=disabled")
            array.append("-Dmacos-media-player=disabled")
            array.append("-Dlua=luajit")
        } else {
            array.append("-Dvideotoolbox-gl=disabled")
            array.append("-Dvideotoolbox-pl=enabled")
            array.append("-Dswift-build=disabled")
            array.append("-Daudiounit=enabled")
            array.append("-Davfoundation=enabled")
            array.append("-Dvo-avfoundation=enabled")
            array.append("-Dlua=disabled")
            if platform == .maccatalyst {
                array.append("-Dcocoa=disabled")
                array.append("-Dcoreaudio=disabled")
            } else {
                array.append("-Dios-gl=enabled")
            }
        }
        return array
    }

}

private class BuildFFMPEG: BaseBuild {
    init() {
        super.init(library: .FFmpeg)
    }

    override func beforeBuild() throws {
        try super.beforeBuild()

        if Utility.shell("which nasm") == nil {
            Utility.shell("brew install nasm")
        }
        if Utility.shell("which sdl2-config") == nil {
            Utility.shell("brew install sdl2")
        }

        let lldbFile = URL.currentDirectory + "LLDBInitFile"
        try? FileManager.default.removeItem(at: lldbFile)
        FileManager.default.createFile(atPath: lldbFile.path, contents: nil, attributes: nil)
        let path = directoryURL + "libavcodec/videotoolbox.c"
        if let data = FileManager.default.contents(atPath: path.path), var str = String(data: data, encoding: .utf8) {
            str = str.replacingOccurrences(of: "kCVPixelBufferOpenGLESCompatibilityKey", with: "kCVPixelBufferMetalCompatibilityKey")
            str = str.replacingOccurrences(of: "kCVPixelBufferIOSurfaceOpenGLTextureCompatibilityKey", with: "kCVPixelBufferMetalCompatibilityKey")
            try? str.write(toFile: path.path, atomically: true, encoding: .utf8)
        }
    }

    override func flagsDependencelibrarys() -> [Library] {
        [.libdovi]
    }

    override func frameworks() throws -> [String] {
        var frameworks: [String] = []
        if let platform = platforms().first {
            if let arch = platform.architectures.first {
                let lib = thinDir(platform: platform, arch: arch) + "lib"
                let fileNames = try FileManager.default.contentsOfDirectory(atPath: lib.path)
                for fileName in fileNames {
                    if fileName.hasPrefix("lib"), fileName.hasSuffix(".a") {
                        // 因为其他库也可能引入libavformat,所以把lib改成大写，这样就可以排在前面，覆盖别的库。
                        frameworks.append("Lib" + fileName.dropFirst(3).dropLast(2))
                    }
                }
            }
        }
        return frameworks
    }

    override func build(platform: PlatformType, arch: ArchType) throws {
        try super.build(platform: platform, arch: arch)
        let buildURL = scratch(platform: platform, arch: arch)
        let prefix = thinDir(platform: platform, arch: arch)
        // configure leaves a demuxer out without a word when a library it needs
        // is missing (libxml2 for MPEG-DASH); scripts/check_demuxers.sh checks
        // the other groups' builds.
        let components = try String(
            contentsOf: buildURL + "config_components.h", encoding: .utf8)
        for demuxer in ["HLS", "DASH"]
        where !components.contains("#define CONFIG_\(demuxer)_DEMUXER 1\n") {
            fatalError("FFmpeg was configured without its \(demuxer) demuxer")
        }
        let lldbFile = URL.currentDirectory + "LLDBInitFile"
        if let data = FileManager.default.contents(atPath: lldbFile.path),
            var str = String(data: data, encoding: .utf8)
        {
            str.append(
                "settings \(str.isEmpty ? "set" : "append") target.source-map \((buildURL + "src").path) \(directoryURL.path)\n"
            )
            try str.write(toFile: lldbFile.path, atomically: true, encoding: .utf8)
        }
        try FileManager.default.copyItem(
            at: buildURL + "config.h", to: prefix + "include/libavutil/config.h")
        try FileManager.default.copyItem(
            at: buildURL + "config.h", to: prefix + "include/libavcodec/config.h")
        try FileManager.default.copyItem(
            at: buildURL + "config.h", to: prefix + "include/libavformat/config.h")
        try FileManager.default.copyItem(
            at: buildURL + "src/libavutil/getenv_utf8.h",
            to: prefix + "include/libavutil/getenv_utf8.h")
        try FileManager.default.copyItem(
            at: buildURL + "src/libavutil/libm.h", to: prefix + "include/libavutil/libm.h")
        try FileManager.default.copyItem(
            at: buildURL + "src/libavutil/thread.h", to: prefix + "include/libavutil/thread.h")
        try FileManager.default.copyItem(
            at: buildURL + "src/libavutil/intmath.h", to: prefix + "include/libavutil/intmath.h")
        try FileManager.default.copyItem(
            at: buildURL + "src/libavutil/mem_internal.h",
            to: prefix + "include/libavutil/mem_internal.h")
        try FileManager.default.copyItem(
            at: buildURL + "src/libavutil/attributes_internal.h",
            to: prefix + "include/libavutil/attributes_internal.h")
        try FileManager.default.copyItem(
            at: buildURL + "src/libavcodec/mathops.h", to: prefix + "include/libavcodec/mathops.h")
        try FileManager.default.copyItem(
            at: buildURL + "src/libavformat/os_support.h",
            to: prefix + "include/libavformat/os_support.h")
        let internalPath = prefix + "include/libavutil/internal.h"
        try FileManager.default.copyItem(
            at: buildURL + "src/libavutil/internal.h", to: internalPath)
        if let data = FileManager.default.contents(atPath: internalPath.path),
            var str = String(data: data, encoding: .utf8)
        {
            str = str.replacingOccurrences(
                of: """
                    #include "timer.h"
                    """,
                with: """
                    // #include "timer.h"
                    """)
            str = str.replacingOccurrences(
                of: "kCVPixelBufferIOSurfaceOpenGLTextureCompatibilityKey",
                with: "kCVPixelBufferMetalCompatibilityKey")
            try str.write(toFile: internalPath.path, atomically: true, encoding: .utf8)
        }

    }

    override func arguments(platform: PlatformType, arch: ArchType) -> [String] {
        var arguments = ffmpegConfiguers
        if BaseBuild.options.enableDebug {
            arguments.append("--enable-debug")
            arguments.append("--disable-stripping")
            arguments.append("--disable-optimizations")
        } else {
            arguments.append("--disable-debug")
            arguments.append("--enable-stripping")
            arguments.append("--enable-optimizations")
        }
        arguments.append("--enable-gpl")
        // arguments += Build.ffmpegConfiguers
        arguments.append("--disable-large-tests")
        arguments.append("--ignore-tests=TESTS")
        arguments.append("--arch=\(arch.cpuFamily)")
        arguments.append("--target-os=darwin")
        // arguments.append(arch.cpu())

        /**
         aacpsdsp.o), building for Mac Catalyst, but linking in object file built for
         x86_64 binaries are built without ASM support, since ASM for x86_64 is actually x86 and that confuses `xcodebuild -create-xcframework` https://stackoverflow.com/questions/58796267/building-for-macos-but-linking-in-object-file-built-for-free-standing/59103419#59103419
         */
        if platform == .maccatalyst || arch == .x86_64 {
            arguments.append("--disable-neon")
            arguments.append("--disable-asm")
        } else {
            arguments.append("--enable-neon")
            arguments.append("--enable-asm")
        }
        if platform == .macos, arch.executable {
            arguments.append("--enable-ffplay")
            arguments.append("--enable-sdl2")
            arguments.append("--enable-decoder=rawvideo")
            arguments.append("--enable-filter=color")
            arguments.append("--enable-filter=lut")
            arguments.append("--enable-filter=testsrc")
        } else {
            arguments.append("--disable-programs")
        }
        //        if platform == .isimulator || platform == .tvsimulator {
        //            arguments.append("--assert-level=1")
        //        }
        // libdovi is what makes Dolby Vision profile 7 conversion possible:
        // patch 0021 registers it with configure and #if CONFIG_LIBDOVI guards
        // the real conversion, so without --enable-libdovi the VideoToolbox
        // path keeps asking for profile 8.1 and always gets ENOSYS back.
        let dependencyLibrary = [
            Library.libfreetype, .libharfbuzz, .libfribidi, .libass, .vulkan,
            .libshaderc, .lcms2, .libplacebo, .libdav1d, .libdovi, .libuavs3d,
            .openssl,
        ]
        for library in dependencyLibrary {
            let path =
                URL.currentDirectory + [library.rawValue, platform.rawValue, "thin", arch.rawValue]
            if FileManager.default.fileExists(atPath: path.path) {
                arguments.append("--enable-\(library.rawValue)")
                if library == .libdav1d || library == .libuavs3d {
                    arguments.append("--enable-decoder=\(library.rawValue)")
                } else if library == .libass {
                    arguments.append("--enable-filter=ass")
                    arguments.append("--enable-filter=subtitles")
                } else if library == .libplacebo {
                    arguments.append("--enable-filter=libplacebo")
                }
            }
        }

        // Last: configure honours the last option that names a component.
        return arguments + denied
    }

    /// What no platform's FFmpeg carries, and why: platforms/ffmpeg-deny.txt.
    private lazy var denied: [String] =
        try! String(contentsOf: URL.currentDirectory + "../platforms/ffmpeg-deny.txt", encoding: .utf8)
        .split(separator: "\n").filter { !$0.hasPrefix("#") }.map { "--disable-\($0)" }

    override func frameworkExcludeHeaders(_ framework: String) -> [String] {
        if framework == "Libavcodec" {
            return ["xvmc", "vdpau", "qsv", "dxva2", "d3d11va", "d3d12va"]
        } else if framework == "Libavutil" {
            return [
                "hwcontext_vulkan", "hwcontext_vdpau", "hwcontext_vaapi", "hwcontext_qsv",
                "hwcontext_opencl", "hwcontext_dxva2", "hwcontext_d3d11va", "hwcontext_d3d12va",
                "hwcontext_cuda",
            ]
        } else {
            return super.frameworkExcludeHeaders(framework)
        }
    }

    private let ffmpegConfiguers = [
        // Configuration options:
        "--disable-armv5te", "--disable-armv6", "--disable-armv6t2",
        "--disable-bzlib", "--disable-gray", "--disable-iconv", "--disable-linux-perf",
        "--disable-shared", "--disable-small", "--disable-symver", "--disable-xlib",
        "--enable-cross-compile", "--enable-libxml2",
        "--enable-optimizations", "--enable-pic", "--enable-runtime-cpudetect", "--enable-static",
        "--enable-thumb", "--enable-version3",
        "--pkg-config-flags=--static",
        // Documentation options:
        "--disable-doc", "--disable-htmlpages", "--disable-manpages", "--disable-podpages",
        "--disable-txtpages",
        // Component options:
        "--enable-avcodec", "--enable-avformat", "--enable-avutil", "--enable-network",
        "--enable-swresample", "--enable-swscale",
        "--disable-securetransport", "--disable-gnutls",
        "--disable-libtls", "--disable-mbedtls",
        // ,"--disable-pthreads"
        // ,"--disable-w32threads"
        // ,"--disable-os2threads"
        // ,"--disable-dct"
        // ,"--disable-dwt"
        // ,"--disable-lsp"
        // ,"--disable-lzo"
        // ,"--disable-mdct"
        // ,"--disable-rdft"
        // ,"--disable-fft"
        // Hardware accelerators:
        "--disable-d3d11va", "--disable-d3d12va", "--disable-dxva2", "--disable-vaapi",
        "--disable-vdpau",
        // Individual component options:
        // ,"--disable-everything"
        // ./configure --list-muxers
        "--enable-muxers",
        // ./configure --list-encoders
        "--enable-encoders",
        // ./configure --list-protocols
        "--enable-protocols",
        // ./configure --list-demuxers
        "--enable-demuxers",
        // ./configure --list-bsfs
        "--enable-bsfs",
        // ./configure --list-decoders
        "--enable-decoders",

        // ./configure --list-filters
        "--disable-filters",
        "--enable-filter=crop",
        "--enable-filter=acompressor",
        "--enable-filter=aeval",
        "--enable-filter=aformat", "--enable-filter=amix", "--enable-filter=anull",
        "--enable-filter=aresample",
        "--enable-filter=areverse", "--enable-filter=asetrate", "--enable-filter=atempo",
        "--enable-filter=atrim",
        "--enable-filter=bwdif", "--enable-filter=decimate", "--enable-filter=delogo",
        "--enable-filter=equalizer", "--enable-filter=estdif",
        "--enable-filter=fieldmatch",
        "--enable-filter=firequalizer", "--enable-filter=format", "--enable-filter=fps",
        "--enable-filter=hflip", "--enable-filter=hwdownload", "--enable-filter=hwmap",
        "--enable-filter=hwupload",
        "--enable-filter=idet", "--enable-filter=lenscorrection", "--enable-filter=lut*",
        "--enable-filter=negate", "--enable-filter=null",
        "--enable-filter=overlay",
        "--enable-filter=palettegen", "--enable-filter=paletteuse", "--enable-filter=pan",
        "--enable-filter=rotate",
        "--enable-filter=scale", "--enable-filter=setpts", "--enable-filter=superequalizer",
        "--enable-filter=transpose", "--enable-filter=trim",
        "--enable-filter=vflip", "--enable-filter=volume", "--enable-filter=loudnorm",
        "--enable-filter=w3fdif",
        "--enable-filter=yadif",
        "--enable-filter=avgblur_vulkan", "--enable-filter=blend_vulkan",
        "--enable-filter=bwdif_vulkan",
        "--enable-filter=chromaber_vulkan", "--enable-filter=flip_vulkan",
        "--enable-filter=gblur_vulkan",
        "--enable-filter=hflip_vulkan", "--enable-filter=nlmeans_vulkan",
        "--enable-filter=overlay_vulkan",
        "--enable-filter=vflip_vulkan", "--enable-filter=xfade_vulkan",
    ]

}

/// Built here only until libass-build ships FreeType 2.15.0 or later (its pin's
/// provenance in versions.json says why), with that prebuilt's options.
private class BuildFreetype: BaseBuild {
    init() {
        super.init(library: .libfreetype)
    }

    override func arguments(platform: PlatformType, arch: ArchType) -> [String] {
        [
            // The SDK's libz. No HarfBuzz: it serves the autohinter alone.
            "-Dzlib=enabled",
            "-Dharfbuzz=disabled",
            "-Dbzip2=disabled",
            "-Dmmap=disabled",
            "-Dpng=disabled",
            "-Dbrotli=disabled",
            "-Dhvf=disabled",
        ]
    }
}

private class BuildASS: BaseBuild {
    init() {
        super.init(library: .libass)
    }

    override func arguments(platform: PlatformType, arch: ArchType) -> [String] {
        // AArch64 asm assembles with clang; x86 asm would need nasm, so keep
        // SIMD to the arm64 slices (mirrors the FFmpeg asm policy).
        let asm = arch == .arm64 || arch == .arm64e
        return [
            "-Dasm=\(asm ? "enabled" : "disabled")",
            "-Dlibunibreak=enabled",
            "-Dthreads=enabled",
            "-Dcoretext=enabled",
            "-Dfontconfig=disabled",
            "-Ddirectwrite=disabled",
            "-Dcheckasm=disabled",
            "-Dtest=disabled",
            "-Dprofile=disabled",
            "-Dcompare=disabled",
            "-Dfuzz=disabled",
        ]
    }
}

private class BuildOpenSSL: BaseBuild {
    init() {
        super.init(library: .openssl)
    }

    override func frameworks() throws -> [String] {
        ["libcrypto", "libssl"]
    }

    override func environment(platform: PlatformType, arch: ArchType) -> [String: String] {
        var environment = super.environment(platform: platform, arch: arch)
        // Configure takes CFLAGS from the environment in place of its target's
        // own "-O3 -Wall", so the optimization level goes back in here.
        environment["CFLAGS"]! += " -O3"
        // OpenSSL stamps "built on: <date>" into libcrypto (OpenSSL_version),
        // which FFmpeg links. Its buildinf.h generator takes SOURCE_DATE_EPOCH
        // instead of the clock, so a rebuild of a published key reproduces its
        // bytes; 2020-01-01 is every group's epoch.
        environment["SOURCE_DATE_EPOCH"] = "1577836800"
        return environment
    }

    override func build(platform: PlatformType, arch: ArchType) throws {
        let buildURL = scratch(platform: platform, arch: arch)
        try FileManager.default.createDirectory(at: buildURL, withIntermediateDirectories: true, attributes: nil)
        let environment = environment(platform: platform, arch: arch)
        // The darwin64 targets carry the environment's own `-arch`. arm64e has
        // none, so it takes iphoneos-cross, which adds no `-arch` and no assembly.
        let target: String
        switch arch {
        case .arm64:
            target = "darwin64-arm64"
        case .x86_64:
            target = "darwin64-x86_64"
        case .arm64e:
            target = "iphoneos-cross"
        }
        // Static, no config file, modules, dlopen, apps or tests: FFmpeg's tls
        // and dtls protocols and av_random_bytes are the only callers. The
        // algorithm and protocol trims are android's and windows'
        // (platforms/android/scripts/openssl.sh). no-async as OpenSSL's own iOS
        // targets: its fibres need makecontext, which tvOS does not have.
        try Utility.launch(executableURL: directoryURL + "Configure", arguments: [
            target, "--prefix=\(thinDir(platform: platform, arch: arch).path)", "--libdir=lib", "--release",
            "no-shared", "no-module", "no-legacy", "no-dso", "no-autoload-config", "no-async",
            "no-apps", "no-tests", "no-docs", "no-filenames", "no-err",
            "no-ssl3", "no-ssl3-method", "no-ocsp", "no-cms", "no-cmp", "no-srp", "no-dh", "no-dsa", "no-cmac",
            "no-whirlpool", "no-rmd160", "no-md4", "no-mdc2",
            "no-camellia", "no-aria", "no-seed", "no-idea", "no-cast", "no-bf", "no-rc2", "no-rc4",
            "no-sm2", "no-sm3", "no-sm4",
        ], currentDirectoryURL: buildURL, environment: environment)
        try Utility.launch(path: "/usr/bin/make", arguments: ["-j8", "build_sw"], currentDirectoryURL: buildURL, environment: environment)
        try Utility.launch(path: "/usr/bin/make", arguments: ["install_sw"], currentDirectoryURL: buildURL, environment: environment)
    }
}

private class BuildVulkan: ZipBaseBuild {
    init() {
        super.init(library: .vulkan)
    }

    /// MoltenVK's `-all.zip` carries the static library inside the xcframework
    /// slice rather than in the shared `lib/<platform>/thin/<arch>/lib` layout.
    override func unpackedThinLib(root: URL, platform: PlatformType, arch: ArchType) -> URL {
        root + ["lib", "MoltenVK.xcframework", platform.frameworkName]
    }
}
