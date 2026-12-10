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
            url: "https://github.com/mpvkit/libass-build/releases/download/0.17.4/Libunibreak.xcframework.zip",
            checksum: "001087c0e927ae00f604422b539898b81eb77230ea7700597b70393cd51e946c"
        ),

        .binaryTarget(
            name: "Libfreetype",
            url: "https://github.com/mpvkit/libass-build/releases/download/0.17.4/Libfreetype.xcframework.zip",
            checksum: "f2840aba1ce35e51c0595557eee82c908dac8e32108ecc0661301c06061e051c"
        ),

        .binaryTarget(
            name: "Libfribidi",
            url: "https://github.com/mpvkit/libass-build/releases/download/0.17.4/Libfribidi.xcframework.zip",
            checksum: "4a55513792ef7a17893875f74cc84c56f3657e8768c07a7a96f563a11dc4b743"
        ),

        .binaryTarget(
            name: "Libharfbuzz",
            url: "https://github.com/mpvkit/libass-build/releases/download/0.17.4/Libharfbuzz.xcframework.zip",
            checksum: "91558d8497d9d97bc11eeef8b744d104315893bfee8f17483d8002e14565f84b"
        ),

        .binaryTarget(
            name: "Libass",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-80dd15672986/Libass-5eeb94544c02.xcframework.zip",
            checksum: "b3573eaf3e3c4c979d57cd0da79e3fd0ef18cce32eeffab0748b4993d0c88b71"
        ),

        .binaryTarget(
            name: "Libbluray",
            url: "https://github.com/mpvkit/libbluray-build/releases/download/1.4.0/Libbluray.xcframework.zip",
            checksum: "bc037d34e2b0b5ab7f202fb371f5fb298136cc66fdf406c2172185d06f53f18d"
        ),

        .binaryTarget(
            name: "Libcrypto",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-80dd15672986/Libcrypto-c20e9f0487fa.xcframework.zip",
            checksum: "b1147e8ef1ce59b1cc2ff1096cec9228d74f26dc7b32d99f09e0444fd801211c"
        ),
        .binaryTarget(
            name: "Libssl",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-80dd15672986/Libssl-c20e9f0487fa.xcframework.zip",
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
            url: "https://github.com/mpvkit/libplacebo-build/releases/download/7.351.0-2512/Libplacebo.xcframework.zip",
            checksum: "3b2bd57b82549566963effadf0891a141448d9f89c7d48fca0b8f823b854bac6"
        ),

        .binaryTarget(
            name: "Libdav1d",
            url: "https://github.com/edde746/libdav1d-build/releases/download/1.5.3-neon/Libdav1d.xcframework.zip",
            checksum: "7965ecf274af5448fa830bc1fec4e78257cf1d7509ed1cd95e32023b7bdff965"
        ),

        .binaryTarget(
            name: "Libavcodec",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-561d7933e14d/Libavcodec-fc1f1013c3a7.xcframework.zip",
            checksum: "9d8a31b54cc72e69d38d5ed7a8900e41c9b2cdea14a8ddfd8d62c841f37f2210"
        ),
        .binaryTarget(
            name: "Libavdevice",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-561d7933e14d/Libavdevice-fc1f1013c3a7.xcframework.zip",
            checksum: "3caf1713c890ba4d9b72dbbe492819ca0e3b1c77a89b14caa22b97cdf65d7ec5"
        ),
        .binaryTarget(
            name: "Libavformat",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-561d7933e14d/Libavformat-fc1f1013c3a7.xcframework.zip",
            checksum: "0f711d96a059df1f25cfed2910eee218915e29be060c0a70d8e2148a8821ac2f"
        ),
        .binaryTarget(
            name: "Libavfilter",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-561d7933e14d/Libavfilter-fc1f1013c3a7.xcframework.zip",
            checksum: "bce04cce72b0f1afd41f92a8e694cd1689ea0908e873f4fbb780a7a96cbf99bf"
        ),
        .binaryTarget(
            name: "Libavutil",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-561d7933e14d/Libavutil-fc1f1013c3a7.xcframework.zip",
            checksum: "f183a3ff4716eef765a376820c3144e50c23d0c637d238a6e5b862dac36b64dd"
        ),
        .binaryTarget(
            name: "Libswresample",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-561d7933e14d/Libswresample-fc1f1013c3a7.xcframework.zip",
            checksum: "8133007e31690cb8636bb0d20f6b9c8465d02a64424af4af99695c2dca956852"
        ),
        .binaryTarget(
            name: "Libswscale",
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-561d7933e14d/Libswscale-fc1f1013c3a7.xcframework.zip",
            checksum: "00b75bd28c1881e963d492c7e2e9080c5b97ecfa49358cd6a0452d870fb633d7"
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
            url: "https://github.com/edde746/mpv-build/releases/download/binaries-80dd15672986/Libmpv-2762f088ed3e.xcframework.zip",
            checksum: "a041af8005b4d557d5206f17e0a83db49e2661b46dbdb490190ce9e7db894451"
        ),
        //AUTO_GENERATE_TARGETS_END//
    ]
)
