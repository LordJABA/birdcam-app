package com.local.birdcam

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Rational
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

class MainActivity : ComponentActivity() {

    private lateinit var previewView: PreviewView

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var ioExecutor: ExecutorService

    // Focus parameters
    private var minFocusMeters = 0.15f
    private var maxFocusDiopters by mutableFloatStateOf(1f / 0.15f)
    private var hardwareLevel = CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY

    // Compose Reactive State
    private var currentPhase by mutableStateOf(CameraPhase.DISARMED)
    private var remainSeconds by mutableFloatStateOf(0f)
    private var previewContentAspectRatio by mutableFloatStateOf(9f / 16f)
    private var currentFocusDiopters by mutableFloatStateOf(2.2f)
    private var motionThreshold by mutableIntStateOf(22)
    private var armDelaySeconds by mutableFloatStateOf(2.0f)
    private var currentShutter by mutableStateOf("1/1000")
    private var currentIso by mutableIntStateOf(800)
    private var currentRoi by mutableStateOf(Roi(46f, 18f, 34f, 36f))
    private var currentMeanLuma by mutableIntStateOf(-1)
    private var currentClippedHighlightPercent by mutableFloatStateOf(0f)
    private var shotCount by mutableIntStateOf(0)
    private var cameraWarnVisible by mutableStateOf(true)
    private var lensToastNote by mutableStateOf("")
    private var sessionTelemetryText by mutableStateOf("")

    // ZSL Ring Buffer
    private val zslCapacity = 8
    private val postTriggerCount = 4
    private val zslBuffer = ArrayDeque<BufferedFrame>(zslCapacity)
    private var postFramesRemaining = 0
    private var activeBurstName = ""
    private var activeBurstFrames = mutableListOf<BufferedFrame>()

    private class BufferedFrame(
        val nv21: ByteArray,
        val width: Int,
        val height: Int,
        val rotationDegrees: Int,
        val timestampMs: Long
    )

    private var minChangedPixelsRatio = 0.008

    // Exposure options mapped per lens
    private val canonicalShutterNs = listOf(
        125_000L,   // 1/8000s
        250_000L,   // 1/4000s
        500_000L,   // 1/2000s
        1_000_000L, // 1/1000s
        2_000_000L  // 1/500s
    )
    private val canonicalIso = listOf(100, 200, 400, 800, 1600, 3200)

    private var shutterOptions = mutableListOf<Pair<String, Long>>()
    private var isoOptions = mutableListOf<Int>()
    private var shutterNs = 1_000_000L
    private var isoValue = 800

    // Telemetry
    @Volatile private var meanLuma = 0
    @Volatile private var clippedHighlightPercent = 0.0
    @Volatile private var measuredFps = 0.0
    private var fpsFrameCount = 0
    private var fpsWindowStartMs = 0L

    // Lens handling
    private val backLenses = androidx.compose.runtime.mutableStateListOf<Pair<String, String>>()
    private var lensIndex by mutableIntStateOf(0)

    private val isArmed = AtomicBoolean(false)
    private val isCapturing = AtomicBoolean(false)
    private val lastShotTimestamp = AtomicLong(0L)
    private val cooldownMs = 700L

    private var armTimestampMs = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private var settleRunnable: Runnable? = null
    private var noteRunnable: Runnable? = null

