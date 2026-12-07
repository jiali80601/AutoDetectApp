package com.example.autodetectapp

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.widget.SeekBar
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.example.autodetectapp.databinding.ActivityMainBinding
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private val mainHandler = Handler(Looper.getMainLooper())
    private var rtsp: RtspServer? = null
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }
    private val running = AtomicBoolean(true)
    private val ros = RosBridgeClient(::onRosState)

    @Volatile
    private var detector: ObjectDetectorEngine? = null

    @Volatile
    private var scoreThreshold = 0.5f

    @Volatile
    private var sendImage = false

    private var frames = 0
    private var fpsWindowStart = System.nanoTime()
    private var fps = 0.0
    private var lastImageNs = 0L
    private var lastImuUiMs = 0L
    private lateinit var imu: PhoneImu

    private val cameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCamera() else binding.statusText.setText(R.string.camera_denied)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.preview.scaleType = PreviewView.ScaleType.FILL_CENTER
        binding.preview.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        restoreSettings()
        imu = PhoneImu(this, ::onImuSample)
        binding.imuText.setText(if (imu.available) R.string.imu_waiting else R.string.imu_missing)
        imu.start()
        binding.connectButton.setOnClickListener { onConnectClicked() }
        // 中心服务器模式：启动后自动连接本机 rosbridge
        binding.root.postDelayed({
            if (!ros.wantConnected && binding.hostInput.text.isNotBlank()) onConnectClicked()
        }, 1500)
        loadModel()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onDestroy() {
        running.set(false)
        rtsp?.stop()
        rtsp = null
        if (::imu.isInitialized) imu.stop()
        ros.disconnect()
        cameraExecutor.shutdown()
        try {
            if (!cameraExecutor.awaitTermination(1, TimeUnit.SECONDS)) {
                cameraExecutor.shutdownNow()
            }
        } catch (_: InterruptedException) {
            cameraExecutor.shutdownNow()
            Thread.currentThread().interrupt()
        }
        detector?.close()
        super.onDestroy()
    }

    private fun restoreSettings() {
        binding.hostInput.setText(prefs.getString(KEY_HOST, "127.0.0.1"))
        binding.portInput.setText(prefs.getInt(KEY_PORT, 9090).toString())
        val threshold = prefs.getInt(KEY_THRESHOLD, 50).coerceIn(5, 100)
        scoreThreshold = threshold / 100f
        binding.thresholdSeek.progress = threshold
        binding.thresholdLabel.text = getString(R.string.threshold_label, threshold)
        binding.thresholdSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val clamped = progress.coerceAtLeast(5)
                scoreThreshold = clamped / 100f
                binding.thresholdLabel.text = getString(R.string.threshold_label, clamped)
                if (fromUser) prefs.edit().putInt(KEY_THRESHOLD, clamped).apply()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        sendImage = prefs.getBoolean(KEY_SEND_IMAGE, false)
        binding.sendImageSwitch.isChecked = sendImage
        binding.sendImageSwitch.setOnCheckedChangeListener { _, checked ->
            sendImage = checked
            prefs.edit().putBoolean(KEY_SEND_IMAGE, checked).apply()
        }
    }

    private fun onImuSample(sample: ImuSample) {
        if (ros.connected) ros.publishImu(RosMessages.imuJson(sample))
        val now = SystemClock.elapsedRealtime()
        if (now - lastImuUiMs < 200) return
        lastImuUiMs = now
        mainHandler.post {
            if (!running.get()) return@post
            val attitude = sample.yawPitchRollDegrees()
            binding.imuText.text = getString(
                R.string.imu_line,
                attitude[0],
                attitude[1],
                attitude[2],
            )
        }
    }

    private fun onRosState(state: String) {
        if (!::binding.isInitialized) return
        binding.statusText.text = state
        binding.connectButton.setText(if (ros.wantConnected) R.string.disconnect else R.string.connect)
    }

    private fun onConnectClicked() {
        if (ros.wantConnected) {
            ros.disconnect()
            return
        }
        val host = binding.hostInput.text.toString().trim()
        val port = binding.portInput.text.toString().toIntOrNull()
        if (host.isEmpty()) {
            binding.statusText.setText(R.string.host_empty)
            return
        }
        if (port == null || port !in 1..65535) {
            binding.statusText.setText(R.string.port_invalid)
            return
        }
        prefs.edit().putString(KEY_HOST, host).putInt(KEY_PORT, port).apply()
        ros.connect(host, port)
    }

    private fun loadModel() {
        binding.statsText.setText(R.string.status_loading_model)
        cameraExecutor.execute {
            try {
                val engine = ObjectDetectorEngine.create(applicationContext)
                detector = engine
                mainHandler.post {
                    if (!running.get()) return@post
                    binding.statsText.text = getString(R.string.status_ready, engine.acceleratorLabel)
                }
            } catch (error: Exception) {
                Log.e(TAG, "model load failed", error)
                mainHandler.post {
                    binding.statusText.text = getString(R.string.status_model_failed, error.message ?: error.javaClass.simpleName)
                }
            }
        }
    }

    private fun startCamera() {
        binding.preview.post {
            val future = ProcessCameraProvider.getInstance(this)
            future.addListener({
                val provider = future.get()
                val preview = Preview.Builder()
                    .build()
                    .also { it.surfaceProvider = binding.preview.surfaceProvider }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setResolutionSelector(resolutionOf(Size(640, 480)))
                    .build()
                analysis.setAnalyzer(cameraExecutor, this::analyze)
                try {
                    provider.unbindAll()
                    val viewport = binding.preview.viewPort
                    if (viewport != null) {
                        val group = UseCaseGroup.Builder()
                            .setViewPort(viewport)
                            .addUseCase(preview)
                            .addUseCase(analysis)
                            .build()
                        provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, group)
                    } else {
                        provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                    }
                } catch (error: Exception) {
                    Log.e(TAG, "camera bind failed", error)
                    binding.statusText.text = getString(R.string.camera_failed, error.message ?: error.javaClass.simpleName)
                }
            }, ContextCompat.getMainExecutor(this))
        }
    }

    private fun resolutionOf(size: Size): ResolutionSelector {
        return ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
            )
            .build()
    }

    private fun analyze(image: ImageProxy) {
        if (!running.get()) {
            image.close()
            return
        }
        val engine = detector
        if (engine == null) {
            image.close()
            return
        }
        var bitmap: Bitmap? = null
        try {
            bitmap = ImageFrames.toUprightBitmap(image)
            val frame = bitmap
            val start = SystemClock.elapsedRealtimeNanos()
            val boxes = engine.detect(frame).filter { it.score >= scoreThreshold }
            val inferenceMs = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0
            val currentFps = tickFps()
            if (rtsp == null) {
                rtsp = RtspServer(8554, "/live", frame.width, frame.height, 15).also { it.start() }
            }
            rtsp?.pushFrame(frame)
            if (ros.connected) {
                ros.publishDetections(
                    RosMessages.detectionsJson(frame.width, frame.height, engine.acceleratorLabel, inferenceMs, boxes)
                )
                maybeSendImage(frame)
            }
            val labels = boxes.joinToString("  ") { "${it.label} ${(it.score * 100).toInt()}%" }
            val frameWidth = frame.width
            val frameHeight = frame.height
            mainHandler.post {
                if (!running.get()) return@post
                binding.overlay.imageWidth = frameWidth
                binding.overlay.imageHeight = frameHeight
                binding.overlay.detections = boxes
                binding.statsText.text = getString(
                    R.string.stats_line,
                    engine.acceleratorLabel,
                    currentFps,
                    inferenceMs,
                    boxes.size,
                )
                binding.labelsText.text = labels
            }
        } catch (error: Exception) {
            Log.e(TAG, "detect failed", error)
            mainHandler.post {
                binding.statusText.text = getString(R.string.detect_failed, error.message ?: error.javaClass.simpleName)
            }
        } finally {
            bitmap?.recycle()
            image.close()
        }
    }

    private fun maybeSendImage(bitmap: Bitmap) {
        if (!sendImage) return
        val now = System.nanoTime()
        if (now - lastImageNs < IMAGE_INTERVAL_NS) return
        lastImageNs = now
        val jpeg = ByteArrayOutputStream()
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 70, jpeg)) return
        ros.publishImage(RosMessages.imageJson(bitmap.width, bitmap.height, jpeg.toByteArray()))
    }

    private fun tickFps(): Double {
        frames++
        val now = System.nanoTime()
        val elapsed = now - fpsWindowStart
        if (elapsed >= 500_000_000L) {
            fps = frames * 1_000_000_000.0 / elapsed
            frames = 0
            fpsWindowStart = now
        }
        return fps
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val PREFS = "ros"
        private const val KEY_HOST = "host"
        private const val KEY_PORT = "port"
        private const val KEY_THRESHOLD = "threshold"
        private const val KEY_SEND_IMAGE = "send_image"
        private const val IMAGE_INTERVAL_NS = 66_000_000L
    }
}
