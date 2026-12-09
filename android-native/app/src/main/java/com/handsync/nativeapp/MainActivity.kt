package com.handsync.nativeapp

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Bundle
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mediapipe.framework.image.MediaImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.ImageProcessingOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max

class MainActivity : ComponentActivity() {
    private enum class PendingAction { CAMERA, BLE }

    private lateinit var previewView: PreviewView
    private lateinit var statusView: TextView
    private lateinit var handView: TextView
    private lateinit var anglesView: TextView
    private lateinit var cameraButton: Button
    private lateinit var connectButton: Button
    private lateinit var armButton: Button
    private lateinit var stopButton: Button
    private lateinit var ble: Esp32BleClient

    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null
    private var landmarker: HandLandmarker? = null
    private var cameraRunning = false
    @Volatile private var bleReady = false
    @Volatile private var isArmed = false
    @Volatile private var lastHandVisible = false
    @Volatile private var lastFrameTimestamp = 0L
    @Volatile private var lastFrameAt = 0L
    @Volatile private var lastUiUpdate = 0L
    private var pendingAction: PendingAction? = null
    private val watchdogHandler = Handler(Looper.getMainLooper())
    private val frameWatchdog = object : Runnable {
        override fun run() {
            if (cameraRunning && SystemClock.uptimeMillis() - lastFrameAt > 1_000L && isArmed) {
                lastHandVisible = false
                disarm(sendStop = true)
                setStatus("Camera frames stopped; STOP sent and output disarmed")
            }
            if (cameraRunning) watchdogHandler.postDelayed(this, 500L)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results.values.all { it }
        val action = pendingAction
        pendingAction = null
        if (!granted) {
            setStatus("Permission denied. Allow Camera and Nearby devices in Settings.")
            return@registerForActivityResult
        }
        when (action) {
            PendingAction.CAMERA -> startCamera()
            PendingAction.BLE -> ble.scanAndConnect()
            null -> Unit
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        ble = Esp32BleClient(
            context = this,
            onStatus = { message -> runOnUiThread { setStatus(message) } },
            onReady = { ready ->
                bleReady = ready
                runOnUiThread {
                    connectButton.text = if (ready) "Disconnect ESP32" else "Connect ESP32 BLE"
                    updateArmButton()
                }
            }
        )
        setStatus("Ready. Connect the ESP32, then start the camera.")
    }

    private fun buildUi() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(20))
            setBackgroundColor(0xFF101820.toInt())
        }
        val scroll = ScrollView(this).apply { addView(page) }
        setContentView(scroll)

