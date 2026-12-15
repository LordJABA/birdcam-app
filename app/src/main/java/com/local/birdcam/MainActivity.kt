package com.local.birdcam

import com.local.birdcam.BirdClassifier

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
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Rational
import android.util.Size
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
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

class MainActivity : AppCompatActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var controlPanel: View
    private lateinit var roiOverlay: RoiOverlayView
    private lateinit var statusText: TextView
    private lateinit var focusSeekBar: SeekBar
    private lateinit var thresholdSeekBar: SeekBar
    private lateinit var shutterModeBtn: Button
    private lateinit var isoBtn: Button
    private lateinit var armBtn: Button
    private lateinit var lensBtn: Button
    private lateinit var roiXBar: SeekBar
    private lateinit var roiYBar: SeekBar
    private lateinit var roiWBar: SeekBar
    private lateinit var roiHBar: SeekBar
    private lateinit var armDelayBar: SeekBar

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var ioExecutor: ExecutorService

    // FOCUS UNITS (the critical fix):
    //   LENS_INFO_MINIMUM_FOCUS_DISTANCE is in METERS (closest focusable distance)
    //   LENS_FOCUS_DISTANCE is in DIOPTERS (1/meters). Valid range ~ 0 .. 1/minFocusMeters.
    private var minFocusMeters = 0.15f
    private var maxFocusDiopters = 1f / 0.15f // ~6.67D fallback
    private var currentFocusDiopters = 2.2f   // ~45 cm, typical perch distance
    private var hardwareLevel = CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY

    // Step 1: Fixed-Focus Zero-Shutter-Lag (ZSL) Ring Buffer + Post-Trigger Burst.
    // Instead of shifting LENS_FOCUS_DISTANCE mid-burst (which costs 25-45 ms per
    // VCM step and stalls on JPEG disk I/O), we lock focus at the calibrated plane
    // and continuously buffer the last 8 full-HD YUV frames (~260 ms at 30 fps).
    // On trigger, we snapshot the pre-trigger ring buffer + 4 post-trigger frames
    // in RAM and write JPEGs asynchronously on ioExecutor.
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

    private var motionThreshold = 22 // luma delta 0-255
    private var minChangedPixelsRatio = 0.008 // 0.8% of ROI samples must move

    // Motion region of interest as fractions of frame (0..1). Default: full frame.
    private var roiLeft = 0f
    private var roiTop = 0f
    private var roiWidth = 1f
    private var roiHeight = 1f

    // Exposure regulation: shutter + ISO cycle buttons. The option lists are
    // built per lens from the sensor's reported ranges (SENSOR_INFO_EXPOSURE_
    // TIME_RANGE / SENSOR_INFO_SENSITIVITY_RANGE), so a speed the sensor cannot
    // do never appears - no silent clamping. Selections are stored as VALUES
    // (ns / ISO int), so a lens switch or rotation remaps to the nearest
    // supported option instead of a stale index.
    private val canonicalShutterNs = listOf(
        125_000L,   // 1/8000s
        250_000L,   // 1/4000s
        500_000L,   // 1/2000s
        1_000_000L, // 1/1000s
        2_000_000L  // 1/500s
    )
    private val canonicalIso = listOf(100, 200, 400, 800, 1600, 3200)

    private var shutterOptions = mutableListOf<Pair<String, Long>>() // label to ns; 0 = Auto
    private var isoOptions = mutableListOf<Int>()
    private var shutterNs = 1_000_000L // current selection; 0 = Auto
    private var isoValue = 800

    // Step 2: Live brightness & highlight-clipping telemetry updated from MotionAnalyzer
    // and measured analyzer cadence (FPS) so we can verify high-FPS pacing on the device.
    @Volatile private var meanLuma = 0
    @Volatile private var clippedHighlightPercent = 0.0
    @Volatile private var measuredFps = 0.0
    private var fpsFrameCount = 0
    private var fpsWindowStartMs = 0L

    // Lens switching: every back-facing camera the device exposes (main, ultrawide, tele...)
    // Pair = cameraId to human label (focal length + camera id)
    private val backLenses = mutableListOf<Pair<String, String>>()
    private var lensIndex = 0

    private val isArmed = AtomicBoolean(false)
    private val isCapturing = AtomicBoolean(false)
    private val lastShotTimestamp = AtomicLong(0L)
    private val cooldownMs = 700L // Minimum interval between bursts
    private var shotCount = 0

    // ARM settle delay: the motion trigger stays gated for armDelayMs after
    // ARM so finger wobble on the button cannot launch a burst of empty
    // photos. 0 disables the gate. elapsedRealtime is monotonic, so the
    // gate survives device sleeps.
    private var armDelayMs = 2000L
    private var armTimestampMs = 0L
    private var settlingShown = false

    private lateinit var motionAnalyzer: MotionAnalyzer

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera() else finish()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        controlPanel = findViewById(R.id.controlPanel)
        roiOverlay = findViewById(R.id.roiOverlay)
        statusText = findViewById(R.id.statusText)
        focusSeekBar = findViewById(R.id.focusSeekBar)
        thresholdSeekBar = findViewById(R.id.thresholdSeekBar)
        shutterModeBtn = findViewById(R.id.shutterModeBtn)
        isoBtn = findViewById(R.id.isoBtn)
        armBtn = findViewById(R.id.armBtn)
        lensBtn = findViewById(R.id.lensBtn)
        roiXBar = findViewById(R.id.roiXBar)
        roiYBar = findViewById(R.id.roiYBar)
        roiWBar = findViewById(R.id.roiWBar)
        roiHBar = findViewById(R.id.roiHBar)
        armDelayBar = findViewById(R.id.armDelayBar)

        // FIT_CENTER: the whole camera image is visible (letterboxed), so the ROI
        // overlay maps 1:1 onto what the analyzer sees. FILL_CENTER would crop.
        previewView.scaleType = PreviewView.ScaleType.FIT_CENTER

        cameraExecutor = Executors.newSingleThreadExecutor()
        ioExecutor = Executors.newSingleThreadExecutor()
        motionAnalyzer = MotionAnalyzer()
        BirdClassifier.init(this)

        loadSettings()

        // Restore tuning state across config changes (rotation). Fields first,
        // then bar positions BEFORE setupControls attaches listeners, so the
        // programmatic setProgress calls fire no spurious callbacks.
        savedInstanceState?.let { s ->
            currentFocusDiopters = s.getFloat("focusDiopters", currentFocusDiopters)
            motionThreshold = s.getInt("motionThreshold", motionThreshold)
            roiLeft = s.getFloat("roiLeft", 0f)
            roiTop = s.getFloat("roiTop", 0f)
            roiWidth = s.getFloat("roiWidth", 1f)
            roiHeight = s.getFloat("roiHeight", 1f)
            shutterNs = s.getLong("shutterNs", 1_000_000L)
            isoValue = s.getInt("isoValue", 800)
            armDelayMs = s.getLong("armDelayMs", 2000L)
            lensIndex = s.getInt("lensIndex", 0)
            shotCount = s.getInt("shotCount", 0)
            if (s.getBoolean("armed", false)) {
                isArmed.set(true)
                armBtn.text = "DISARM"
                applyArmUiState(true)
                // Rotation usually means the phone just moved - restart the
                // settle gate and show SETTLING until it lapses.
                armTimestampMs = SystemClock.elapsedRealtime()
                settlingShown = armDelayMs > 0L
            }
            focusSeekBar.progress = s.getInt("focusProgress", 0)
            thresholdSeekBar.progress = s.getInt("thresholdProgress", 22)
            roiXBar.progress = (roiLeft * 100).toInt()
            roiYBar.progress = (roiTop * 100).toInt()
            roiWBar.progress = (roiWidth * 100).toInt()
            roiHBar.progress = (roiHeight * 100).toInt()
            armDelayBar.progress = (armDelayMs / 500L).toInt()
            updateStatus()
        }

        setupControls()
        updateRoiOverlay()

        previewView.setOnClickListener {
            if (isArmed.get()) {
                if (controlPanel.visibility == View.GONE) {
                    controlPanel.visibility = View.VISIBLE
                    window.attributes = window.attributes.apply {
                        screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    }
                } else {
                    controlPanel.visibility = View.GONE
                    window.attributes = window.attributes.apply {
                        screenBrightness = 0.01f
                    }
                }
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
        outState.putInt("focusProgress", focusSeekBar.progress)
        outState.putFloat("focusDiopters", currentFocusDiopters)
        outState.putInt("thresholdProgress", thresholdSeekBar.progress)
        outState.putInt("motionThreshold", motionThreshold)
        outState.putFloat("roiLeft", roiLeft)
        outState.putFloat("roiTop", roiTop)
        outState.putFloat("roiWidth", roiWidth)
        outState.putFloat("roiHeight", roiHeight)
        outState.putLong("shutterNs", shutterNs)
        outState.putInt("isoValue", isoValue)
        outState.putLong("armDelayMs", armDelayMs)
        outState.putInt("lensIndex", lensIndex)
        outState.putInt("shotCount", shotCount)
        outState.putBoolean("armed", isArmed.get())
    }

    private fun setupControls() {
        focusSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                currentFocusDiopters = (progress / 1000f) * maxFocusDiopters
                applyManualCamera2Settings()
                updateStatus()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        thresholdSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                motionThreshold = progress.coerceAtLeast(5)
                updateStatus()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        val roiListener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                when (sb?.id) {
                    R.id.roiXBar -> roiLeft = progress / 100f
                    R.id.roiYBar -> roiTop = progress / 100f
                    R.id.roiWBar -> roiWidth = progress / 100f
                    R.id.roiHBar -> roiHeight = progress / 100f
                    else -> Unit
                }
                resetMotionAnalyzer() // drop one frame so ROI edges don't cause a spike
                updateRoiOverlay()
                updateStatus()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        }
        roiXBar.setOnSeekBarChangeListener(roiListener)
        roiYBar.setOnSeekBarChangeListener(roiListener)
        roiWBar.setOnSeekBarChangeListener(roiListener)
        roiHBar.setOnSeekBarChangeListener(roiListener)

        armDelayBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                armDelayMs = progress * 500L
                updateStatus()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        shutterModeBtn.setOnClickListener {
            if (isCapturing.get()) return@setOnClickListener // never mix exposure mid-burst
            if (shutterOptions.isEmpty()) return@setOnClickListener
            val idx = shutterOptions.indexOfFirst { it.second == shutterNs }
            shutterNs = shutterOptions[(idx + 1) % shutterOptions.size].second
            applyManualCamera2Settings()
            updateExposureButtons()
            updateStatus()
        }

        isoBtn.setOnClickListener {
            if (isCapturing.get()) return@setOnClickListener // never mix exposure mid-burst
            if (isoOptions.isEmpty()) return@setOnClickListener
            val idx = isoOptions.indexOf(isoValue)
            isoValue = isoOptions[(idx + 1) % isoOptions.size]
            applyManualCamera2Settings()
            updateExposureButtons()
            updateStatus()
        }

        armBtn.setOnClickListener {
            val nextState = !isArmed.get()
            isArmed.set(nextState)
            armBtn.text = if (nextState) "DISARM" else "ARM"
            applyArmUiState(nextState)
            if (nextState) {
                // New arm session: zero the counter, clear stale ZSL frames, and start settle gate.
                shotCount = 0
                resetMotionAnalyzer()
                armTimestampMs = SystemClock.elapsedRealtime()
                settlingShown = armDelayMs > 0L
            } else {
                resetMotionAnalyzer()
            }
            updateStatus()
        }

        lensBtn.setOnClickListener {
            if (backLenses.size < 2) return@setOnClickListener
            lensIndex = (lensIndex + 1) % backLenses.size
            bindSelectedLens()
            Toast.makeText(this, "Lens: ${backLenses[lensIndex].second}", Toast.LENGTH_SHORT).show()
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val provider = cameraProviderFuture.get()
            cameraProvider = provider
            discoverBackLenses(provider)
            // Only worth showing the switcher when the phone actually has 2+ back lenses
            lensBtn.visibility = if (backLenses.size > 1) View.VISIBLE else View.GONE
            bindSelectedLens()
        }, ContextCompat.getMainExecutor(this))
    }

    @OptIn(ExperimentalCamera2Interop::class)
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
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bindSelectedLens() {
        val provider = cameraProvider ?: return
        val chosen = backLenses.getOrNull(lensIndex) ?: backLenses.first()
        val chosenId = chosen.first

        // Pin CameraX to exactly this camera id (DEFAULT_BACK_CAMERA would
        // always resolve to the phone's default logical lens)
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

        // Request 1920x1080 for ImageAnalysis so the ZSL ring buffer captures crisp,
        // high-resolution frames while keeping subsampled motion analysis fast.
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
            // One shared ViewPort (16:9 upright, 9:16 in portrait) so Preview and
            // ImageAnalysis cover the identical field of view. Without it Preview
            // defaults to 4:3 and the ROI overlay would not match the analyzer.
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
            roiOverlay.setContentAspect(if (portrait) 9f / 16f else 16f / 9f)
            camera = provider.bindToLifecycle(this, selector, useCaseGroup)
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "Cannot bind lens ${chosen.second}: ${e.message}",
                Toast.LENGTH_LONG
            ).show()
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
                Toast.makeText(
                    this,
                    "LENS_INFO_MINIMUM_FOCUS_DISTANCE not reported - using 0.15 m fallback",
                    Toast.LENGTH_LONG
                ).show()
            }
            maxFocusDiopters = 1f / minFocusMeters

            hardwareLevel = info.getCameraCharacteristic(
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL
            ) ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY

            if (hardwareLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY) {
                Toast.makeText(
                    this,
                    "LEGACY camera HAL: manual focus lock will NOT work on this device",
                    Toast.LENGTH_LONG
                ).show()
            }

            // Keep the user's diopter setting if the new lens reaches it; clamp otherwise.
            // Diopters are physical (1/m), so the same perch distance stays in range.
            currentFocusDiopters = currentFocusDiopters.coerceIn(0f, maxFocusDiopters)
            focusSeekBar.progress =
                ((currentFocusDiopters / maxFocusDiopters) * 1000).toInt().coerceIn(0, 1000)

            val capabilities = info.getCameraCharacteristic(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES
            )
            if (capabilities == null ||
                !capabilities.contains(
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
                )
            ) {
                Toast.makeText(
                    this,
                    "Camera lacks MANUAL_SENSOR capability - shutter/ISO regulation may be ignored",
                    Toast.LENGTH_LONG
                ).show()
            }

            buildExposureOptions(info)

            applyManualCamera2Settings()
            updateStatus()
        }

        lensBtn.text = "Lens: ${chosen.second}"
        resetMotionAnalyzer() // sensor resolution may change with the lens; drop one frame
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun applyManualCamera2Settings(diopters: Float = currentFocusDiopters) {
        val cam = camera ?: return
        val control = Camera2CameraControl.from(cam.cameraControl)
        val info = Camera2CameraInfo.from(cam.cameraInfo)

        val builder = CaptureRequestOptions.Builder()
            // Lock manual focus so window glass reflections never pull focus
            .setCaptureRequestOption(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_OFF
            )
            .setCaptureRequestOption(
                CaptureRequest.LENS_FOCUS_DISTANCE,
                diopters.coerceIn(0f, maxFocusDiopters)
            )

        // Lock target FPS range to [30, 30] (or [60, 60] if advertised) so the sensor
        // and ImageAnalysis pipeline maintain steady high-rate pacing instead of
        // dropping to 15 fps in dim conditions.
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
            isoValue.coerceIn(isoRange.lower, isoRange.upper)
        } else {
            isoValue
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

    // Exposure option lists are per lens: built from the sensor's reported
    // ranges at bind time, selections remapped to the nearest supported value.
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
            isoOptions.add(isoValue)
        } else {
            for (iso in canonicalIso) {
                if (isoRange.contains(iso)) isoOptions.add(iso)
            }
            if (isoOptions.isEmpty()) {
                isoOptions.add(isoValue.coerceIn(isoRange.lower, isoRange.upper))
            }
        }
        if (isoOptions.none { it == isoValue }) {
            isoValue = isoOptions.minByOrNull { abs(it - isoValue) } ?: isoValue
        }
        updateExposureButtons()
    }

    private fun updateExposureButtons() {
        shutterModeBtn.text = "Shutter: ${shutterLabel(shutterNs)}"
        isoBtn.text = "ISO: $isoValue"
    }

    // Prefer [60, 60] or [30, 30] when the lens advertises a locked range; otherwise
    // fall back to a range whose upper bound reaches >= 30 fps.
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
        if (ns <= 0L) "Auto" else "1/${(1_000_000_000.0 / ns).toLong()}s"

    private fun exposureHealthLabel(): String {
        if (meanLuma == 0 && clippedHighlightPercent == 0.0) return "EV:--"
        return when {
            clippedHighlightPercent >= 2.0 ->
                String.format(Locale.US, "EV:CLIP(%.1f%%)", clippedHighlightPercent)
            meanLuma < 35 -> "EV:DARK($meanLuma)"
            meanLuma > 215 -> "EV:BRIGHT($meanLuma)"
            else -> "EV:OK($meanLuma)"
        }
    }

    private inner class MotionAnalyzer : ImageAnalysis.Analyzer {
        private var prevLuma: ByteArray? = null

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

                // Track rolling analyzer FPS over ~1-second windows.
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

                // Subsample every 4th pixel for low CPU load and noise immunity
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
                }

                val previous = prevLuma
                prevLuma = currentLuma

                // 1. If we are currently collecting post-trigger frames, grab this frame immediately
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

                // 2. While ARMED (and not mid-burst), maintain the rolling ZSL ring buffer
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

                // ARM settle delay gate: the phone wobbles when the owner taps
                // ARM; ignore motion until it settles so the trigger cannot
                // launch a burst of empty photos.
                val settling = SystemClock.elapsedRealtime() - armTimestampMs < armDelayMs
                if (settling != settlingShown) {
                    settlingShown = settling
                    runOnUiThread { updateStatus() }
                }
                if (settling) return

                if (now - lastShotTimestamp.get() < cooldownMs) return

                // ROI is defined in upright display space; the buffer is in raw
                // sensor orientation, so map it through rotationDegrees first.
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
                // Gate the burst behind a bird classifier – only trigger if the
                // classifier indicates a bird is likely present.
                if (changedRatio >= minChangedPixelsRatio && BirdClassifier.classify(currentLuma) > 0f) {
                    lastShotTimestamp.set(now)
                    triggerZslBurst(now)
                }
            } finally {
                image.close()
            }
        }
    }

    // Upright (display-space) ROI -> raw ImageProxy buffer space, as fractions
    // [left, top, right, bottom]. rotationDegrees is the clockwise rotation that
    // makes the buffer upright, so a buffer point (x, y) appears upright at:
    //   0:   (x, y)       90:  (1 - y, x)
    //   180: (1 - x, 1 - y)   270: (y, 1 - x)
    // The cases below are the inverse of that, applied to the ROI's two corners.
    private fun roiInBufferSpace(rotationDegrees: Int): FloatArray {
        val l = roiLeft.coerceIn(0f, 1f)
        val t = roiTop.coerceIn(0f, 1f)
        val r = (roiLeft + roiWidth).coerceIn(l, 1f)
        val b = (roiTop + roiHeight).coerceIn(t, 1f)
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

    private fun updateRoiOverlay() {
        roiOverlay.setRoi(roiLeft, roiTop, roiWidth, roiHeight)
    }

    private fun triggerZslBurst(triggerTimeMs: Long) {
        if (!isCapturing.compareAndSet(false, true)) return

        activeBurstName = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
            .format(triggerTimeMs)
        activeBurstFrames.clear()

        // Snapshot all pre-trigger frames currently sitting in the ZSL ring buffer
        // (the final element in zslBuffer is the trigger frame itself).
        synchronized(zslBuffer) {
            activeBurstFrames.addAll(zslBuffer)
            zslBuffer.clear()
        }
        postFramesRemaining = postTriggerCount
        Log.d(
            TAG,
            "ZSL triggered: captured ${activeBurstFrames.size} pre/trigger frames, collecting $postTriggerCount post frames"
        )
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
            runOnUiThread { updateStatus() }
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

    // Provenance stamp: build + exposure + fixed focus + frame position.
    private fun exposureStamp(index: Int, total: Int, frame: String): String {
        val focus = String.format(Locale.US, "F%.2fD(fixed)", currentFocusDiopters)
        return "BirdCam v" + BuildConfig.VERSION_NAME +
                " Sh" + shutterLabel(shutterNs) +
                " ISO" + isoValue + " " + focus +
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

    private fun updateStatus() {
        val state = when {
            !isArmed.get() -> "DISARMED"
            SystemClock.elapsedRealtime() - armTimestampMs < armDelayMs -> "SETTLING"
            else -> "ARMED"
        }
        val approxMeters = if (currentFocusDiopters > 0.05f) {
            String.format(Locale.US, "%.2fm", 1f / currentFocusDiopters)
        } else {
            "Inf"
        }
        val hw = when (hardwareLevel) {
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY!!"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            else -> "LEVEL_3"
        }
        val roi = String.format(
            Locale.US,
            "%.0f%%x%.0f%%@%.0f,%.0f",
            roiWidth * 100f,
            roiHeight * 100f,
            roiLeft * 100f,
            roiTop * 100f
        )
        statusText.text = "v${BuildConfig.VERSION_NAME} | $state | $hw | Focus ${String.format(Locale.US, "%.2f", currentFocusDiopters)}D " +
                "(~$approxMeters) | Thr $motionThreshold | ROI $roi | " +
                "Sh ${shutterLabel(shutterNs)} ISO$isoValue ${exposureHealthLabel()} | " +
                "FPS ${String.format(Locale.US, "%.0f", measuredFps)} | Shots $shotCount | " +
                "Dly ${String.format(Locale.US, "%.1f", armDelayMs / 1000f)}s"
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        ioExecutor.shutdown()
    }

    private fun applyArmUiState(armed: Boolean) {
        if (armed) {
            controlPanel.visibility = View.GONE
            window.attributes = window.attributes.apply {
                screenBrightness = 0.01f
            }
        } else {
            controlPanel.visibility = View.VISIBLE
            window.attributes = window.attributes.apply {
                screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
        }
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences("birdcam_prefs", MODE_PRIVATE)
        currentFocusDiopters = prefs.getFloat("focusDiopters", currentFocusDiopters)
        motionThreshold = prefs.getInt("motionThreshold", motionThreshold)
        roiLeft = prefs.getFloat("roiLeft", 0f)
        roiTop = prefs.getFloat("roiTop", 0f)
        roiWidth = prefs.getFloat("roiWidth", 1f)
        roiHeight = prefs.getFloat("roiHeight", 1f)
        shutterNs = prefs.getLong("shutterNs", 1_000_000L)
        isoValue = prefs.getInt("isoValue", 800)
        armDelayMs = prefs.getLong("armDelayMs", 2000L)
        lensIndex = prefs.getInt("lensIndex", 0)

        focusSeekBar.progress = prefs.getInt("focusProgress", 0)
        thresholdSeekBar.progress = prefs.getInt("thresholdProgress", 22)
        roiXBar.progress = (roiLeft * 100).toInt()
        roiYBar.progress = (roiTop * 100).toInt()
        roiWBar.progress = (roiWidth * 100).toInt()
        roiHBar.progress = (roiHeight * 100).toInt()
        armDelayBar.progress = (armDelayMs / 500L).toInt()
    }

    private fun saveSettings() {
        val prefs = getSharedPreferences("birdcam_prefs", MODE_PRIVATE)
        prefs.edit().apply {
            putInt("focusProgress", focusSeekBar.progress)
            putFloat("focusDiopters", currentFocusDiopters)
            putInt("thresholdProgress", thresholdSeekBar.progress)
            putInt("motionThreshold", motionThreshold)
            putFloat("roiLeft", roiLeft)
            putFloat("roiTop", roiTop)
            putFloat("roiWidth", roiWidth)
            putFloat("roiHeight", roiHeight)
            putLong("shutterNs", shutterNs)
            putInt("isoValue", isoValue)
            putLong("armDelayMs", armDelayMs)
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
