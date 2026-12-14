package com.local.birdcam

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.view.Surface
import android.view.View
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
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

class MainActivity : AppCompatActivity() {
    private lateinit var previewView: PreviewView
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

    // FOCUS UNITS (the critical fix):
    //   LENS_INFO_MINIMUM_FOCUS_DISTANCE is in METERS (closest focusable distance)
    //   LENS_FOCUS_DISTANCE is in DIOPTERS (1/meters). Valid range ~ 0 .. 1/minFocusMeters.
    private var minFocusMeters = 0.15f
    private var maxFocusDiopters = 1f / 0.15f // ~6.67D fallback
    private var currentFocusDiopters = 2.2f   // ~45 cm, typical perch distance
    private var hardwareLevel = CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY

    // Focus bracketing burst: on trigger fire 1 + stops.size shots back to
    // back to MINIMIZE_LATENCY. Shot "a" uses the CURRENT calibrated focus
    // (seekbar) so the perched/arrival case is unchanged; shots b..d use the
    // fixed corridor stops below. Field finding 2026-12-14: sharpest frames
    // have the bird at 0.5-0.6 m (feeder distance) - the old 0.8/1.5/2.5 m
    // stops all sat beyond that sweet spot, so near-bird frames came out soft.
    // Stops now bracket 0.4-0.7 m around the zone; at f/1.8 depth of field is
    // only about +/-10-20% at these ranges, so close spacing is the point.
    // All frames are kept (TIT_<ts>_v<build>_a/b/c/d) - cull by hand or with
    // the offline scorer; no in-app auto-delete.
    private val focusBurstStopsMeters = listOf(0.4f, 0.55f, 0.7f)
    private var burstIndex = -1 // -1 = not in burst
    private var burstName = ""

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
    // supported option instead of a stale index. Exposure is session-level:
    // every frame of the focus-bracketing burst shares it; only
    // LENS_FOCUS_DISTANCE varies per frame.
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

    // Lens switching: every back-facing camera the device exposes (main, ultrawide, tele...)
    // Pair = cameraId to human label (focal length + camera id)
    private val backLenses = mutableListOf<Pair<String, String>>()
    private var lensIndex = 0

    private val isArmed = AtomicBoolean(false)
    private val isCapturing = AtomicBoolean(false)
    private val lastShotTimestamp = AtomicLong(0L)
    private val cooldownMs = 700L // Minimum interval between shots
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

