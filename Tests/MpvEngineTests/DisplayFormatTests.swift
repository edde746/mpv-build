import CoreMedia
import CoreVideo
@testable import MpvEngine
import XCTest

final class DisplayFormatTests: XCTestCase {
    func testProfile7IsAskedForAsTheDecodersProfile81() {
        let format = format(.dolbyVision, profile: 7, level: 6)
        XCTAssertEqual(format.doviProfile, 8)
        XCTAssertEqual(format.doviCompatibility, 1)
        XCTAssertEqual(format.doviLevel, 6)
    }

    func testOtherProfilesStayWithoutACompatibility() {
        let format = format(.dolbyVision, profile: 5, level: 9)
        XCTAssertEqual(format.doviProfile, 5)
        XCTAssertNil(format.doviCompatibility)
        XCTAssertEqual(format.doviLevel, 9)
    }

    func testTheLevelCountsOnlyForDolbyVision() {
        XCTAssertNil(format(.hdr10, profile: nil, level: 6).doviLevel)
    }

    func testOnlyAPeakAboveSdrWhiteExtendsTheDynamicRange() {
        var format = format(.hdr10, profile: nil, level: nil)
        XCTAssertFalse(format.extendsDynamicRange)
        format.sigPeak = 1
        XCTAssertFalse(format.extendsDynamicRange)
        format.sigPeak = 10
        XCTAssertTrue(format.extendsDynamicRange)
    }

    func testACaptureTakesAnAnamorphicFrameAtItsDisplayAspect() throws {
        var buffer: CVPixelBuffer?
        XCTAssertEqual(CVPixelBufferCreate(nil, 720, 576, kCVPixelFormatType_32BGRA, nil, &buffer), kCVReturnSuccess)
        let frame = try XCTUnwrap(buffer)
        XCTAssertEqual(MpvDisplayLayer.displaySize(frame), CGSize(width: 720, height: 576))
        // PAL 16:9: pixels 64:45 wide.
        let aspect = [kCVImageBufferPixelAspectRatioHorizontalSpacingKey: 64, kCVImageBufferPixelAspectRatioVerticalSpacingKey: 45]
        CVBufferSetAttachment(frame, kCVImageBufferPixelAspectRatioKey, aspect as CFDictionary, .shouldPropagate)
        XCTAssertEqual(MpvDisplayLayer.displaySize(frame), CGSize(width: 1024, height: 576))
    }

    func testHdrModesCarryTheirTransfer() throws {
        let pq = try XCTUnwrap(format(.sdr, profile: nil, level: nil).formatDescription(range: .hdr10))
        XCTAssertEqual(CMFormatDescriptionGetMediaSubType(pq), kCMVideoCodecType_HEVC)
        XCTAssertEqual(transfer(pq), kCMFormatDescriptionTransferFunction_SMPTE_ST_2084_PQ as String)
        let hlg = try XCTUnwrap(format(.hlg, profile: nil, level: nil).formatDescription(range: .hlg))
        XCTAssertEqual(transfer(hlg), kCMFormatDescriptionTransferFunction_ITU_R_2100_HLG as String)
        let sdr = try XCTUnwrap(format(.hdr10, profile: nil, level: nil).formatDescription(range: .sdr))
        XCTAssertEqual(transfer(sdr), kCMFormatDescriptionTransferFunction_ITU_R_709_2 as String)
        let dimensions = CMVideoFormatDescriptionGetDimensions(sdr)
        XCTAssertEqual(dimensions.width, 3840)
        XCTAssertEqual(dimensions.height, 2160)
    }

    func testDolbyVisionModeCarriesTheConfigurationRecord() throws {
        let format = format(.dolbyVision, profile: 8, level: 6)
        let description = try XCTUnwrap(format.formatDescription(range: .dolbyVision))
        XCTAssertEqual(CMFormatDescriptionGetMediaSubType(description), kCMVideoCodecType_DolbyVisionHEVC)
        let atoms = CMFormatDescriptionGetExtension(
            description, extensionKey: kCMFormatDescriptionExtension_SampleDescriptionExtensionAtoms
        ) as? [String: Data]
        XCTAssertEqual(atoms?["dvvC"], MpvDisplayFormat.doviConfigurationRecord(profile: 8, level: 6, compatibility: 1))
    }

    func testDolbyVisionWithoutAProfileHasNoMode() {
        XCTAssertNil(format(.dolbyVision, profile: nil, level: nil).formatDescription(range: .dolbyVision))
    }

    func testConfigurationRecordPacking() {
        let record = MpvDisplayFormat.doviConfigurationRecord(profile: 8, level: 6, compatibility: 1)
        XCTAssertEqual(record.count, 24)
        // Version 1.0; profile 8, level 6, RPU and BL present; compatibility 1.
        XCTAssertEqual(Array(record.prefix(5)), [1, 0, 0x10, 0x35, 0x10])
        XCTAssertTrue(record.dropFirst(5).allSatisfy { $0 == 0 })
    }

    private func format(_ range: MpvDynamicRange, profile: Int?, level: Int?) -> MpvDisplayFormat {
        MpvDisplayFormat(
            dynamicRange: range, width: 3840, height: 2160, refreshRate: 23.976, doviProfile: profile, doviLevel: level, tall: false
        )
    }

    private func transfer(_ description: CMFormatDescription) -> String? {
        CMFormatDescriptionGetExtension(description, extensionKey: kCMFormatDescriptionExtension_TransferFunction) as? String
    }
}
