package com.cinemarawcam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.pow

class Camera2Controller(
    context: Context,
    private val onAutoTelemetry: (iso: Int?, shutterDenom: Int?, kelvin: Int?) -> Unit = { _, _, _ -> }
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val bgThread = HandlerThread("Camera2Bg").apply { start() }
    private val bgHandler = Handler(bgThread.looper)
    private val sessionExecutor = Executors.newSingleThreadExecutor()

    val availableLenses: List<LensInfo> = discoverBackLenses()
    var activeLensIndex: Int = 0
        private set

    private var cameraDevice: CameraDevice? = null
    private var openedCameraId: String? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var activeCharacteristics: CameraCharacteristics? = null
    private var flatGamma22Curve: TonemapCurve? = null
    private var tapFocusRegions: Array<MeteringRectangle>? = null
    private var isTapFocused: Boolean = false

    @Volatile private var readAutoExposure: Boolean = false
    @Volatile private var readAutoWb: Boolean = false
    private var lastTelemetryReportMs: Long = 0L

    var currentVideoSize: Size = Size(3840, 2160)
        private set
    var sensorOrientation: Int = 90
        private set

    private val repeatingCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            processAutoTelemetry(result)
        }
    }

    private fun buildFlatGamma22Curve(chars: CameraCharacteristics?): TonemapCurve? {
        val modes = chars?.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: return null
        if (!modes.contains(CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)) return null
        val maxPts = (chars.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 64).coerceIn(16, 64)
        val pts = FloatArray(maxPts * 2)
        for (i in 0 until maxPts) {
            val x = i.toFloat() / (maxPts - 1).toFloat()
            val y = if (x <= 0f) 0f else x.toDouble().pow(1.0 / 2.2).toFloat().coerceIn(0f, 1f)
            pts[i * 2] = x
            pts[i * 2 + 1] = y
        }
        return TonemapCurve(pts, pts, pts)
    }

    private fun processAutoTelemetry(result: TotalCaptureResult) {
        val wantAe = readAutoExposure
        val wantAwb = readAutoWb
        if (!wantAe && !wantAwb) return

        val now = System.currentTimeMillis()
        if (now - lastTelemetryReportMs < 650L) return
        lastTelemetryReportMs = now

        var measuredIso: Int? = null
        var measuredShutter: Int? = null
        var measuredKelvin: Int? = null

        if (wantAe) {
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { rawIso ->
                measuredIso = rawIso.coerceIn(50, 6400)
            }
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { expNs ->
                if (expNs > 0L) {
                    measuredShutter = (1_000_000_000L / expNs).toInt().coerceIn(24, 2000)
                }
            }
        }
        if (wantAwb) {
            result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { gains ->
                measuredKelvin = rggbToKelvin(gains)
            }
        }

        if (measuredIso != null || measuredShutter != null || measuredKelvin != null) {
            onAutoTelemetry(measuredIso, measuredShutter, measuredKelvin)
        }
    }

    private fun discoverBackLenses(): List<LensInfo> {
        val candidates = mutableListOf<LensInfo>()
        try {
            for (id in cameraManager.cameraIdList) {
                val chars = cameraManager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing != CameraCharacteristics.LENS_FACING_BACK) continue
                val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4.8f
                val aperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 1.88f
                candidates.add(LensInfo(id, "1x", focal, aperture, "LYTIA 700C", 1.0f))
            }
        } catch (_: Exception) {}

        if (candidates.isEmpty()) {
            return listOf(LensInfo("0", "1x", 4.8f, 1.88f, "LYTIA 700C", 1.0f))
        }

        val sortedDesc = candidates.sortedByDescending { it.focalMm }
        val main = sortedDesc.first().copy(tag = "1x", sensorName = "LYTIA 700C", zoomRatio = 1.0f)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val mainChars = cameraManager.getCameraCharacteristics(main.cameraId)
                val zoomRange = mainChars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                if (zoomRange != null && zoomRange.lower <= 0.85f) {
                    val ultraRatio = zoomRange.lower.coerceAtLeast(0.5f)
                    val ultra = LensInfo(
                        cameraId = main.cameraId,
                        tag = "0.5x",
                        focalMm = main.focalMm * ultraRatio,
                        aperture = 2.2f,
                        sensorName = "ULTRAWIDE",
                        zoomRatio = ultraRatio
                    )
                    return listOf(main, ultra)
                }
            } catch (_: Exception) {}
        }

        val separateUltra = sortedDesc.lastOrNull {
            it.cameraId != main.cameraId && it.focalMm < main.focalMm * 0.78f
        }?.copy(tag = "0.5x", sensorName = "ULTRAWIDE", zoomRatio = 1.0f)
        if (separateUltra != null) {
            return listOf(main, separateUltra)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val mainChars = cameraManager.getCameraCharacteristics(main.cameraId)
                var bestPhys: LensInfo? = null
                for (physId in mainChars.physicalCameraIds) {
                    if (physId == main.cameraId) continue
                    val pChars = cameraManager.getCameraCharacteristics(physId)
                    val pFocal = pChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: continue
                    val pAp = pChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 2.2f
                    if (pFocal < main.focalMm * 0.78f) {
                        if (bestPhys == null || pFocal < bestPhys.focalMm) {
                            bestPhys = LensInfo(physId, "0.5x", pFocal, pAp, "ULTRAWIDE", 1.0f)
                        }
                    }
                }
                if (bestPhys != null) {
                    return listOf(main, bestPhys)
                }
            } catch (_: Exception) {}
        }

        for (probeId in listOf("2", "3", "4", "5")) {
            if (candidates.any { it.cameraId == probeId }) continue
            try {
                val pChars = cameraManager.getCameraCharacteristics(probeId)
                if (pChars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                val pFocal = pChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: continue
                val pAp = pChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 2.2f
                if (pFocal < main.focalMm * 0.78f) {
                    return listOf(main, LensInfo(probeId, "0.5x", pFocal, pAp, "ULTRAWIDE", 1.0f))
                }
            } catch (_: Exception) {}
        }

        return listOf(main)
    }

    fun activeLens(): LensInfo = availableLenses[activeLensIndex.coerceIn(0, availableLenses.lastIndex)]

    fun switchLens(
        state: CameraState,
        prepareSurface: (Size, Int, (Surface) -> Unit) -> Unit
    ): LensInfo {
        if (availableLenses.size > 1) {
            activeLensIndex = (activeLensIndex + 1) % availableLenses.size
            isTapFocused = false
            tapFocusRegions = null
            val next = activeLens()
            if (next.cameraId == openedCameraId && captureSession != null) {
                updateRepeatingRequest(state)
            } else {
                openCamera(state, prepareSurface)
            }
        }
        return activeLens()
    }

    @SuppressLint("MissingPermission")
    fun openCamera(
        state: CameraState,
        prepareSurface: (Size, Int, (Surface) -> Unit) -> Unit
    ) {
        closeCamera()
        val lens = activeLens()
        isTapFocused = false
        tapFocusRegions = null
        try {
            val chars = cameraManager.getCameraCharacteristics(lens.cameraId)
            activeCharacteristics = chars
            flatGamma22Curve = buildFlatGamma22Curve(chars)
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val chosenSize = chooseBestSize(chars, state.resFormat)
            currentVideoSize = chosenSize

            prepareSurface(chosenSize, sensorOrientation) { readySurface ->
                bgHandler.post {
                    try {
                        cameraManager.openCamera(lens.cameraId, object : CameraDevice.StateCallback() {
                            override fun onOpened(camera: CameraDevice) {
                                cameraDevice = camera
                                openedCameraId = lens.cameraId
                                createSession(camera, readySurface, state)
                            }

                            override fun onDisconnected(camera: CameraDevice) {
                                camera.close()
                                cameraDevice = null
                                openedCameraId = null
                            }

                            override fun onError(camera: CameraDevice, error: Int) {
                                camera.close()
                                cameraDevice = null
                                openedCameraId = null
                                if (activeLensIndex != 0) {
                                    activeLensIndex = 0
                                    openCamera(state, prepareSurface)
                                }
                            }
                        }, bgHandler)
                    } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {}
    }

    fun chooseBestSize(chars: CameraCharacteristics, format: ResFormat): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return Size(1920, 1080)
        val texSizes = map.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        if (texSizes.isEmpty()) return Size(1920, 1080)
        val recSizes = map.getOutputSizes(MediaRecorder::class.java)?.toSet().orEmpty()
        val common = if (recSizes.isNotEmpty()) texSizes.filter { it in recSizes } else emptyList()
        val pool = if (common.isNotEmpty()) common else texSizes

        return when (format) {
            ResFormat.UHD_4K -> {
                pool.firstOrNull { it.width == 3840 && it.height == 2160 }
                    ?: texSizes.firstOrNull { it.width == 3840 && it.height == 2160 }
                    ?: pool.filter { it.width <= 3840 && abs((it.width.toFloat() / it.height) - (16f / 9f)) < 0.02f }
                        .maxByOrNull { it.width * it.height }
                    ?: texSizes.filter { it.width <= 3840 && abs((it.width.toFloat() / it.height) - (16f / 9f)) < 0.02f }
                        .maxByOrNull { it.width * it.height }
                    ?: Size(1920, 1080)
            }
            ResFormat.FHD, ResFormat.EXPERIMENTAL -> {
                pool.firstOrNull { it.width == 1920 && it.height == 1080 }
                    ?: texSizes.firstOrNull { it.width == 1920 && it.height == 1080 }
                    ?: pool.filter { it.width <= 1920 && abs((it.width.toFloat() / it.height) - (16f / 9f)) < 0.02f }
                        .maxByOrNull { it.width * it.height }
                    ?: Size(1920, 1080)
            }
            ResFormat.OPEN_GATE -> {
                pool.filter {
                    it.width <= 3264 && it.height <= 2448 &&
                        abs((it.width.toFloat() / it.height) - (4f / 3f)) < 0.02f
                }.maxByOrNull { it.width * it.height }
                    ?: texSizes.filter {
                        it.width <= 3264 && it.height <= 2448 &&
                            abs((it.width.toFloat() / it.height) - (4f / 3f)) < 0.02f
                    }.maxByOrNull { it.width * it.height }
                    ?: texSizes.firstOrNull { abs((it.width.toFloat() / it.height) - (4f / 3f)) < 0.02f }
                    ?: Size(1920, 1440)
            }
        }
    }

    private fun createSession(camera: CameraDevice, surface: Surface, state: CameraState) {
        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(surface)
            }
            previewBuilder = builder
            applySettingsToBuilder(builder, state)

            val outputConfig = OutputConfiguration(surface)
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(outputConfig),
                sessionExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        updateRepeatingRequest(state)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {}
                }
            )
            camera.createCaptureSession(sessionConfig)
        } catch (_: Exception) {}
    }

    fun clearTapFocus(state: CameraState) {
        isTapFocused = false
        tapFocusRegions = null
        updateRepeatingRequest(state)
    }

    fun updateRepeatingRequest(state: CameraState) {
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        if (!state.autoFocus) {
            isTapFocused = false
            tapFocusRegions = null
        }
        applySettingsToBuilder(builder, state)
        try {
            val cb = if (state.autoExposure || state.autoWb || state.wbPreset == WbPreset.AWB) {
                repeatingCaptureCallback
            } else {
                null
            }
            session.setRepeatingRequest(builder.build(), cb, bgHandler)
        } catch (_: Exception) {}
    }

    fun triggerTapToFocus(
        normX: Float,
        normY: Float,
        displayRotationDeg: Int,
        state: CameraState,
        onFocusComplete: (Boolean) -> Unit
    ) {
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        val chars = activeCharacteristics ?: return
        val sensorRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return

        val desiredAngle = ((sensorOrientation - displayRotationDeg) % 360 + 360) % 360
        val u: Float
        val v: Float
        when (desiredAngle) {
            180 -> {
                u = 1f - normX.coerceIn(0f, 1f)
                v = 1f - normY.coerceIn(0f, 1f)
            }
            90 -> {
                u = normY.coerceIn(0f, 1f)
                v = 1f - normX.coerceIn(0f, 1f)
            }
            270 -> {
                u = 1f - normY.coerceIn(0f, 1f)
                v = normX.coerceIn(0f, 1f)
            }
            else -> {
                u = normX.coerceIn(0f, 1f)
                v = normY.coerceIn(0f, 1f)
            }
        }

        val sensorAspect = sensorRect.width().toFloat() / sensorRect.height().coerceAtLeast(1).toFloat()
        val streamAspect = currentVideoSize.width.toFloat() / currentVideoSize.height.coerceAtLeast(1).toFloat()
        val visibleRect = if (streamAspect > sensorAspect) {
            val visH = (sensorRect.width() / streamAspect).toInt().coerceIn(2, sensorRect.height())
            val top = sensorRect.top + (sensorRect.height() - visH) / 2
            Rect(sensorRect.left, top, sensorRect.right, top + visH)
        } else {
            val visW = (sensorRect.height() * streamAspect).toInt().coerceIn(2, sensorRect.width())
            val left = sensorRect.left + (sensorRect.width() - visW) / 2
            Rect(left, sensorRect.top, left + visW, sensorRect.bottom)
        }

        val cx = visibleRect.left + (u * visibleRect.width()).toInt()
        val cy = visibleRect.top + (v * visibleRect.height()).toInt()
        val half = (visibleRect.width() * 0.075f).toInt().coerceAtLeast(90)
        val focusRect = Rect(
            (cx - half).coerceAtLeast(sensorRect.left),
            (cy - half).coerceAtLeast(sensorRect.top),
            (cx + half).coerceAtMost(sensorRect.right),
            (cy + half).coerceAtMost(sensorRect.bottom)
        )

        val maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        val maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        val regions = if (maxAfRegions > 0) arrayOf(MeteringRectangle(focusRect, MeteringRectangle.METERING_WEIGHT_MAX - 1)) else null
        tapFocusRegions = regions
        isTapFocused = true

        bgHandler.post {
            try {
                applySettingsToBuilder(builder, state)
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                if (regions != null) {
                    builder.set(CaptureRequest.CONTROL_AF_REGIONS, regions)
                    if (state.autoExposure && maxAeRegions > 0) {
                        builder.set(CaptureRequest.CONTROL_AE_REGIONS, regions)
                    }
                }
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                session.capture(builder.build(), null, bgHandler)

                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                session.capture(builder.build(), null, bgHandler)

                var notified = false
                val startTime = System.currentTimeMillis()
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                session.setRepeatingRequest(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        s: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        processAutoTelemetry(result)
                        if (notified) return
                        val afState = result.get(CaptureResult.CONTROL_AF_STATE)
                        val elapsed = System.currentTimeMillis() - startTime
                        if (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                            afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED
                        ) {
                            notified = true
                            onFocusComplete(true)
                        } else if (afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED || elapsed > 950L) {
                            notified = true
                            onFocusComplete(false)
                        }
                    }
                }, bgHandler)
            } catch (_: Exception) {
                onFocusComplete(false)
            }
        }
    }

    private fun resolveFpsRange(chars: CameraCharacteristics?, targetFps: Int): Range<Int> {
        val ranges = chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return Range(targetFps, targetFps)
        val desired = targetFps.coerceAtMost(60)
        ranges.firstOrNull { it.lower == desired && it.upper == desired }?.let { return it }
        ranges.filter { it.upper == desired }.maxByOrNull { it.lower }?.let { return it }
        ranges.filter { desired in it.lower..it.upper }.minByOrNull { it.upper - it.lower }?.let { return it }
        return ranges.minByOrNull { abs(it.upper - desired) } ?: Range(desired, desired)
    }

    private fun applySettingsToBuilder(builder: CaptureRequest.Builder, s: CameraState) {
        val chars = activeCharacteristics
        val useAutoWb = s.autoWb || s.wbPreset == WbPreset.AWB
        readAutoExposure = s.autoExposure
        readAutoWb = useAutoWb

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val zRange = chars?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (zRange != null) {
                val targetZoom = activeLens().zoomRatio.coerceIn(zRange.lower, zRange.upper)
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, targetZoom)
            }
        }

        val curve = flatGamma22Curve
        if (s.colorProfile != ColorProfile.REC_709 && curve != null) {
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
            builder.set(CaptureRequest.TONEMAP_CURVE, curve)
        } else {
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY)
        }

        builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
        builder.set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_OFF)

        builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD)
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED)
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, resolveFpsRange(chars, s.fps))
        builder.set(CaptureRequest.CONTROL_AE_LOCK, s.aeAfLocked)

        if (s.autoExposure) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, 0)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            val isoRange = chars?.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val clampedIso = if (isoRange != null) s.iso.coerceIn(isoRange.lower, isoRange.upper) else s.iso
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, clampedIso)

            val denom = if (s.lock180) (s.fps * 2) else s.shutterDenom.coerceAtLeast(24)
            var expNs = 1_000_000_000L / denom.toLong()
            val expRange = chars?.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            if (expRange != null) {
                expNs = expNs.coerceIn(expRange.lower, expRange.upper)
            }
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)

            val maxFrameDur = chars?.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: 100_000_000L
            val targetFrameDur = (1_000_000_000L / s.fps.coerceAtLeast(1).toLong())
                .coerceIn(expNs, maxFrameDur.coerceAtLeast(expNs))
            builder.set(CaptureRequest.SENSOR_FRAME_DURATION, targetFrameDur)
        }

        if (useAutoWb) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AWB_LOCK, s.aeAfLocked)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_HIGH_QUALITY)
        } else {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            builder.set(CaptureRequest.CONTROL_AWB_LOCK, false)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, kelvinToRggb(s.kelvin, s.wbAB, s.wbGM))
        }

        if (s.autoFocus) {
            if (isTapFocused) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                tapFocusRegions?.let { builder.set(CaptureRequest.CONTROL_AF_REGIONS, it) }
            } else {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            }
        } else {
            val minFocusDist = chars?.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 10f
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            val diopters = (1f - s.focusNormalized.coerceIn(0f, 1f)) * minFocusDist
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, diopters)
        }

        builder.set(
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            if (s.stabMode.ois) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
            else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
        )
        builder.set(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            if (s.stabMode.eis) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        )
    }

    private fun kelvinToRggb(kelvin: Int, ab: Int, gm: Int): RggbChannelVector {
        val k = kelvin.coerceIn(2500, 9900)
        // Warm-calibrated neutral balance for LYTIA-700C matching Sony A7C II at 5600K
        val t = (k - 5600f) / 2600f
        var r = (1.92f + t * 0.56f + ab * 0.025f).coerceIn(1.05f, 3.4f)
        var g = (1.00f + (if (gm > 0) gm * 0.015f else 0f)).coerceIn(1.0f, 1.35f)
        var b = (1.78f - t * 0.54f - ab * 0.025f).coerceIn(1.05f, 3.4f)
        if (gm < 0) {
            val lift = (-gm) * 0.018f
            r = (r + lift).coerceAtMost(3.4f)
            b = (b + lift).coerceAtMost(3.4f)
        }
        val minCh = minOf(r, g, b).coerceAtLeast(0.01f)
        if (minCh < 1.0f) {
            val scale = 1.0f / minCh
            r *= scale
            g *= scale
            b *= scale
        }
        return RggbChannelVector(r, g, g, b)
    }

    private fun rggbToKelvin(gains: RggbChannelVector): Int {
        val g = ((gains.greenEven + gains.greenOdd) * 0.5f).coerceAtLeast(0.01f)
        val r = gains.red / g
        val b = gains.blue / g
        val normDiff = (r - b) / (r + b).coerceAtLeast(0.1f)
        val k = (5600f + (normDiff / 0.30f) * 2600f).toInt()
        return ((k + 50) / 100 * 100).coerceIn(2500, 9900)
    }

    fun closeCamera() {
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        openedCameraId = null
    }

    fun release() {
        closeCamera()
        bgThread.quitSafely()
        sessionExecutor.shutdown()
    }
}