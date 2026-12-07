package com.example.autodetectapp

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

object RosTopics {
    const val DETECTIONS = "/pixel/detections"
    const val IMAGE = "/pixel/image_jpeg"
    const val IMU = "/pixel/imu"
    const val FRAME_ID = "pixel_camera"
    const val IMU_FRAME_ID = "pixel_imu"
}

object RosMessages {
    fun detectionsJson(
        width: Int,
        height: Int,
        accelerator: String,
        inferenceMs: Double,
        boxes: List<DetectionBox>,
    ): String {
        val detections = JSONArray()
        for (box in boxes) {
            val item = JSONObject()
                .put("label", box.label)
                .put("score", box.score.toDouble())
                .put("left", box.left.toDouble())
                .put("top", box.top.toDouble())
                .put("right", box.right.toDouble())
                .put("bottom", box.bottom.toDouble())
            detections.put(item)
        }
        return JSONObject()
            .put("stamp", stamp())
            .put("frame_id", RosTopics.FRAME_ID)
            .put("width", width)
            .put("height", height)
            .put("accelerator", accelerator)
            .put("inference_ms", inferenceMs)
            .put("detections", detections)
            .toString()
    }

    fun imuJson(sample: ImuSample): String {
        val sec = sample.timestampNs / 1_000_000_000L
        var nanosec = (sample.timestampNs % 1_000_000_000L).toInt()
        var stampSec = sec
        if (nanosec < 0) {
            stampSec -= 1
            nanosec += 1_000_000_000
        }
        return JSONObject()
            .put("stamp", JSONObject().put("sec", stampSec).put("nanosec", nanosec))
            .put("frame_id", RosTopics.IMU_FRAME_ID)
            .put(
                "angular_velocity",
                vector(sample.angularVelocityX, sample.angularVelocityY, sample.angularVelocityZ),
            )
            .put(
                "linear_acceleration",
                vector(sample.linearAccelerationX, sample.linearAccelerationY, sample.linearAccelerationZ),
            )
            .put(
                "orientation",
                JSONObject()
                    .put("x", sample.orientationX.toDouble())
                    .put("y", sample.orientationY.toDouble())
                    .put("z", sample.orientationZ.toDouble())
                    .put("w", sample.orientationW.toDouble())
                    .put("valid", sample.orientationValid)
                    .put("accuracy", sample.orientationAccuracyRad.toDouble()),
            )
            .toString()
    }

    fun imageJson(width: Int, height: Int, jpeg: ByteArray): String {
        return JSONObject()
            .put("stamp", stamp())
            .put("frame_id", RosTopics.FRAME_ID)
            .put("width", width)
            .put("height", height)
            .put("format", "jpeg")
            .put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP))
            .toString()
    }

    private fun vector(x: Float, y: Float, z: Float): JSONObject {
        return JSONObject()
            .put("x", x.toDouble())
            .put("y", y.toDouble())
            .put("z", z.toDouble())
    }

    private fun stamp(): JSONObject {
        val now = Instant.now()
        return JSONObject()
            .put("sec", now.epochSecond)
            .put("nanosec", now.nano)
    }
}
