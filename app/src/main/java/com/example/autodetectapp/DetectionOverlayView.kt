package com.example.autodetectapp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

/** Draws detection boxes in PreviewView FILL_CENTER coordinates. */
class DetectionOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    var imageWidth: Int = 1
    var imageHeight: Int = 1

    var detections: List<DetectionBox> = emptyList()
        set(value) {
            field = value
            invalidate()
        }

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * resources.displayMetrics.density
        color = Color.parseColor("#00E5FF")
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 14f * resources.displayMetrics.density
        setShadowLayer(4f, 0f, 0f, Color.BLACK)
    }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (imageWidth <= 0 || imageHeight <= 0 || detections.isEmpty()) return
        val scale = max(width / imageWidth.toFloat(), height / imageHeight.toFloat())
        val dx = (width - imageWidth * scale) / 2f
        val dy = (height - imageHeight * scale) / 2f
        for (box in detections) {
            rect.set(
                box.left * scale + dx,
                box.top * scale + dy,
                box.right * scale + dx,
                box.bottom * scale + dy,
            )
            canvas.drawRect(rect, boxPaint)
            canvas.drawText(
                "${box.label} ${(box.score * 100).toInt()}%",
                rect.left,
                (rect.top - 8f).coerceAtLeast(textPaint.textSize),
                textPaint,
            )
        }
    }
}
