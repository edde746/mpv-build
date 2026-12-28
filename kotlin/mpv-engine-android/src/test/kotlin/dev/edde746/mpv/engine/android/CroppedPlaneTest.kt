package dev.edde746.mpv.engine.android

import com.edde746.mpv.VideoRectPolicy.Rect
import dev.edde746.mpv.engine.DynamicRange
import dev.edde746.mpv.engine.PictureCrop
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CroppedPlaneTest {
    @Test
    fun theFrameRunsPastThePictureByWhatTheCropLeavesOut() {
        // A 2.40:1 film coded with its bars, on a 16:9 screen: the frame is the screen again.
        assertEquals(
            Rect(3840, 2160, 0, 0, 3840, 2160),
            frameRect(Rect(3840, 2160, 0, 280, 3840, 1880), PictureCrop(1920, 1080, 0, 140, 1920, 800)),
        )
        // 4:3 filling the height of a wide phone.
        assertEquals(
            Rect(2400, 1080, 240, 0, 2160, 1080),
            frameRect(Rect(2400, 1080, 480, 0, 1920, 1080), PictureCrop(1920, 1080, 240, 0, 1440, 1080)),
        )
    }

    @Test
    fun anUnevenCropMovesTheFrameOffTheCentre() {
        assertEquals(
            Rect(1920, 1080, -100, -40, 1820, 1040),
            frameRect(Rect(1920, 1080, 0, 100, 1800, 980), PictureCrop(1920, 1080, 100, 140, 1800, 880)),
        )
    }

    @Test
    fun anAnamorphicFrameIsStretchedAsItsPicture() {
        // 720x576 shown 16:9, 72 lines cut above and below: the display size widens the lines, the crop counts coded pixels.
        assertEquals(
            Rect(1024, 432, 0, -72, 1024, 504),
            frameRect(Rect(1024, 432, 0, 0, 1024, 432), PictureCrop(720, 576, 0, 72, 720, 432)),
        )
    }

    @Test
    fun theBlackTakesThePicturesOutermostLineOnTheCutSidesOnly() {
        val picture = Rect(1920, 1080, 240, 0, 1680, 1080)
        assertEquals(Rect(1920, 1080, 241, 0, 1679, 1080), uncoveredRect(picture, PictureCrop(1920, 1080, 240, 0, 1440, 1080)))
        assertEquals(Rect(1920, 1080, 240, 0, 1680, 1079), uncoveredRect(picture, PictureCrop(1440, 1088, 0, 0, 1440, 1080)))
    }

    @Test
    fun aTransparentLetterboxIsPaintedOnlyOverACutOffPartInSdr() {
        assertTrue(cropLetterboxFill(cropped = true, output = DynamicRange.SDR))
        assertTrue(cropLetterboxFill(cropped = true, output = null))
        assertFalse(cropLetterboxFill(cropped = true, output = DynamicRange.DOLBY_VISION))
        assertFalse(cropLetterboxFill(cropped = false, output = DynamicRange.SDR))
    }
}
