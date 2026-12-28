package dev.edde746.mpv.engine.android

import com.edde746.mpv.VideoRectPolicy
import dev.edde746.mpv.engine.DynamicRange
import dev.edde746.mpv.engine.PictureCrop
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Where the whole coded frame goes on the video plane so that its [crop] covers [picture]: the plane scales each decoded
 * buffer to its Surface and can't leave a part out, so the Surface is that much larger than the picture. Rounded
 * outward. The subtitle plane above paints what lies outside the picture black ([cropLetterboxFill]).
 */
internal fun frameRect(picture: VideoRectPolicy.Rect, crop: PictureCrop): VideoRectPolicy.Rect {
    val scaleX = (picture.right - picture.left).toDouble() / crop.width
    val scaleY = (picture.bottom - picture.top).toDouble() / crop.height
    return picture.copy(
        left = floor(picture.left - crop.left * scaleX).toInt(),
        top = floor(picture.top - crop.top * scaleY).toInt(),
        right = ceil(picture.right + (crop.frameWidth - crop.left - crop.width) * scaleX).toInt(),
        bottom = ceil(picture.bottom + (crop.frameHeight - crop.top - crop.height) * scaleY).toInt(),
    )
}

/**
 * What the subtitle plane leaves free of a cropped [picture]: a pixel less on the sides [crop] cuts, where the scaler mixes
 * the cut-off part into the picture's outermost line.
 */
internal fun uncoveredRect(picture: VideoRectPolicy.Rect, crop: PictureCrop): VideoRectPolicy.Rect = picture.copy(
    left = picture.left + if (crop.left > 0) 1 else 0,
    top = picture.top + if (crop.top > 0) 1 else 0,
    right = picture.right - if (crop.left + crop.width < crop.frameWidth) 1 else 0,
    bottom = picture.bottom - if (crop.top + crop.height < crop.frameHeight) 1 else 0,
)

/**
 * `vo-mediacodec-letterbox-fill` on a device whose bars are left transparent ([osdPlaneOptions]): filled where the
 * frame's cut-off part lies in them ([cropped]), but not while the display gets HDR ([output]). There the fill would show
 * gray, and the cut-off part is nearly always the black bars the film was coded with.
 */
internal fun cropLetterboxFill(cropped: Boolean, output: DynamicRange?): Boolean =
    cropped && (output == null || output == DynamicRange.SDR)