    private lateinit var motionAnalyzer: MotionAnalyzer

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera() else finish()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER
        }

        cameraExecutor = Executors.newSingleThreadExecutor()
        ioExecutor = Executors.newSingleThreadExecutor()
        motionAnalyzer = MotionAnalyzer()
        BirdClassifier.init(this)

        loadSettings()

        savedInstanceState?.let { s ->
            currentFocusDiopters = s.getFloat("focusDiopters", currentFocusDiopters)
            motionThreshold = s.getInt("motionThreshold", motionThreshold)
            currentRoi = Roi(
                x = s.getFloat("roiLeft", 0.46f) * 100f,
                y = s.getFloat("roiTop", 0.18f) * 100f,
                w = s.getFloat("roiWidth", 0.34f) * 100f,
                h = s.getFloat("roiHeight", 0.36f) * 100f
            )
            shutterNs = s.getLong("shutterNs", 1_000_000L)
            isoValue = s.getInt("isoValue", 800)
            armDelaySeconds = s.getFloat("armDelaySeconds", 2.0f)
            lensIndex = s.getInt("lensIndex", 0)
            shotCount = s.getInt("shotCount", 0)
            if (s.getBoolean("armed", false)) {
                isArmed.set(true)
                applyScreenDimming(true)
                armTimestampMs = SystemClock.elapsedRealtime()
                if (armDelaySeconds <= 0f) {
                    currentPhase = CameraPhase.ARMED
                } else {
                    currentPhase = CameraPhase.SETTLING
                    remainSeconds = armDelaySeconds
                    scheduleSettlingCountdown()
                }
            }
        }

        updateSessionTelemetry()

        setContent {
            val selectedLensIndex = if (backLenses.isEmpty()) 0 else lensIndex % backLenses.size
            val lensName = backLenses.getOrNull(selectedLensIndex)?.second
                ?.substringBefore(" [cam ") ?: "Back"
            val isPortrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
            val fallbackAspectRatio = if (isPortrait) 9f / 16f else 16f / 9f
            val marks = marksFor(maxFocusDiopters)
            val focusProgress = diopterToSlider(currentFocusDiopters, marks)

            BirdcamTheme {
                BirdcamStudio(
                    previewView = previewView,
                    lensName = lensName,
                    lensSwitchEnabled = backLenses.size > 1,
                    previewAspectRatio = previewContentAspectRatio.takeIf { it > 0f } ?: fallbackAspectRatio,
                    phase = currentPhase,
                    remain = remainSeconds,
                    shutter = currentShutter,
                    iso = currentIso,
                    meanLuma = currentMeanLuma,
                    clippedHighlightPercent = currentClippedHighlightPercent,
                    diopter = currentFocusDiopters,
                    progress = focusProgress,
                    marks = marks,
                    threshold = motionThreshold,
                    delay = armDelaySeconds,
                    roi = currentRoi,
                    shots = shotCount,
                    sessionText = sessionTelemetryText,
                    warn = cameraWarnVisible,
                    lensNote = lensToastNote,
                    onLensClick = { cycleLens() },
                    onPictureClick = { /* Picture tapped */ },
                    onWarnDismiss = { cameraWarnVisible = false },
                    onShutterClick = { cycleShutter() },
                    onIsoClick = { cycleIso() },
                    onFocusChange = { newProgress ->
                        currentFocusDiopters = sliderToDiopter(newProgress, marks)
                        applyManualCamera2Settings()
                        updateSessionTelemetry()
                    },
                    onSenseChange = { newSense ->
                        motionThreshold = newSense.coerceAtLeast(5)
                        updateSessionTelemetry()
                    },
                    onDelayChange = { delta ->
                        val next = ((armDelaySeconds + delta * 0.5f) * 10f).toInt() / 10f
                        armDelaySeconds = next.coerceIn(0f, 5.0f)
                        updateSessionTelemetry()
                    },
                    onRoiChange = { newRoi ->
                        currentRoi = clampRoi(newRoi)
                        resetMotionAnalyzer()
                        updateSessionTelemetry()
                    },
                    onArmClick = { toggleArm() }
                )
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putFloat("focusDiopters", currentFocusDiopters)
        outState.putInt("motionThreshold", motionThreshold)
        outState.putFloat("roiLeft", currentRoi.x / 100f)
        outState.putFloat("roiTop", currentRoi.y / 100f)
        outState.putFloat("roiWidth", currentRoi.w / 100f)
        outState.putFloat("roiHeight", currentRoi.h / 100f)
        outState.putLong("shutterNs", shutterNs)
        outState.putInt("isoValue", currentIso)
        outState.putFloat("armDelaySeconds", armDelaySeconds)
        outState.putInt("lensIndex", lensIndex)
        outState.putInt("shotCount", shotCount)
        outState.putBoolean("armed", isArmed.get())
    }

    private fun showLensToast(note: String) {
        lensToastNote = note
        noteRunnable?.let { mainHandler.removeCallbacks(it) }
        noteRunnable = Runnable { lensToastNote = "" }
        mainHandler.postDelayed(noteRunnable!!, 2400L)
    }

    private fun cycleLens() {
        if (backLenses.size < 2) return
        val previousFocus = currentFocusDiopters
        lensIndex = (lensIndex + 1) % backLenses.size
        bindSelectedLens()
        val selectedLensName = backLenses[lensIndex].second.substringBefore(" [cam ")
        showLensToast(
            if (currentFocusDiopters < previousFocus - 0.01f) {
                "$selectedLensName only reaches ${formatFocus(currentFocusDiopters)}."
            } else {
                "$selectedLensName. Still at ${formatFocus(currentFocusDiopters)}."
            }
        )
    }

    private fun cycleShutter() {
        if (isCapturing.get() || shutterOptions.isEmpty()) return
        val idx = shutterOptions.indexOfFirst { it.second == shutterNs }
        val next = shutterOptions[(idx + 1) % shutterOptions.size]
        shutterNs = next.second
        currentShutter = next.first
        applyManualCamera2Settings()
        updateSessionTelemetry()
    }

    private fun cycleIso() {
        if (isCapturing.get() || isoOptions.isEmpty()) return
        val idx = isoOptions.indexOf(currentIso)
        val next = isoOptions[(idx + 1) % isoOptions.size]
        currentIso = next
        isoValue = next
        applyManualCamera2Settings()
        updateSessionTelemetry()
    }

    private fun toggleArm() {
        if (currentPhase != CameraPhase.DISARMED) {
            // Disarm or cancel
            isArmed.set(false)
            currentPhase = CameraPhase.DISARMED
            settleRunnable?.let { mainHandler.removeCallbacks(it) }
            resetMotionAnalyzer()
            applyScreenDimming(false)
            updateSessionTelemetry()
            return
        }

        // Arming
        shotCount = 0
        resetMotionAnalyzer()
        isArmed.set(true)
        applyScreenDimming(true)

        if (armDelaySeconds <= 0f) {
            currentPhase = CameraPhase.ARMED
        } else {
            currentPhase = CameraPhase.SETTLING
            remainSeconds = armDelaySeconds
            armTimestampMs = SystemClock.elapsedRealtime()
            scheduleSettlingCountdown()
        }
        updateSessionTelemetry()
    }

    private fun scheduleSettlingCountdown() {
        settleRunnable?.let { mainHandler.removeCallbacks(it) }
        settleRunnable = object : Runnable {
            override fun run() {
                val elapsedSec = (SystemClock.elapsedRealtime() - armTimestampMs) / 1000f
                val rem = (armDelaySeconds - elapsedSec).coerceAtLeast(0f)
                remainSeconds = (rem * 10f).toInt() / 10f
                if (rem <= 0f) {
                    currentPhase = CameraPhase.ARMED
                    updateSessionTelemetry()
                } else if (currentPhase == CameraPhase.SETTLING) {
                    mainHandler.postDelayed(this, 100L)
                }
            }
        }
        mainHandler.post(settleRunnable!!)
    }

    private fun applyScreenDimming(dimmed: Boolean) {
        runOnUiThread {
            window.attributes = window.attributes.apply {
                screenBrightness = if (dimmed) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
        }
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val provider = cameraProviderFuture.get()
            cameraProvider = provider
            discoverBackLenses(provider)
            bindSelectedLens()
        }, ContextCompat.getMainExecutor(this))
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun discoverBackLenses(provider: ProcessCameraProvider) {
        backLenses.clear()
        for (info in provider.availableCameraInfos) {
            val camId = Camera2CameraInfo.from(info).cameraId
            val facing = Camera2CameraInfo.from(info).getCameraCharacteristic(
                CameraCharacteristics.LENS_FACING
            )
            if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue
            val focalMm = Camera2CameraInfo.from(info).getCameraCharacteristic(
                CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS
            )
            val label = if (focalMm != null && focalMm.isNotEmpty()) "${focalMm[0]}mm" else "back"
            backLenses.add(camId to "$label [cam $camId]")
        }
        if (backLenses.isEmpty()) {
            backLenses.add("0" to "back [cam 0]")
        }
        lensIndex %= backLenses.size
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun bindSelectedLens() {
        val provider = cameraProvider ?: return
        val chosen = backLenses.getOrNull(lensIndex % backLenses.size) ?: backLenses.first()
        val chosenId = chosen.first

        val selector = CameraSelector.Builder()
            .addCameraFilter { cameraInfos ->
                cameraInfos.filter { Camera2CameraInfo.from(it).cameraId == chosenId }
            }
            .build()

        val preview = Preview.Builder().build().also {
            it.surfaceProvider = previewView.surfaceProvider
        }

        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setJpegQuality(95)
            .build()
        imageCapture = capture

        val analysisResolutionSelector = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(1920, 1080),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()

        val imageAnalyzer = ImageAnalysis.Builder()
            .setResolutionSelector(analysisResolutionSelector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { it.setAnalyzer(cameraExecutor, motionAnalyzer) }

        try {
            provider.unbindAll()
            val portrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
            val aspect = if (portrait) Rational(9, 16) else Rational(16, 9)
            val displayRotation = previewView.display?.rotation ?: Surface.ROTATION_0
            val viewPort = ViewPort.Builder(aspect, displayRotation)
                .setScaleType(ViewPort.FILL_CENTER)
                .build()
            val useCaseGroup = UseCaseGroup.Builder()
                .setViewPort(viewPort)
                .addUseCase(preview)
                .addUseCase(capture)
                .addUseCase(imageAnalyzer)
                .build()
            camera = provider.bindToLifecycle(this, selector, useCaseGroup)
            preview.resolutionInfo?.let { resolutionInfo ->
                val cropWidth = resolutionInfo.cropRect.width()
                val cropHeight = resolutionInfo.cropRect.height()
                if (cropWidth > 0 && cropHeight > 0) {
                    val rotated = resolutionInfo.rotationDegrees % 180 != 0
                    previewContentAspectRatio = if (rotated) {
                        cropHeight.toFloat() / cropWidth
                    } else {
                        cropWidth.toFloat() / cropHeight
                    }
                }
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Cannot bind lens ${chosen.second}: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }

        camera?.let { cam ->
            val info = Camera2CameraInfo.from(cam.cameraInfo)

            val minFocus = info.getCameraCharacteristic(
                CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE
            )
            if (minFocus != null && minFocus > 0f) {
                minFocusMeters = minFocus
            } else {
                minFocusMeters = 0.15f
            }
            maxFocusDiopters = 1f / minFocusMeters

            hardwareLevel = info.getCameraCharacteristic(
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL
            ) ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY

            currentFocusDiopters = currentFocusDiopters.coerceIn(0f, maxFocusDiopters)

            buildExposureOptions(info)
            applyManualCamera2Settings()
            updateSessionTelemetry()
        }

        resetMotionAnalyzer()
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun applyManualCamera2Settings(diopters: Float = currentFocusDiopters) {
        val cam = camera ?: return
        val control = Camera2CameraControl.from(cam.cameraControl)
        val info = Camera2CameraInfo.from(cam.cameraInfo)

        val builder = CaptureRequestOptions.Builder()
            .setCaptureRequestOption(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_OFF
            )
            .setCaptureRequestOption(
                CaptureRequest.LENS_FOCUS_DISTANCE,
                diopters.coerceIn(0f, maxFocusDiopters)
            )

        selectTargetFpsRange(info)?.let { targetRange ->
            builder.setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                targetRange
            )
        }

        val isoRange: Range<Int>? = info.getCameraCharacteristic(
            CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE
        )
        val iso = if (isoRange != null) {
            currentIso.coerceIn(isoRange.lower, isoRange.upper)
        } else {
            currentIso
        }

        if (shutterNs > 0L) {
            val exposureRange: Range<Long>? = info.getCameraCharacteristic(
                CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE
            )
            val exposure = if (exposureRange != null) {
                shutterNs.coerceIn(exposureRange.lower, exposureRange.upper)
            } else {
                shutterNs
            }

            builder
                .setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_MODE,
                    CaptureRequest.CONTROL_AE_MODE_OFF
                )
                .setCaptureRequestOption(
                    CaptureRequest.SENSOR_EXPOSURE_TIME,
                    exposure
                )
                .setCaptureRequestOption(
                    CaptureRequest.SENSOR_SENSITIVITY,
                    iso
                )
        } else {
            builder.setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_MODE,
                CaptureRequest.CONTROL_AE_MODE_ON
            )
        }

        control.setCaptureRequestOptions(builder.build())
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun buildExposureOptions(info: Camera2CameraInfo) {
        val exposureRange: Range<Long>? = info.getCameraCharacteristic(
            CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE
        )
        shutterOptions.clear()
        for (ns in canonicalShutterNs) {
            if (exposureRange == null || exposureRange.contains(ns)) {
                shutterOptions.add(shutterLabel(ns) to ns)
            }
        }
        shutterOptions.add("Auto" to 0L)
        if (shutterNs != 0L && shutterOptions.none { it.second == shutterNs }) {
            shutterNs = shutterOptions.filter { it.second > 0L }
                .minByOrNull { abs(it.second - shutterNs) }?.second ?: shutterNs
        }

        val isoRange: Range<Int>? = info.getCameraCharacteristic(
            CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE
        )
        isoOptions.clear()
        if (isoRange == null) {
            isoOptions.add(currentIso)
        } else {
            for (iso in canonicalIso) {
                if (isoRange.contains(iso)) isoOptions.add(iso)
            }
            if (isoOptions.isEmpty()) {
                isoOptions.add(currentIso.coerceIn(isoRange.lower, isoRange.upper))
            }
        }
        if (isoOptions.none { it == currentIso }) {
            currentIso = isoOptions.minByOrNull { abs(it - currentIso) } ?: currentIso
            isoValue = currentIso
        }

        currentShutter = shutterLabel(shutterNs)
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun selectTargetFpsRange(info: Camera2CameraInfo): Range<Int>? {
        val ranges = info.getCameraCharacteristic(
            CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
        ) ?: return null
        if (ranges.isEmpty()) return null

        ranges.firstOrNull { it.lower == 60 && it.upper == 60 }?.let { return it }
        ranges.firstOrNull { it.lower == 30 && it.upper == 30 }?.let { return it }
        ranges.firstOrNull { it.upper >= 30 }?.let { return it }
        return ranges.maxByOrNull { it.upper }
    }

    private fun shutterLabel(ns: Long): String =
        if (ns <= 0L) "Auto" else "1/${(1_000_000_000.0 / ns).toLong()}"

    private fun updateSessionTelemetry() {
        val stateStr = when (currentPhase) {
            CameraPhase.DISARMED -> "DISARMED"
            CameraPhase.SETTLING -> "SETTLING"
            CameraPhase.ARMED -> "ARMED"
        }
        val hwStr = when (hardwareLevel) {
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            else -> "LEVEL_3"
        }
        val exp = exposure(currentMeanLuma, currentClippedHighlightPercent)

        sessionTelemetryText = listOf(
            "v${BuildConfig.VERSION_NAME}  $stateStr  $hwStr",
            "Focus ${engineerFocus(currentFocusDiopters)}",
            "Thr $motionThreshold",
            "ROI ${currentRoi.w.toInt()}%x${currentRoi.h.toInt()}%@${currentRoi.x.toInt()},${currentRoi.y.toInt()}",
            "Sh ${if (currentShutter == "Auto") "Auto" else "${currentShutter}s"}  ISO $currentIso",
            exp.line,
            "Dly ${String.format(Locale.US, "%.1fs", armDelaySeconds)}",
            "Shots $shotCount"
        ).joinToString("\n")
    }

    private inner class MotionAnalyzer : ImageAnalysis.Analyzer {
        private var prevLuma: ByteArray? = null
        private var lastExposureUiUpdateMs = 0L

        fun reset() {
            prevLuma = null
            synchronized(zslBuffer) {
                zslBuffer.clear()
            }
            postFramesRemaining = 0
            activeBurstFrames.clear()
            isCapturing.set(false)
        }

        override fun analyze(image: ImageProxy) {
            try {
                val yPlane = image.planes[0]
                val buffer = yPlane.buffer
                val rowStride = yPlane.rowStride
                val width = image.width
                val height = image.height
                val rotationDegrees = image.imageInfo.rotationDegrees
                val now = System.currentTimeMillis()

                fpsFrameCount++
                if (fpsWindowStartMs == 0L) {
                    fpsWindowStartMs = now
                } else {
                    val elapsedMs = now - fpsWindowStartMs
                    if (elapsedMs >= 1000L) {
                        measuredFps = (fpsFrameCount * 1000.0) / elapsedMs
                        fpsFrameCount = 0
                        fpsWindowStartMs = now
                    }
                }

                val step = 4
                val sampledW = (width + step - 1) / step
                val sampledH = (height + step - 1) / step
                val totalSamples = sampledW * sampledH
                val currentLuma = ByteArray(totalSamples)

                var idx = 0
                var lumaSum = 0L
                var clippedCount = 0
                var y = 0
                while (y < height) {
                    val rowOffset = y * rowStride
                    var x = 0
                    while (x < width) {
                        if (idx < totalSamples && rowOffset + x < buffer.limit()) {
                            val sampleByte = buffer.get(rowOffset + x)
                            val luma = sampleByte.toInt() and 0xFF
                            currentLuma[idx++] = sampleByte
                            lumaSum += luma
                            if (luma > 250) clippedCount++
                        }
                        x += step
                    }
                    y += step
                }

                if (idx > 0) {
                    meanLuma = (lumaSum / idx).toInt()
                    clippedHighlightPercent = (clippedCount * 100.0) / idx
                    if (lastExposureUiUpdateMs == 0L || now - lastExposureUiUpdateMs >= 1000L) {
                        lastExposureUiUpdateMs = now
                        val sampledMeanLuma = meanLuma
                        val sampledClippedPercent = clippedHighlightPercent.toFloat()
                        mainHandler.post {
                            currentMeanLuma = sampledMeanLuma
                            currentClippedHighlightPercent = sampledClippedPercent
                            updateSessionTelemetry()
                        }
                    }
                }

                val previous = prevLuma
                prevLuma = currentLuma

                if (isCapturing.get() && postFramesRemaining > 0) {
                    activeBurstFrames.add(
                        BufferedFrame(
                            nv21 = imageProxyToNv21(image),
                            width = width,
                            height = height,
                            rotationDegrees = rotationDegrees,
                            timestampMs = now
                        )
                    )
                    postFramesRemaining--
                    if (postFramesRemaining == 0) {
                        val framesToSave = activeBurstFrames.toList()
                        val burstId = activeBurstName
                        activeBurstFrames.clear()
                        isCapturing.set(false)
                        flushBurstToDisk(burstId, framesToSave)
                    }
                    return
                }

                if (isArmed.get() && !isCapturing.get()) {
                    val frame = BufferedFrame(
                        nv21 = imageProxyToNv21(image),
                        width = width,
                        height = height,
                        rotationDegrees = rotationDegrees,
                        timestampMs = now
                    )
                    synchronized(zslBuffer) {
                        if (zslBuffer.size >= zslCapacity) {
                            zslBuffer.removeFirst()
                        }
                        zslBuffer.addLast(frame)
                    }
                }

                if (previous == null || previous.size != currentLuma.size) return
                if (!isArmed.get() || isCapturing.get()) return

                if (currentPhase == CameraPhase.SETTLING) return
                if (now - lastShotTimestamp.get() < cooldownMs) return

                val bufRoi = roiInBufferSpace(rotationDegrees)
                val rLeft = (bufRoi[0] * sampledW).toInt().coerceIn(0, sampledW)
                val rTop = (bufRoi[1] * sampledH).toInt().coerceIn(0, sampledH)
                val rRight = (bufRoi[2] * sampledW).toInt().coerceIn(rLeft, sampledW)
                val rBottom = (bufRoi[3] * sampledH).toInt().coerceIn(rTop, sampledH)
                val roiSamples = (rRight - rLeft) * (rBottom - rTop)
                if (roiSamples <= 0) return

                var changedPixels = 0
                for (yy in rTop until rBottom) {
                    val rowBase = yy * sampledW
                    for (xx in rLeft until rRight) {
                        val i = rowBase + xx
                        val diff = abs(
                            (currentLuma[i].toInt() and 0xFF) - (previous[i].toInt() and 0xFF)
                        )
                        if (diff > motionThreshold) changedPixels++
                    }
                }

                val changedRatio = changedPixels.toDouble() / roiSamples
                if (changedRatio >= minChangedPixelsRatio && BirdClassifier.classify(currentLuma) > 0f) {
                    lastShotTimestamp.set(now)
                    triggerZslBurst(now)
                }
            } finally {
                image.close()
            }
        }
    }

    private fun roiInBufferSpace(rotationDegrees: Int): FloatArray {
        val l = (currentRoi.x / 100f).coerceIn(0f, 1f)
        val t = (currentRoi.y / 100f).coerceIn(0f, 1f)
        val r = ((currentRoi.x + currentRoi.w) / 100f).coerceIn(l, 1f)
        val b = ((currentRoi.y + currentRoi.h) / 100f).coerceIn(t, 1f)
        return when (((rotationDegrees % 360) + 360) % 360) {
            90 -> floatArrayOf(t, 1f - r, b, 1f - l)
            180 -> floatArrayOf(1f - r, 1f - b, 1f - l, 1f - t)
            270 -> floatArrayOf(1f - b, l, 1f - t, r)
            else -> floatArrayOf(l, t, r, b)
        }
    }

    private fun resetMotionAnalyzer() {
        if (cameraExecutor.isShutdown) return
        cameraExecutor.execute { motionAnalyzer.reset() }
    }

    private fun triggerZslBurst(triggerTimeMs: Long) {
        if (!isCapturing.compareAndSet(false, true)) return

        activeBurstName = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
            .format(triggerTimeMs)
        activeBurstFrames.clear()

        synchronized(zslBuffer) {
            activeBurstFrames.addAll(zslBuffer)
            zslBuffer.clear()
        }
        postFramesRemaining = postTriggerCount
    }

    private fun flushBurstToDisk(burstId: String, frames: List<BufferedFrame>) {
        ioExecutor.execute {
            val total = frames.size
            frames.forEachIndexed { index, frame ->
                val suffix = ('a'.code + index).toChar().toString()
                val displayName = "TIT_${burstId}_v${BuildConfig.VERSION_NAME}_$suffix"
                try {
                    val jpegBytes = nv21ToJpeg(frame.nv21, frame.width, frame.height, 95)
                    val contentValues = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/BirdCam")
                    }
                    val uri = contentResolver.insert(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        contentValues
                    )
                    if (uri != null) {
                        contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(jpegBytes)
                        }
                        shotCount++
                        stampPhotoSync(
                            uri,
                            frame.rotationDegrees,
                            exposureStamp(index, total, suffix)
                        )
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed saving ZSL frame $suffix", e)
                }
            }
            runOnUiThread { updateSessionTelemetry() }
        }
    }

    private fun imageProxyToNv21(image: ImageProxy): ByteArray {
        val width = image.width
        val height = image.height
        val ySize = width * height
        val uvSize = width * height / 2
        val nv21 = ByteArray(ySize + uvSize)

        val yBuffer = image.planes[0].buffer
        val uBuffer = image.planes[1].buffer
        val vBuffer = image.planes[2].buffer

        val yRowStride = image.planes[0].rowStride
        val yPixelStride = image.planes[0].pixelStride
        var pos = 0

        if (yRowStride == width && yPixelStride == 1) {
            yBuffer.rewind()
            yBuffer.get(nv21, 0, ySize)
            pos = ySize
        } else {
            for (row in 0 until height) {
                val rowStart = row * yRowStride
                for (col in 0 until width) {
                    nv21[pos++] = yBuffer.get(rowStart + col * yPixelStride)
                }
            }
        }

        val vRowStride = image.planes[2].rowStride
        val vPixelStride = image.planes[2].pixelStride
        val uRowStride = image.planes[1].rowStride
        val uPixelStride = image.planes[1].pixelStride
        val chromaHeight = height / 2
        val chromaWidth = width / 2

        for (row in 0 until chromaHeight) {
            val vRowStart = row * vRowStride
            val uRowStart = row * uRowStride
            for (col in 0 until chromaWidth) {
                nv21[pos++] = vBuffer.get(vRowStart + col * vPixelStride)
                nv21[pos++] = uBuffer.get(uRowStart + col * uPixelStride)
            }
        }
        return nv21
    }

    private fun nv21ToJpeg(nv21: ByteArray, width: Int, height: Int, quality: Int): ByteArray {
        val yuvImage = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        val out = ByteArrayOutputStream()
        yuvImage.compressToJpeg(Rect(0, 0, width, height), quality, out)
        return out.toByteArray()
    }

    private fun exposureStamp(index: Int, total: Int, frame: String): String {
        val focus = String.format(Locale.US, "F%.2fD(fixed)", currentFocusDiopters)
        return "BirdCam v" + BuildConfig.VERSION_NAME +
                " Sh" + shutterLabel(shutterNs) +
                " ISO" + currentIso + " " + focus +
                " ZSL[" + (index + 1) + "/" + total + "] frame " + frame
    }

    private fun stampPhotoSync(uri: Uri, rotationDegrees: Int, text: String) {
        try {
            val exifOrientation = when (rotationDegrees) {
                90 -> ExifInterface.ORIENTATION_ROTATE_90
                180 -> ExifInterface.ORIENTATION_ROTATE_180
                270 -> ExifInterface.ORIENTATION_ROTATE_270
                else -> ExifInterface.ORIENTATION_NORMAL
            }
            contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                ExifInterface(pfd.fileDescriptor).also { exif ->
                    exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, text)
                    exif.setAttribute(ExifInterface.TAG_ORIENTATION, exifOrientation.toString())
                    exif.saveAttributes()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "EXIF stamp failed", e)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        ioExecutor.shutdown()
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences("birdcam_prefs", MODE_PRIVATE)
        currentFocusDiopters = prefs.getFloat("focusDiopters", currentFocusDiopters)
        motionThreshold = prefs.getInt("motionThreshold", motionThreshold)
        val rx = prefs.getFloat("roiLeft", 0.46f) * 100f
        val ry = prefs.getFloat("roiTop", 0.18f) * 100f
        val rw = prefs.getFloat("roiWidth", 0.34f) * 100f
        val rh = prefs.getFloat("roiHeight", 0.36f) * 100f
        currentRoi = Roi(rx, ry, rw, rh)
        shutterNs = prefs.getLong("shutterNs", 1_000_000L)
        currentIso = prefs.getInt("isoValue", 800)
        isoValue = currentIso
        armDelaySeconds = prefs.getFloat("armDelaySeconds", 2.0f)
        lensIndex = prefs.getInt("lensIndex", 0)
    }

    private fun saveSettings() {
        val prefs = getSharedPreferences("birdcam_prefs", MODE_PRIVATE)
        prefs.edit().apply {
            putFloat("focusDiopters", currentFocusDiopters)
            putInt("motionThreshold", motionThreshold)
            putFloat("roiLeft", currentRoi.x / 100f)
            putFloat("roiTop", currentRoi.y / 100f)
            putFloat("roiWidth", currentRoi.w / 100f)
            putFloat("roiHeight", currentRoi.h / 100f)
            putLong("shutterNs", shutterNs)
            putInt("isoValue", currentIso)
            putFloat("armDelaySeconds", armDelaySeconds)
            putInt("lensIndex", lensIndex)
            apply()
        }
    }

    override fun onPause() {
        super.onPause()
        saveSettings()
    }

    companion object {
        private const val TAG = "BirdCam"
    }
}
