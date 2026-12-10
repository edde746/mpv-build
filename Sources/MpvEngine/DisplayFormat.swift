import CoreMedia
import Foundation

/// The dynamic range of a video, or of what a display is asked for.
public enum MpvDynamicRange: String, Sendable, CaseIterable {
    case sdr
    case hdr10
    case hlg
    case dolbyVision
}

/// What the screen should be set up for while a video plays: its dynamic range, size, rate and, for Dolby Vision, the
/// configuration the decoder outputs. A player derives it from mpv once the file's first frame is up (`video-params`,
/// the track's Dolby Vision fields) and sets the display up by it: EDR on iOS and the Mac
/// (`MpvDisplayLayer.showExtendedDynamicRange`, for a video that `extendsDynamicRange`), `AVDisplayCriteria` on tvOS
/// (`formatDescription`).
public struct MpvDisplayFormat: Equatable, Sendable {
    public var dynamicRange: MpvDynamicRange
    public var width: Int
    public var height: Int
    /// The video's frame rate as the display should take it, in Hz; nil when the track declares none, and the display
    /// keeps its rate.
    public var refreshRate: Double?
    /// The Dolby Vision profile and level the decoder outputs; the level is nil unless `dynamicRange` is Dolby Vision.
    public var doviProfile: Int?
    public var doviLevel: Int?
    /// The Dolby Vision base layer's signal compatibility (1 = HDR10), when known.
    public var doviCompatibility: Int?
    /// The picture as it shows, its rotation counted, is taller than wide.
    public var tall: Bool
    /// The video's peak over SDR white (`video-params/sig-peak`); nil when mpv reports none.
    public var sigPeak: Double?
    /// mpv's names of the video's transfer, primaries and matrix (`video-params/gamma`, `primaries`, `colormatrix`).
    public var gamma: String?
    public var primaries: String?
    public var colorMatrix: String?

    /// `doviProfile` is the track's as mpv reports it (`video-params/dovi-profile`), `doviLevel` its level, which
    /// counts only for Dolby Vision. mpv-build's FFmpeg rewrites profile 7 to 8.1 (an HDR10-compatible base) before
    /// VideoToolbox decodes it (its default conversion mode, `auto`), so the display is asked for what the decoder emits.
    public init(
        dynamicRange: MpvDynamicRange,
        width: Int,
        height: Int,
        refreshRate: Double?,
        doviProfile: Int?,
        doviLevel: Int?,
        tall: Bool,
        sigPeak: Double? = nil,
        gamma: String? = nil,
        primaries: String? = nil,
        colorMatrix: String? = nil
    ) {
        self.dynamicRange = dynamicRange
        self.width = width
        self.height = height
        self.refreshRate = refreshRate
        self.tall = tall
        if doviProfile == 7 {
            self.doviProfile = 8
            doviCompatibility = 1
        } else {
            self.doviProfile = doviProfile
            doviCompatibility = nil
        }
        self.doviLevel = dynamicRange == .dolbyVision ? doviLevel : nil
        self.sigPeak = sigPeak
        self.gamma = gamma
        self.primaries = primaries
        self.colorMatrix = colorMatrix
    }

    /// The video is brighter than SDR white (its peak is above 1): only then does EDR show more of it, and costs the
    /// power it does.
    public var extendsDynamicRange: Bool { (sigPeak ?? 0) > 1 }

    /// A format description that only describes the display mode `range` asks for at this format's size (it is never
    /// enqueued: `AVDisplayCriteria(refreshRate:formatDescription:)` reads it): HEVC with the range's colour tags, or a
    /// synthetic `dvh1` with this format's Dolby Vision configuration record. Nil for Dolby Vision without a profile,
    /// or when Core Media refuses it.
    public func formatDescription(range: MpvDynamicRange) -> CMVideoFormatDescription? {
        var codec = kCMVideoCodecType_HEVC
        var extensions: [CFString: Any]
        switch range {
        case .sdr:
            extensions = [
                kCMFormatDescriptionExtension_ColorPrimaries: kCMFormatDescriptionColorPrimaries_ITU_R_709_2,
                kCMFormatDescriptionExtension_TransferFunction: kCMFormatDescriptionTransferFunction_ITU_R_709_2,
                kCMFormatDescriptionExtension_YCbCrMatrix: kCMFormatDescriptionYCbCrMatrix_ITU_R_709_2,
            ]
        case .hdr10, .hlg:
            extensions = [
                kCMFormatDescriptionExtension_ColorPrimaries: kCMFormatDescriptionColorPrimaries_ITU_R_2020,
                kCMFormatDescriptionExtension_TransferFunction: range == .hlg
                    ? kCMFormatDescriptionTransferFunction_ITU_R_2100_HLG
                    : kCMFormatDescriptionTransferFunction_SMPTE_ST_2084_PQ,
                kCMFormatDescriptionExtension_YCbCrMatrix: kCMFormatDescriptionYCbCrMatrix_ITU_R_2020,
            ]
        case .dolbyVision:
            guard let profile = doviProfile else { return nil }
            // Profile 8 without a known compatibility id is almost always HDR10-based (mpv does not expose the id).
            let compatibility = doviCompatibility ?? (profile == 8 ? 1 : 0)
            let record = Self.doviConfigurationRecord(profile: profile, level: doviLevel ?? 0, compatibility: compatibility)
            codec = kCMVideoCodecType_DolbyVisionHEVC
            extensions = [
                kCMFormatDescriptionExtension_SampleDescriptionExtensionAtoms:
                    [(profile > 7 ? "dvvC" : "dvcC") as CFString: record as CFData] as CFDictionary,
                kCMFormatDescriptionExtension_ColorPrimaries: kCMFormatDescriptionColorPrimaries_ITU_R_2020,
                kCMFormatDescriptionExtension_TransferFunction: kCMFormatDescriptionTransferFunction_SMPTE_ST_2084_PQ,
                kCMFormatDescriptionExtension_YCbCrMatrix: kCMFormatDescriptionYCbCrMatrix_ITU_R_2020,
            ]
        }
        var description: CMVideoFormatDescription?
        let status = CMVideoFormatDescriptionCreate(
            allocator: kCFAllocatorDefault,
            codecType: codec,
            width: Int32(clamping: width),
            height: Int32(clamping: height),
            extensions: extensions as CFDictionary,
            formatDescriptionOut: &description
        )
        return status == noErr ? description : nil
    }

    /// The 24-byte Dolby Vision decoder configuration record (ETSI TS 103 572 §7.1.1; the packing mpv-build's FFmpeg
    /// VideoToolbox patch uses): version 1.0, then profile, level and the RPU/BL present flags, then the base layer's
    /// compatibility id.
    static func doviConfigurationRecord(profile: Int, level: Int, compatibility: Int) -> Data {
        var record = [UInt8](repeating: 0, count: 24)
        record[0] = 1
        let flags = UInt16(profile & 0x7f) << 9 | UInt16(level & 0x3f) << 3 | 1 << 2 | 1 << 0
        record[2] = UInt8(flags >> 8)
        record[3] = UInt8(flags & 0xff)
        record[4] = UInt8(compatibility & 0x0f) << 4
        return Data(record)
    }
}