        page.addView(TextView(this).apply {
            text = "HANDSYNC AI"
            textSize = 24f
            setTextColor(0xFFFFFFFF.toInt())
        })
        page.addView(TextView(this).apply {
            text = "Local hand tracking  ·  ESP32 BLE"
            textSize = 14f
            setTextColor(0xFF9FB2C4.toInt())
            setPadding(0, dp(4), 0, dp(12))
        })

        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        page.addView(previewView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(300)
        ))

        statusView = TextView(this).apply {
            textSize = 14f
            setTextColor(0xFFB8E6E0.toInt())
            setPadding(0, dp(12), 0, dp(4))
        }
        handView = TextView(this).apply {
            textSize = 16f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, dp(4), 0, dp(4))
            text = "Hand: not detected"
        }
        anglesView = TextView(this).apply {
            textSize = 14f
            setTextColor(0xFFE9C46A.toInt())
            setPadding(0, dp(4), 0, dp(12))
            text = "Thumb 0° · Index 0° · Middle 0° · Ring 0° · Pinky 0°"
        }
        page.addView(statusView)
        page.addView(handView)
        page.addView(anglesView)

        cameraButton = makeButton("Start camera") { onCameraPressed() }
        connectButton = makeButton("Connect ESP32 BLE") { onBlePressed() }
        armButton = makeButton("Start following") { onArmPressed() }
        stopButton = makeButton("EMERGENCY STOP") {
            disarm(sendStop = true)
            setStatus("STOP sent; motors are disarmed")
        }
        page.addView(cameraButton)
        page.addView(connectButton)
        page.addView(armButton)
        page.addView(stopButton)

        page.addView(TextView(this).apply {
            text = "Safety: output starts disarmed. Test with servo horns removed and calibrate motor limits before attaching the hand."
            textSize = 12f
            setTextColor(0xFFFFC9A8.toInt())
            setPadding(0, dp(10), 0, 0)
        })
    }

    private fun makeButton(label: String, action: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { action() }
    }

    private fun onCameraPressed() {
        if (cameraRunning) {
            disarm(sendStop = true)
            cameraProvider?.unbindAll()
            cameraRunning = false
            lastHandVisible = false
            cameraButton.text = "Start camera"
            handView.text = "Hand: not detected"
            setStatus("Camera stopped; output disarmed")
        } else {
            requestAction(PendingAction.CAMERA)
        }
    }

    private fun onBlePressed() {
        if (bleReady) {
            disarm(sendStop = true)
            ble.close()
            setStatus("ESP32 disconnected; output disarmed")
        } else {
            requestAction(PendingAction.BLE)
        }
    }

    private fun onArmPressed() {
        if (isArmed) {
            disarm(sendStop = true)
            setStatus("Following stopped")
            return
        }
        if (!bleReady || !cameraRunning || !lastHandVisible) {
            setStatus("Connect ESP32, start camera, and show a hand before arming")
            return
        }
        isArmed = true
        armButton.text = "Stop following"
        setStatus("Following enabled. Keep clear of moving joints.")
    }

    private fun disarm(sendStop: Boolean) {
        if (sendStop && bleReady) ble.sendStop()
        isArmed = false
        runOnUiThread { updateArmButton() }
    }

    private fun updateArmButton() {
        armButton.text = if (isArmed) "Stop following" else "Start following"
        armButton.isEnabled = !isArmed || (bleReady && cameraRunning && lastHandVisible)
    }

    private fun requestAction(action: PendingAction) {
        val permissions = mutableListOf<String>()
        if (action == PendingAction.CAMERA) permissions += Manifest.permission.CAMERA
        if (action == PendingAction.BLE) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                permissions += Manifest.permission.BLUETOOTH_SCAN
                permissions += Manifest.permission.BLUETOOTH_CONNECT
            } else {
                permissions += Manifest.permission.ACCESS_FINE_LOCATION
            }
        }
        val missing = permissions.distinct().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            if (action == PendingAction.CAMERA) startCamera() else ble.scanAndConnect()
        } else {
            pendingAction = action
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startCamera() {
        if (cameraRunning) return
        cameraButton.isEnabled = false
        setStatus("Loading hand model…")
        cameraExecutor.execute {
            try {
                if (landmarker == null) landmarker = createLandmarker()
                runOnUiThread { bindCamera() }
            } catch (e: Exception) {
                runOnUiThread {
                    cameraButton.isEnabled = true
                    setStatus("Could not load hand model: ${e.message ?: "unknown error"}")
                }
            }
        }
    }

    private fun createLandmarker(): HandLandmarker {
        val base = BaseOptions.builder()
            .setModelAssetPath("hand_landmarker.task")
            .build()
        val options = HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(base)
            .setRunningMode(RunningMode.VIDEO)
            .setNumHands(1)
            .setMinHandDetectionConfidence(0.45f)
            .setMinHandPresenceConfidence(0.40f)
            .setMinTrackingConfidence(0.45f)
            .build()
        return HandLandmarker.createFromOptions(this, options)
    }

    private fun bindCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                cameraProvider = provider
                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                analysis.setAnalyzer(cameraExecutor) { proxy ->
                    try {
                        lastFrameAt = SystemClock.uptimeMillis()
                        val mediaImage = proxy.image
                            ?: throw IllegalStateException("Camera returned no image")
                        val mpImage = MediaImageBuilder(mediaImage).build()
                        try {
                            val timestamp = max(SystemClock.uptimeMillis(), lastFrameTimestamp + 1)
                            lastFrameTimestamp = timestamp
                            val imageOptions = ImageProcessingOptions.builder()
                                .setRotationDegrees(proxy.imageInfo.rotationDegrees)
                                .build()
                            val result = landmarker?.detectForVideo(mpImage, imageOptions, timestamp)
                            val hand = result?.landmarks()?.firstOrNull()
                            if (hand == null) {
                                if (lastHandVisible) {
                                    lastHandVisible = false
                                    if (isArmed) {
                                        disarm(sendStop = true)
                                        runOnUiThread { setStatus("Hand lost; STOP sent and output disarmed") }
                                    }
                                    runOnUiThread {
                                        handView.text = "Hand: not detected"
                                        updateArmButton()
                                    }
                                }
                            } else {
                                lastHandVisible = true
                                val values = HandAngles.curls(hand)
                                if (isArmed && bleReady) ble.sendAngles(values)
                                val now = SystemClock.uptimeMillis()
                                if (now - lastUiUpdate > 150) {
                                    lastUiUpdate = now
                                    runOnUiThread {
                                        handView.text = "Hand: detected"
                                        anglesView.text = String.format(
                                            "Thumb %d° · Index %d° · Middle %d° · Ring %d° · Pinky %d°",
                                            values[0], values[1], values[2], values[3], values[4]
                                        )
                                        updateArmButton()
                                    }
                                }
                            }
                        } finally {
                            mpImage.close()
                        }
                    } catch (e: Exception) {
                        lastHandVisible = false
                        if (isArmed) disarm(sendStop = true)
                        runOnUiThread {
                            updateArmButton()
                            setStatus("Frame processing error; output disarmed: ${e.message ?: "unknown error"}")
                        }
                    } finally {
                        proxy.close()
                    }
                }

                provider.unbindAll()
                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_FRONT_CAMERA,
                    preview,
                    analysis
                )
                cameraRunning = true
                lastFrameAt = SystemClock.uptimeMillis()
                watchdogHandler.removeCallbacks(frameWatchdog)
                watchdogHandler.postDelayed(frameWatchdog, 500L)
                cameraButton.isEnabled = true
                cameraButton.text = "Stop camera"
                setStatus("Camera active; processing stays on this phone")
                updateArmButton()
            } catch (e: Exception) {
                cameraButton.isEnabled = true
                setStatus("Could not start camera: ${e.message ?: "unknown error"}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun setStatus(message: String) {
        if (::statusView.isInitialized) statusView.text = message
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onStop() {
        disarm(sendStop = true)
        watchdogHandler.removeCallbacks(frameWatchdog)
        cameraProvider?.unbindAll()
        cameraRunning = false
        lastHandVisible = false
        if (::ble.isInitialized) ble.close()
        super.onStop()
    }

    override fun onDestroy() {
        cameraProvider?.unbindAll()
        cameraExecutor.execute { landmarker?.close() }
        cameraExecutor.shutdown()
        super.onDestroy()
    }
}
