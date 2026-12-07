package com.example.autodetectapp

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import org.tensorflow.lite.support.image.TensorImage
import org.tensorflow.lite.task.core.BaseOptions
import org.tensorflow.lite.task.vision.detector.ObjectDetector

/**
 * Quantized COCO SSD MobileNet. This graph fits Pixel Tensor through NNAPI.
 */
class ObjectDetectorEngine private constructor(
    context: Context,
) : AutoCloseable {
    private val appContext = context.applicationContext
    private var detector: ObjectDetector
    var acceleratorLabel: String
        private set

    init {
        val created = try {
            create(appContext, nnapi = true) to "Tensor NNAPI"
        } catch (error: Exception) {
            Log.w(TAG, "NNAPI init failed, using CPU", error)
            create(appContext, nnapi = false) to "CPU"
        }
        detector = created.first
        acceleratorLabel = created.second
        Log.i(TAG, "detector ready: $acceleratorLabel")
    }

    fun detect(bitmap: Bitmap): List<DetectionBox> {
        return try {
            runDetect(bitmap)
        } catch (error: Exception) {
            if (acceleratorLabel == "CPU") throw error
            Log.w(TAG, "NNAPI inference failed, switching to CPU", error)
            detector.close()
            detector = create(appContext, nnapi = false)
            acceleratorLabel = "CPU"
            runDetect(bitmap)
        }
    }

    override fun close() {
        detector.close()
    }

    private fun runDetect(bitmap: Bitmap): List<DetectionBox> {
        val image = TensorImage.fromBitmap(bitmap)
        return detector.detect(image).mapNotNull { detection ->
            val category = detection.categories.maxByOrNull { it.score } ?: return@mapNotNull null
            val box = detection.boundingBox
            DetectionBox(
                label = category.label?.takeIf { it.isNotBlank() } ?: "class_${category.index}",
                score = category.score,
                left = box.left,
                top = box.top,
                right = box.right,
                bottom = box.bottom,
            )
        }
    }

    companion object {
        private const val TAG = "ObjectDetector"
        private const val MODEL = "detect.tflite"

        fun create(context: Context): ObjectDetectorEngine = ObjectDetectorEngine(context)

        private fun create(context: Context, nnapi: Boolean): ObjectDetector {
            val base = BaseOptions.builder().apply {
                if (nnapi) {
                    useNnapi()
                } else {
                    setNumThreads(4)
                }
            }.build()
            val options = ObjectDetector.ObjectDetectorOptions.builder()
                .setBaseOptions(base)
                .setMaxResults(10)
                .setScoreThreshold(0.30f)
                .build()
            return ObjectDetector.createFromFileAndOptions(context, MODEL, options)
        }
    }
}
