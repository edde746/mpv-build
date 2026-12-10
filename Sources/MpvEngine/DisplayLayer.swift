import AVFoundation
import OSLog

/// The `AVSampleBufferDisplayLayer` vo_avfoundation presents into (mpv's `wid`, `MpvConfiguration.wid(of:)`), as a
/// view shows it. The view keeps what it decides: the scale it reads, the clipping around the layer, and on tvOS the
/// display's mode instead of EDR. `logger`, where given, gets a line for each change.
extension AVSampleBufferDisplayLayer {
    /// The layer at the size of `container`, centred in it, at `scale`: bounds and position rather than frame, which the
    /// zoom transform (`show`) changes, and no implicit animation, as the VO tracks the layer's bounds and contentsScale
    /// for the output's size in pixels.
    public func place(in container: CGRect, scale: CGFloat) {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        bounds = CGRect(origin: .zero, size: container.size)
        position = CGPoint(x: container.midX, y: container.midY)
        contentsScale = scale
        CATransaction.commit()
    }

    /// Shows the picture at `gravity` (`resizeAspect` to fit it, `resizeAspectFill` to cover the layer), stretched by
    /// `stretchX` and `stretchY` (a picture fitted to the layer and then scaled to fill it), and zoomed by `zoom` as a
    /// scale of the layer about its centre, `clip` clipping it to the view around only while zoomed. The layer's bounds
    /// stay, so the VO, which tracks them, sees no change; the transform sits on the display layer itself, as the video
    /// plane ignores a container's sublayer transform. vo_avfoundation's own zoom would re-render every frame through
    /// Core Image and lose HDR and Dolby Vision. Picture in picture shows the layer's frames, not its transform.
    public func show(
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
        if videoGravity != gravity { videoGravity = gravity }
        clip(zoomed)
        transform = identity ? CATransform3DIdentity : CATransform3DMakeScale(scaleX, scaleY, 1)
        CATransaction.commit()
        logger?.notice("video layer gravity=\(gravity.rawValue, privacy: .public) scale=\(scaleX)x\(scaleY)")
    }

    #if !os(tvOS)
    /// EDR lets the layer show HDR frames above SDR white; off, the system tone-maps them to SDR. Before iOS 17 and
    /// macOS 14 the layer has no EDR to turn on.
    public func showExtendedDynamicRange(_ enabled: Bool, logger: Logger? = nil) {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        if #available(iOS 26.0, macOS 26.0, *) {
            preferredDynamicRange = enabled ? .high : .standard
        } else if #available(iOS 17.0, macOS 14.0, *) {
            wantsExtendedDynamicRangeContent = enabled
        }
        CATransaction.commit()
        logger?.notice("display layer EDR \(enabled ? "on" : "off", privacy: .public)")
    }
    #endif
}
