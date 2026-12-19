package com.camperguard.app.camera

import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream

/**
 * Converts a CameraX ImageProxy to an upright compressed JPEG byte array
 * using CameraX's native toBitmap() (immune to device-specific YUV stride quirks).
 */
object YuvToJpegHelper {

    fun toJpegBytes(image: ImageProxy, quality: Int = 76): ByteArray? {
        return try {
            val rawBitmap = image.toBitmap()
            val rot = image.imageInfo.rotationDegrees
            val finalBitmap = if (rot != 0) {
                val matrix = Matrix().apply { postRotate(rot.toFloat()) }
                val rotated = Bitmap.createBitmap(
                    rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true
                )
                rawBitmap.recycle()
                rotated
            } else {
                rawBitmap
            }
            val out = ByteArrayOutputStream()
            finalBitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
            finalBitmap.recycle()
            out.toByteArray()
        } catch (_: Exception) {
            null
        }
    }
}