        cameraExecutor = Executors.newSingleThreadExecutor()
        motionAnalyzer = MotionAnalyzer()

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
                motionAnalyzer.reset() // drop one frame so ROI edges don't cause a spike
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
            if (nextState) {
                // New arm session: zero the counter and start the settle gate.
                shotCount = 0
                armTimestampMs = SystemClock.elapsedRealtime()
                settlingShown = armDelayMs > 0L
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
            // Should not happen (we hold CAMERA permission and bound DEFAULT_BACK before),
            // but never leave the switcher with an empty list.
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

        // CAPTURE_MODE_MINIMIZE_LATENCY disables multi-frame HDR stacking
        // so fast-moving birds don't ghost or miss the frame
        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setJpegQuality(95)
            .build()
        imageCapture = capture

        val imageAnalyzer = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { it.setAnalyzer(cameraExecutor, motionAnalyzer) }

        try {
            provider.unbindAll()
            camera = provider.bindToLifecycle(this, selector, preview, capture, imageAnalyzer)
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

            // Exposure regulation is only honest if the HAL can actually honor
            // manual exposure time + sensitivity; warn when it cannot.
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
        motionAnalyzer.reset() // sensor resolution may change with the lens; drop one frame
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

        val isoRange: Range<Int>? = info.getCameraCharacteristic(
            CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE
        )
        val iso = if (isoRange != null) {
            isoValue.coerceIn(isoRange.lower, isoRange.upper)
        } else {
            isoValue
        }

        if (shutterNs > 0L) {
            // Manual: AE fully off, user-fixed shutter + user-fixed ISO.
            // Clamped to the sensor's reported ranges (OEM implementations
            // sometimes clamp narrower than they advertise).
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
            // "Auto": let the device run AE (auto ISO too); manual exposure
            // keys are dropped with the rebuild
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

    private fun shutterLabel(ns: Long): String =
        if (ns <= 0L) "Auto" else "1/${(1_000_000_000.0 / ns).toLong()}s"

    private inner class MotionAnalyzer : ImageAnalysis.Analyzer {
        private var prevLuma: ByteArray? = null

        fun reset() {
            prevLuma = null
        }

        override fun analyze(image: ImageProxy) {
            try {
                val yPlane = image.planes[0]
                val buffer = yPlane.buffer
                val rowStride = yPlane.rowStride
                val width = image.width
                val height = image.height

                // Subsample every 4th pixel for low CPU load and noise immunity
                val step = 4
                val sampledW = (width + step - 1) / step
                val sampledH = (height + step - 1) / step
                val totalSamples = sampledW * sampledH
                val currentLuma = ByteArray(totalSamples)

                var idx = 0
                var y = 0
                while (y < height) {
                    val rowOffset = y * rowStride
                    var x = 0
                    while (x < width) {
                        if (idx < totalSamples && rowOffset + x < buffer.limit()) {
                            currentLuma[idx++] = buffer.get(rowOffset + x)
                        }
                        x += step
                    }
                    y += step
                }

                val previous = prevLuma
                prevLuma = currentLuma

                if (previous == null || previous.size != currentLuma.size) return
                if (!isArmed.get() || isCapturing.get()) return

                // ARM settle delay gate: the phone wobbles when the owner taps
                // ARM; ignore motion until it settles so the trigger cannot
                // launch a burst of empty photos. The gate sits after the
                // prevLuma update above, so the first post-gate frame diffs
                // against a current baseline - no stale-frame spike when the
                // gate lapses.
                val settling = SystemClock.elapsedRealtime() - armTimestampMs < armDelayMs
                if (settling != settlingShown) {
                    settlingShown = settling
                    runOnUiThread { updateStatus() }
                }
                if (settling) return

                val now = System.currentTimeMillis()
                if (now - lastShotTimestamp.get() < cooldownMs) return

                // ROI in sampled-pixel coordinates, clamped to the sampled grid
                val rLeft = (roiLeft * sampledW).toInt().coerceIn(0, sampledW)
                val rTop = (roiTop * sampledH).toInt().coerceIn(0, sampledH)
                val rRight = ((roiLeft + roiWidth) * sampledW).toInt().coerceIn(rLeft, sampledW)
                val rBottom = ((roiTop + roiHeight) * sampledH).toInt().coerceIn(rTop, sampledH)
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
                if (changedRatio >= minChangedPixelsRatio) {
                    lastShotTimestamp.set(now)
                    takeBirdPhoto()
                }
            } finally {
                image.close()
            }
        }
    }

    private fun takeBirdPhoto() {
        val capture = imageCapture ?: return
        if (!isCapturing.compareAndSet(false, true)) return

        // Focus bracketing burst: shot "a" at the current calibrated focus,
        // then one shot per corridor stop. Focus is restored and the capture
        // guard released when the burst completes or fails.
        burstName = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
            .format(System.currentTimeMillis())
        burstIndex = 0
        captureBurstFrame(capture)
    }

    private fun captureBurstFrame(capture: ImageCapture) {
        if (burstIndex < 0) return // burst aborted
        val suffix = ('a'.code + burstIndex).toChar().toString()

        // Shot a keeps the calibrated focus; shots b..d switch to corridor
        // stops. LENS_FOCUS_DISTANCE is a per-frame request field, so no
        // session reconfiguration is needed between burst frames.
        val stopMeters = focusBurstStopsMeters.getOrNull(burstIndex - 1)
        if (stopMeters != null) {
            applyManualCamera2Settings(1f / stopMeters)
        }

        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME,
                "TIT_${burstName}_v${BuildConfig.VERSION_NAME}_$suffix")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/BirdCam")
        }

        val outputOptions = ImageCapture.OutputFileOptions.Builder(
            contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            contentValues
        ).build()

        // Capture-time orientation (baseline behavior, unchanged).
        capture.setTargetRotation(previewView.display?.rotation ?: Surface.ROTATION_0)

        Log.d(TAG, "Burst frame $suffix focus=${if (stopMeters != null) "1/${stopMeters}m" else "seekbar"}")

        capture.takePicture(
            outputOptions,
            cameraExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    shotCount++
                    stampPhoto(output.savedUri, exposureStamp(stopMeters, suffix))
                    if (burstIndex < focusBurstStopsMeters.size) {
                        burstIndex++
                        captureBurstFrame(capture)
                    } else {
                        finishBurst()
                    }
                }

                override fun onError(exc: ImageCaptureException) {
                    Log.w(TAG, "Burst frame $suffix failed: ${exc.message}")
                    finishBurst()
                }
            }
        )
    }

    // Provenance stamp: build + exposure + focus + frame letter, written to
    // EXIF ImageDescription after save (filename also carries the build tag).
    // Best-effort and fire-and-forget on its own thread - never fails the
    // capture and never delays the burst.
    private fun exposureStamp(stopMeters: Float?, frame: String): String {
        val focus = if (stopMeters != null) {
            String.format(Locale.US, "F%.2fD@%.2fm", 1f / stopMeters, stopMeters)
        } else {
            String.format(Locale.US, "F%.2fD(seekbar)", currentFocusDiopters)
        }
        return "BirdCam v" + BuildConfig.VERSION_NAME +
            " Sh" + shutterLabel(shutterNs) +
            " ISO" + isoValue + " " + focus + " frame " + frame
    }

    private fun stampPhoto(uri: Uri?, text: String) {
        if (uri == null) return
        Thread {
            try {
                contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                    ExifInterface(pfd.fileDescriptor).also { exif ->
                        exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, text)
                        exif.saveAttributes()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "EXIF stamp failed", e)
            }
        }.start()
    }

    private fun finishBurst() {
        // Restore the calibrated focus so the next trigger starts from the
        // seekbar value again.
        applyManualCamera2Settings()
        isCapturing.set(false)
        burstIndex = -1
        runOnUiThread { updateStatus() }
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
        statusText.text = "$state | $hw | Focus ${String.format(Locale.US, "%.2f", currentFocusDiopters)}D " +
            "(~$approxMeters) | Thr $motionThreshold | ROI $roi | " +
            "Sh ${shutterLabel(shutterNs)} ISO$isoValue | Shots $shotCount | " +
            "Dly ${String.format(Locale.US, "%.1f", armDelayMs / 1000f)}s"
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
    }

    companion object {
        private const val TAG = "BirdCam"
    }
}
