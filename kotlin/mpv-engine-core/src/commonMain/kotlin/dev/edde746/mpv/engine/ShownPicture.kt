package dev.edde746.mpv.engine

/**
 * The picture as mpv's output has it ([MpvState.shownPicture]): its display size [width]×[height] (the pixel aspect and a
 * crop counted, as it is coded), whether the output has yet to turn it by a quarter ([sideways]), and the part of the
 * coded frame it is ([crop]; null for all of it).
 */
public data class ShownPicture(val width: Int, val height: Int, val sideways: Boolean = false, val crop: PictureCrop? = null)

/** The part of a coded [frameWidth]×[frameHeight] frame that is the picture, in the frame's pixels. */
public data class PictureCrop(
    val frameWidth: Int,
    val frameHeight: Int,
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
)
