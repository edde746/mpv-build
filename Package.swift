// swift-tools-version:5.8
// MPVKit's floor. The MpvEngine product needs Swift 6.2 (Xcode 26) and says so when built with less; MPVKit's own
// consumers never build it.

import PackageDescription

let package = Package(
    name: "MPVKit",
    platforms: [.macOS(.v12), .iOS(.v15), .tvOS(.v15)],
    products: [
        .library(
            name: "MPVKit",
            targets: ["_MPVKit"]
        ),
        // A Swift engine over libmpv: the core (its handle, options, event loop and async requests), typed property
        // values, and the display layer and format of vo_avfoundation's video (Sources/MpvEngine, docs/apple.md).
        .library(
            name: "MpvEngine",
            targets: ["MpvEngine"]
        ),
    ],
    targets: [
        .target(
            name: "_MPVKit",
            dependencies: [
                "Libmpv", "_FFmpeg", "Libuchardet", "Libbluray",
                .target(name: "Libluajit", condition: .when(platforms: [.macOS])),
            ],
            path: "Sources/_MPVKit",
            // The licence texts of every component the package links (scripts/licenses.py apple). Every app that
            // links MPVKit embeds them in MPVKit__MPVKit.bundle under licenses/<component>/.
            resources: [.copy("licenses")],
            linkerSettings: [
                .linkedFramework("Accelerate"),
                .linkedFramework("AVFoundation"),
                .linkedFramework("CoreImage"),
                .linkedFramework("CoreMedia"),
                .linkedFramework("CoreVideo"),
                .linkedFramework("Metal"),
                .linkedFramework("QuartzCore"),
                .linkedFramework("AppKit", .when(platforms: [.macOS])),
                .linkedFramework("UIKit", .when(platforms: [.iOS, .tvOS])),
                .linkedFramework("CoreAudio"),
            ]
        ),
        .target(
            name: "_FFmpeg",
            dependencies: [
                "Libavcodec", "Libavdevice", "Libavfilter", "Libavformat", "Libavutil", "Libswresample", "Libswscale",
                "Libssl", "Libcrypto", "Libass", "Libfreetype", "Libfribidi", "Libharfbuzz",
                "MoltenVK", "Libshaderc_combined", "lcms2", "Libplacebo", "Libdovi", "Libunibreak",
                "Libdav1d", "Libuavs3d"
            ],
            path: "Sources/_FFmpeg",
            linkerSettings: [
                .linkedFramework("AudioToolbox"),
                .linkedFramework("CoreVideo"),
                .linkedFramework("CoreFoundation"),
                .linkedFramework("CoreMedia"),
                .linkedFramework("CoreText"),
                .linkedFramework("Metal"),
                .linkedFramework("Security"),
                .linkedFramework("VideoToolbox"),
                .linkedLibrary("bz2"),
                .linkedLibrary("iconv"),
                .linkedLibrary("expat"),
                .linkedLibrary("resolv"),
                .linkedLibrary("xml2"),
                .linkedLibrary("z"),
                .linkedLibrary("c++"),
            ]
        ),
        .target(
            name: "MpvEngine",
            // `_MPVKit` rather than `Libmpv` alone: it links everything libmpv needs (FFmpeg, libass, the system
            // frameworks) and brings the licence bundle.
            dependencies: ["_MPVKit"],
            path: "Sources/MpvEngine",
            // Concurrency checked in full, as the Swift 6 language mode checks it.
            swiftSettings: [.enableUpcomingFeature("StrictConcurrency")]
        ),
        .testTarget(
            name: "MpvEngineTests",
            dependencies: ["MpvEngine"],
            path: "Tests/MpvEngineTests"
        ),

        //AUTO_GENERATE_TARGETS_BEGIN//

        .binaryTarget(
            name: "Libunibreak",
            url: "https://github.com/mpvkit/libass-build/releases/download/0.17.5/Libunibreak.xcframework.zip",
            checksum: "940d9833cf4477d0a260d9f2b4066125bc0ff7bbc111ac3c90e774765b77a559"
        ),

        .binaryTarget(
            name: "Libfreetype",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-2dc9bcb5918f/Libfreetype-0f80f166ee9e.xcframework.zip",
            checksum: "17548d0f2a1b921b649c931ecfb779a500af3a7834874ec857242685179d8a56"
        ),

        .binaryTarget(
            name: "Libfribidi",
            url: "https://github.com/mpvkit/libass-build/releases/download/0.17.5/Libfribidi.xcframework.zip",
            checksum: "bc15e097b892f2f90424e4a27ba287070cc2f98a74a4da10e6d2481d15cf5ff9"
        ),

        .binaryTarget(
            name: "Libharfbuzz",
            url: "https://github.com/mpvkit/libass-build/releases/download/0.17.5/Libharfbuzz.xcframework.zip",
            checksum: "aa8e0b9ca0387dac74e3e93c86e34d11982bb013b28022d0e6966a8427a35b2e"
        ),

        .binaryTarget(
            name: "Libass",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-2dc9bcb5918f/Libass-423e4cfdc15e.xcframework.zip",
            checksum: "fed91fa8c6698da406d833afcd8a4dea20cc7e4a41030a26b2da4d5f002819f5"
        ),

        .binaryTarget(
            name: "Libbluray",
            url: "https://github.com/mpvkit/libbluray-build/releases/download/1.4.0/Libbluray.xcframework.zip",
            checksum: "bc037d34e2b0b5ab7f202fb371f5fb298136cc66fdf406c2172185d06f53f18d"
        ),

        .binaryTarget(
            name: "Libcrypto",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-2dc9bcb5918f/Libcrypto-a1fc13877ea3.xcframework.zip",
            checksum: "b1147e8ef1ce59b1cc2ff1096cec9228d74f26dc7b32d99f09e0444fd801211c"
        ),
        .binaryTarget(
            name: "Libssl",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-2dc9bcb5918f/Libssl-a1fc13877ea3.xcframework.zip",
            checksum: "a99b6c21e941b960e3de4008ed105319257634060996f362779ad7ecec5b0a72"
        ),

        .binaryTarget(
            name: "Libuavs3d",
            url: "https://github.com/mpvkit/libuavs3d-build/releases/download/1.2.1-fix/Libuavs3d.xcframework.zip",
            checksum: "bd5256081486d16c51c868d755bf70266c424b54c895269580de44ec6707f789"
        ),

        .binaryTarget(
            name: "Libdovi",
            url: "https://github.com/mpvkit/libdovi-build/releases/download/3.3.2/Libdovi.xcframework.zip",
            checksum: "e693e239808350868e79c5448ef9f02e2716bc822dd8632a41a368a1eae5ca7d"
        ),

        .binaryTarget(
            name: "MoltenVK",
            url: "https://github.com/mpvkit/moltenvk-build/releases/download/1.4.1/MoltenVK.xcframework.zip",
            checksum: "9bd1ca1e4563bacd25d6e55d37b10341d50b2601bc2684bc332188e79daa2b79"
        ),

        .binaryTarget(
            name: "Libshaderc_combined",
            url: "https://github.com/mpvkit/libshaderc-build/releases/download/2025.5.0/Libshaderc_combined.xcframework.zip",
            checksum: "758047b615708575b580eb960a2d083f760a29dc462d6eaa360416c946ce433b"
        ),

        .binaryTarget(
            name: "lcms2",
            url: "https://github.com/mpvkit/lcms2-build/releases/download/2.17.0/lcms2.xcframework.zip",
            checksum: "dc0dce0606f6ab6841a8ec5a6bd4448e2f3ef00661a050460f806c9393dc6982"
        ),

        .binaryTarget(
            name: "Libplacebo",
            url: "https://github.com/mpvkit/libplacebo-build/releases/download/7.387.0/Libplacebo.xcframework.zip",
            checksum: "91ac15e77a4c26e69234c0f5e6c727a900c157fdcb62504eb8ec2f800dde627f"
        ),

        .binaryTarget(
            name: "Libdav1d",
            url: "https://github.com/edde746/libdav1d-build/releases/download/1.5.3-neon/Libdav1d.xcframework.zip",
            checksum: "7965ecf274af5448fa830bc1fec4e78257cf1d7509ed1cd95e32023b7bdff965"
        ),

        .binaryTarget(
            name: "Libavcodec",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-2dc9bcb5918f/Libavcodec-396bbaa7b3ac.xcframework.zip",
            checksum: "e27d4319157b51dee822af0497fed131a8a1804467ccf968ef24a8fc467c88fc"
        ),
        .binaryTarget(
            name: "Libavdevice",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-2dc9bcb5918f/Libavdevice-396bbaa7b3ac.xcframework.zip",
            checksum: "6135d6cf1b43a670c2f9c06c79fc521eaeabaef39c45f46c4dd4fa6f60d7c850"
        ),
        .binaryTarget(
            name: "Libavformat",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-2dc9bcb5918f/Libavformat-396bbaa7b3ac.xcframework.zip",
            checksum: "4fabcabf53b1e7048a466e8105ec11d79c35805ef529b3fbe83a5746dbc22bdc"
        ),
        .binaryTarget(
            name: "Libavfilter",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-2dc9bcb5918f/Libavfilter-396bbaa7b3ac.xcframework.zip",
            checksum: "ec33c25d7781e400652b84a1b63a11d075cc38f8098df4fa1ff0148e55ca115a"
        ),
        .binaryTarget(
            name: "Libavutil",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-2dc9bcb5918f/Libavutil-396bbaa7b3ac.xcframework.zip",
            checksum: "8431a1ee9074ba53d634ef1cd840df0f9847422e02b85a0185ae938b0c09992e"
        ),
        .binaryTarget(
            name: "Libswresample",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-2dc9bcb5918f/Libswresample-396bbaa7b3ac.xcframework.zip",
            checksum: "a7a0e28e2931b865559e7a229bbdb363c2d9040e22c85700cd9546ab7243b746"
        ),
        .binaryTarget(
            name: "Libswscale",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-2dc9bcb5918f/Libswscale-396bbaa7b3ac.xcframework.zip",
            checksum: "cfe1406b13f9d30603c351502ff13def7cb428cbeeb9997981ed162a105c05e3"
        ),

        .binaryTarget(
            name: "Libuchardet",
            url: "https://github.com/mpvkit/libuchardet-build/releases/download/0.0.8-xcode/Libuchardet.xcframework.zip",
            checksum: "503202caa0dafb6996b2443f53408a713b49f6c2d4a26d7856fd6143513a50d7"
        ),

        .binaryTarget(
            name: "Libluajit",
            url: "https://github.com/mpvkit/libluajit-build/releases/download/2.1.0-xcode/Libluajit.xcframework.zip",
            checksum: "8e76f267ee100ff5f3bbde7641b2240566df722241cdf8e135be7ef3d29e237a"
        ),

        .binaryTarget(
            name: "Libmpv",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-2dc9bcb5918f/Libmpv-f9aac14e07e5.xcframework.zip",
            checksum: "6ef498bc7eeb08d6bdb70c5bfe5be353d79bb411bcd55c3b574bbc37302ad948"
        ),
        //AUTO_GENERATE_TARGETS_END//
    ]
)
