package com.microtech.ui.devicelink

import com.microtech.link.file.WallpaperInfo
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test

class WallpaperFrameTest {
    private val display = WallpaperInfo(UUID.randomUUID(), 368, 448, false, true, "")

    @Test
    fun wideAndTallPhotosClampAtTheDisplayEdges() {
        val wide = WallpaperFrame(1000, 448, display)
        val tall = WallpaperFrame(368, 1000, display)
        val center = WallpaperCrop()
        assertEquals(WallpaperCrop(1f, 316f, 0f), wide.transform(center, 0f, 0f, 999f, 999f, 1f))
        assertEquals(WallpaperCrop(1f, 0f, -276f), tall.transform(center, 0f, 0f, 999f, -999f, 1f))
    }

    @Test
    fun pinchStaysOnTheFingerAndZoomingOutFillsTheScreen() {
        val frame = WallpaperFrame(184, 224, display)
        val zoomed = frame.transform(WallpaperCrop(), 100f, 120f, 10f, -10f, 2f)
        assertEquals(WallpaperCrop(2f, 94f, 94f), zoomed)
        assertEquals(4f, frame.transform(zoomed, 184f, 224f, 0f, 0f, 9f).zoom)
        assertEquals(WallpaperCrop(), frame.transform(zoomed, 0f, 0f, 0f, 0f, 0.1f))
    }
}
