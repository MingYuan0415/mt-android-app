package com.microtech.ui.devicelink

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import androidx.core.graphics.createBitmap
import com.microtech.link.file.WallpaperInfo
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Every coordinate is in native display pixels, independent of the phone's preview size. */
internal data class WallpaperCrop(val zoom: Float = 1f, val x: Float = 0f, val y: Float = 0f)

internal class WallpaperFrame(sourceWidth: Int, sourceHeight: Int, info: WallpaperInfo) {
    val width = info.width
    val height = info.height
    private val cover = max(width.toFloat() / sourceWidth, height.toFloat() / sourceHeight)
    private val baseWidth = max(width.toFloat(), sourceWidth * cover)
    private val baseHeight = max(height.toFloat(), sourceHeight * cover)

    fun transform(
        crop: WallpaperCrop,
        focusX: Float,
        focusY: Float,
        panX: Float,
        panY: Float,
        factor: Float,
    ): WallpaperCrop {
        val zoom = (crop.zoom * factor).coerceIn(1f, 4f)
        val ratio = zoom / crop.zoom
        val limitX = (baseWidth * zoom - width) / 2
        val limitY = (baseHeight * zoom - height) / 2
        // Keep the image point under the pinch centroid until an edge reaches the viewport.
        val x = crop.x * ratio + (focusX - width / 2f) * (1 - ratio) + panX
        val y = crop.y * ratio + (focusY - height / 2f) * (1 - ratio) + panY
        return WallpaperCrop(zoom,
            if (limitX == 0f) 0f else x.coerceIn(-limitX, limitX),
            if (limitY == 0f) 0f else y.coerceIn(-limitY, limitY))
    }

    fun draw(canvas: Canvas, bitmap: Bitmap, crop: WallpaperCrop) {
        val w = baseWidth * crop.zoom
        val h = baseHeight * crop.zoom
        val left = (width - w) / 2 + crop.x
        val top = (height - h) / 2 + crop.y
        canvas.drawColor(Color.rgb(6, 9, 26))
        canvas.drawBitmap(bitmap, null, RectF(left, top, left + w, top + h), Paint(Paint.FILTER_BITMAP_FLAG))
    }

    fun encode(bitmap: Bitmap, crop: WallpaperCrop): ByteArray {
        val output = createBitmap(width, height)
        try {
            draw(Canvas(output), bitmap, crop)
            val bytes = ByteArrayOutputStream()
            if (!output.compress(Bitmap.CompressFormat.JPEG, 90, bytes)) throw IOException()
            return bytes.toByteArray()
        } finally {
            output.recycle()
        }
    }
}

/** ImageDecoder applies EXIF orientation. Keep extra detail for zoom, with a bounded software bitmap. */
internal fun decodeWallpaper(resolver: ContentResolver, uri: Uri, target: WallpaperInfo): Bitmap {
    return ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, image, _ ->
        val w = image.size.width
        val h = image.size.height
        val detail = min(w / target.width, h / target.height) / 4
        val pixels = ceil(sqrt(w.toDouble() * h / 6_000_000)).toInt()
        val edge = ceil(max(w, h) / 6144.0).toInt()
        decoder.setTargetSampleSize(maxOf(1, detail, pixels, edge))
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
    }
}
