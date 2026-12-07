package com.example.autodetectapp

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import androidx.camera.core.ImageProxy

object ImageFrames {
    /** Crop to the preview viewport, then rotate into the upright orientation the user sees. */
    fun toUprightBitmap(image: ImageProxy): Bitmap {
        val raw = image.toBitmap()
        val cropped = crop(raw, image.cropRect)
        val rotation = image.imageInfo.rotationDegrees
        if (rotation == 0) return cropped
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(cropped, 0, 0, cropped.width, cropped.height, matrix, true).also {
            if (it !== cropped) cropped.recycle()
        }
    }

    private fun crop(source: Bitmap, crop: Rect): Bitmap {
        if (crop.width() <= 0 || crop.height() <= 0) return source
        val left = crop.left.coerceIn(0, source.width - 1)
        val top = crop.top.coerceIn(0, source.height - 1)
        val right = crop.right.coerceIn(left + 1, source.width)
        val bottom = crop.bottom.coerceIn(top + 1, source.height)
        if (left == 0 && top == 0 && right == source.width && bottom == source.height) return source
        return Bitmap.createBitmap(source, left, top, right - left, bottom - top).also {
            if (it !== source) source.recycle()
        }
    }
}
