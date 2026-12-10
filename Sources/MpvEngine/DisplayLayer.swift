import AVFoundation
import CoreImage
import OSLog

/// The `AVSampleBufferDisplayLayer` vo_avfoundation presents into (`MpvCore.start`'s layer), as a view shows it. The
/// view keeps what it decides: the scale it reads, the clipping around the layer, and on tvOS the display's mode instead
/// of EDR. `logger`, where given, gets a line for each change. On the main thread, where vo_avfoundation reads the
/// layer.
@MainActor
public enum MpvDisplayLayer {
    /// `layer` at the size of `container`, centred in it, at `scale`: bounds and position rather than frame, which the
    /// zoom transform (`show`) changes, and no implicit animation, as the VO tracks the layer's bounds and contentsScale
    /// for the output's size in pixels.
    public static func place(_ layer: AVSampleBufferDisplayLayer, in container: CGRect, scale: CGFloat) {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        layer.bounds = CGRect(origin: .zero, size: container.size)
        layer.position = CGPoint(x: container.midX, y: container.midY)
        layer.contentsScale = scale
        CATransaction.commit()
    }

    /// Shows the picture at `gravity` (`resizeAspect` to fit it, `resizeAspectFill` to cover the layer), stretched by
    /// `stretchX` and `stretchY` (a picture fitted to the layer and then scaled to fill it), and zoomed by `zoom` as a
    /// scale of the layer about its centre, `clip` clipping it to the view around only while zoomed. The layer's bounds
    /// stay, so the VO, which tracks them, sees no change; the transform sits on the display layer itself, as the video
    /// plane ignores a container's sublayer transform. vo_avfoundation's own zoom would re-render every frame through
    /// Core Image and lose HDR and Dolby Vision. Picture in picture shows the layer's frames, not its transform.
    public static func show(
        _ layer: AVSampleBufferDisplayLayer,
        gravity: AVLayerVideoGravity,
        zoom: Double,
        stretchX: Double,
        stretchY: Double,
        logger: Logger? = nil,
        clip: (Bool) -> Void
    ) {
        let zoomed = abs(zoom - 1) >= 0.0005
        let scaleX = zoom * stretchX
        let scaleY = zoom * stretchY
        let identity = abs(scaleX - 1) < 0.0005 && abs(scaleY - 1) < 0.0005
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        if layer.videoGravity != gravity { layer.videoGravity = gravity }
        clip(zoomed)
        layer.transform = identity ? CATransform3DIdentity : CATransform3DMakeScale(scaleX, scaleY, 1)
        CATransaction.commit()
        logger?.notice("video layer gravity=\(gravity.rawValue, privacy: .public) scale=\(scaleX)x\(scaleY)")
    }

    #if !os(tvOS)
    /// EDR lets `layer` show HDR frames above SDR white; off, the system tone-maps them to SDR. A layer has this switch
    /// from iOS 17 and macOS 14.
    @available(iOS 17.0, macOS 14.0, *)
    public static func showExtendedDynamicRange(_ layer: AVSampleBufferDisplayLayer, _ enabled: Bool, logger: Logger? = nil) {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        if #available(iOS 26.0, macOS 26.0, *) {
            layer.preferredDynamicRange = enabled ? .high : .standard
        } else {
            layer.wantsExtendedDynamicRangeContent = enabled
        }
        CATransaction.commit()
        logger?.notice("display layer EDR \(enabled ? "on" : "off", privacy: .public)")
    }
    #endif

    /// The frame `layer` shows, at the video's display aspect, with the subtitles over it that vo_avfoundation shows on
    /// its subtitle layer (another sample buffer layer beside or inside `layer`): what mpv's `screenshot subtitles`
    /// writes, which mpv can't take of a hardware-decoded frame (its writer can't read a VideoToolbox buffer). Nil
    /// without a frame on screen.
    @available(iOS 17.4, macOS 14.4, tvOS 17.4, *)
    public static func capture(_ layer: AVSampleBufferDisplayLayer) -> CGImage? {
        guard let space = layer.superlayer, let buffer = layer.sampleBufferRenderer.displayedPixelBuffer(),
              let frame = image(buffer), let sRGB = CGColorSpace(name: CGColorSpace.sRGB)
        else { return nil }
        let size = displaySize(buffer)
        guard let drawing = CGContext(
            data: nil, width: Int(size.width), height: Int(size.height), bitsPerComponent: 8, bytesPerRow: 0,
            space: sRGB, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue
        ) else { return nil }
        drawing.draw(frame, in: CGRect(origin: .zero, size: size))
        // The picture's place among the layers: where the display layer fits it. The subtitle layer's frame maps from
        // there into the capture.
        let picture = AVMakeRect(aspectRatio: size, insideRect: layer.frame)
        let scale = CGSize(width: size.width / picture.width, height: size.height / picture.height)
        let subtitleLayers = ((space.sublayers ?? []) + (layer.sublayers ?? []))
            .compactMap { $0 as? AVSampleBufferDisplayLayer }
            .filter { $0 !== layer && !$0.isHidden }
        for subtitles in subtitleLayers {
            guard let overlay = subtitles.sampleBufferRenderer.displayedPixelBuffer().flatMap(image) else { continue }
            let rect = subtitles.convert(subtitles.bounds, to: space)
            let x = (rect.minX - picture.minX) * scale.width
            #if os(macOS)
            let y = (rect.minY - picture.minY) * scale.height
            #else
            // UIKit's layers lay out top down, the bitmap bottom up.
            let y = size.height - (rect.maxY - picture.minY) * scale.height
            #endif
            drawing.draw(overlay, in: CGRect(x: x, y: y, width: rect.width * scale.width, height: rect.height * scale.height))
        }
        return drawing.makeImage()
    }

    private static func image(_ buffer: CVPixelBuffer) -> CGImage? {
        context.createCGImage(CIImage(cvPixelBuffer: buffer), from: CGRect(
            x: 0, y: 0, width: CVPixelBufferGetWidth(buffer), height: CVPixelBufferGetHeight(buffer)
        ))
    }

    private static let context = CIContext()

    /// The buffer's size at its pixel aspect ratio: an anamorphic video's is wider than it is stored.
    nonisolated static func displaySize(_ buffer: CVPixelBuffer) -> CGSize {
        let width = CGFloat(CVPixelBufferGetWidth(buffer))
        let height = CGFloat(CVPixelBufferGetHeight(buffer))
        guard let aspect = CVBufferCopyAttachment(buffer, kCVImageBufferPixelAspectRatioKey, nil) as? [CFString: Int],
              let across = aspect[kCVImageBufferPixelAspectRatioHorizontalSpacingKey],
              let down = aspect[kCVImageBufferPixelAspectRatioVerticalSpacingKey], across > 0, down > 0
        else { return CGSize(width: width, height: height) }
        return CGSize(width: (width * CGFloat(across) / CGFloat(down)).rounded(), height: height)
    }
}
