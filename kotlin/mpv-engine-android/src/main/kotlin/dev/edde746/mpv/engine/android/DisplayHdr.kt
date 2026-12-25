package dev.edde746.mpv.engine.android

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import com.edde746.mpv.GpuVoPolicy

/**
 * The HDR output types of the display playback runs on: the Dolby Vision decoder routing ([GpuVoPolicy]), and an app's
 * own HDR choices (a setting, an output plan).
 */
public object DisplayHdr {
    /** Whether the default display accepts a Dolby Vision signal (Android TV boxes on a DV sink; no phone so far). */
    public fun supportsDolbyVision(context: Context): Boolean = Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION in hdrTypes(context)

    /**
     * The default display's HDR types (`Display.HdrCapabilities.HDR_TYPE_*`), without the ones the user turned off in
     * the system's display settings; empty when it reports none.
     */
    public fun hdrTypes(context: Context): IntArray {
        val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return IntArray(0)
        // Deprecated for the mode's own list (API 34), which still names the types the user turned off.
        @Suppress("DEPRECATION")
        return display.hdrCapabilities?.supportedHdrTypes ?: IntArray(0)
    }
}
