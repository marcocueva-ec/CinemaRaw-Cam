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
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

class Camera2Controller(context: Context) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val bgThread = HandlerThread("Camera2Bg").apply { start() }
    private val bgHandler = Handler(bgThread.looper)
    private val sessionExecutor = Executors.newSingleThreadExecutor()

    val availableLenses: List<LensInfo> = discoverBackLenses()
    var activeLensIndex: Int = 0
        private set

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var activeCharacteristics: CameraCharacteristics? = null
    private var activeCropRect: Rect? = null
    var currentVideoSize: Size = Size(3840, 2160)
        private set

    private fun discoverBackLenses(): List<LensInfo> {
        val candidates = mutableListOf<LensInfo>()
        try {
            for (id in cameraManager.cameraIdList) {
                val chars = cameraManager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing != CameraCharacteristics.LENS_FACING_BACK) continue
                val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                val apertures = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
                val focal = focals?.firstOrNull() ?: 4.8f
                val aperture = apertures?.firstOrNull() ?: 1.88f
                candidates.add(LensInfo(id, "1x", focal, aperture, "LYTIA 700C"))
            }
        } catch (_: Exception) {}

        if (candidates.isEmpty()) {
            return listOf(LensInfo("0", "1x", 4.8f, 1.88f, "LYTIA 700C"))
        }

        val sortedDesc = candidates.sortedByDescending { it.focalMm }
        val main = sortedDesc.first().copy(tag = "1x", sensorName = "LYTIA 700C")
        val ultra = sortedDesc.lastOrNull { it.cameraId != main.cameraId && it.focalMm < main.focalMm * 0.78f }
            ?.copy(tag = "0.5x", sensorName = "ULTRAWIDE")

        return if (ultra != null) listOf(main, ultra) else listOf(main)
    }

    fun activeLens(): LensInfo = availableLenses[activeLensIndex.coerceIn(0, availableLenses.lastIndex)]

    fun switchLens(
        state: CameraState,
        prepareSurface: (Size, (Surface) -> Unit) -> Unit
    ): LensInfo {
        if (availableLenses.size > 1) {
            activeLensIndex = (activeLensIndex + 1) % availableLenses.size
            openCamera(state, prepareSurface)
        }
        return activeLens()
    }

    @SuppressLint("MissingPermission")
    fun openCamera(
        state: CameraState,
        prepareSurface: (Size, (Surface) -> Unit) -> Unit
    ) {
        closeCamera()
        val lens = activeLens()
        try {
            val chars = cameraManager.getCameraCharacteristics(lens.cameraId)
            activeCharacteristics = chars
            val chosenSize = chooseBestSize(chars, state.resFormat)
            currentVideoSize = chosenSize
            activeCropRect = computeAspectCropRect(chars, chosenSize)

            // Guarantee SurfaceTexture buffer size matches chosenSize BEFORE opening Camera2 session
            prepareSurface(chosenSize) { readySurface ->
                bgHandler.post {
                    try {
                        cameraManager.openCamera(lens.cameraId, object : CameraDevice.StateCallback() {
                            override fun onOpened(camera: CameraDevice) {
                                cameraDevice = camera
                                createSession(camera, readySurface, state)
                            }

                            override fun onDisconnected(camera: CameraDevice) {
                                camera.close()
                                cameraDevice = null
                            }

                            override fun onError(camera: CameraDevice, error: Int) {
                                camera.close()
                                cameraDevice = null
                            }
                        }, bgHandler)
                    } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {}
    }

    private fun computeAspectCropRect(chars: CameraCharacteristics, targetSize: Size): Rect? {
        val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        val sensorW = active.width().coerceAtLeast(2)
        val sensorH = active.height().coerceAtLeast(2)
        val sensorAspect = sensorW.toFloat() / sensorH.toFloat()
        val targetAspect = targetSize.width.toFloat() / targetSize.height.toFloat()

        return if (targetAspect > sensorAspect) {
            val cropW = sensorW and 0x7FFFFFFE
            val cropH = ((cropW / targetAspect).roundToInt() and 0x7FFFFFFE).coerceIn(2, sensorH)
            val left = active.left + (sensorW - cropW) / 2
            val top = active.top + (sensorH - cropH) / 2
            Rect(left, top, left + cropW, top + cropH)
        } else {
            val cropH = sensorH and 0x7FFFFFFE
            val cropW = ((cropH * targetAspect).roundToInt() and 0x7FFFFFFE).coerceIn(2, sensorW)
            val left = active.left + (sensorW - cropW) / 2
            val top = active.top + (sensorH - cropH) / 2
            Rect(left, top, left + cropW, top + cropH)
        }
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
            ResFormat.FHD -> {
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

    fun updateRepeatingRequest(state: CameraState) {
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        applySettingsToBuilder(builder, state)
        try {
            session.setRepeatingRequest(builder.build(), null, bgHandler)
        } catch (_: Exception) {}
    }

    fun triggerTapToFocus(normX: Float, normY: Float, state: CameraState) {
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        val chars = activeCharacteristics ?: return
        val cropRect = activeCropRect
            ?: chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            ?: return

        val cx = cropRect.left + (normX.coerceIn(0f, 1f) * cropRect.width()).toInt()
        val cy = cropRect.top + (normY.coerceIn(0f, 1f) * cropRect.height()).toInt()
        val half = (cropRect.width() * 0.08f).toInt().coerceAtLeast(80)
        val focusRect = Rect(
            (cx - half).coerceAtLeast(cropRect.left),
            (cy - half).coerceAtLeast(cropRect.top),
            (cx + half).coerceAtMost(cropRect.right),
            (cy + half).coerceAtMost(cropRect.bottom)
        )
        val region = MeteringRectangle(focusRect, MeteringRectangle.METERING_WEIGHT_MAX - 1)
        try {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            session.capture(builder.build(), null, bgHandler)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            applySettingsToBuilder(builder, state)
            session.setRepeatingRequest(builder.build(), null, bgHandler)
        } catch (_: Exception) {}
    }

    private fun resolveFpsRange(chars: CameraCharacteristics?, targetFps: Int): Range<Int> {
        val ranges = chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return Range(targetFps, targetFps)
        ranges.firstOrNull { it.lower == targetFps && it.upper == targetFps }?.let { return it }
        ranges.filter { it.upper == targetFps }.maxByOrNull { it.lower }?.let { return it }
        ranges.filter { targetFps in it.lower..it.upper }.minByOrNull { it.upper - it.lower }?.let { return it }
        return ranges.minByOrNull { abs(it.upper - targetFps) } ?: Range(targetFps, targetFps)
    }

    private fun applySettingsToBuilder(builder: CaptureRequest.Builder, s: CameraState) {
        val chars = activeCharacteristics

        // Lock exact sensor crop aspect ratio to prevent 4:3 -> 16:9 squeeze on Qualcomm/Motorola HAL
        activeCropRect?.let {
            builder.set(CaptureRequest.SCALER_CROP_REGION, it)
        }

        // Disable artificial phone sharpening & plastic noise reduction
        builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
        builder.set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_OFF)

        // Manual ISO & Shutter + 180-degree shutter lock
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        builder.set(CaptureRequest.CONTROL_AE_LOCK, s.aeAfLocked)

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
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, resolveFpsRange(chars, s.fps))

        // Manual Kelvin White Balance (RggbChannelVector)
        builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
        builder.set(CaptureRequest.CONTROL_AWB_LOCK, s.wbLocked)
        builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
        builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, kelvinToRggb(s.kelvin))

        // Focus (Continuous Video AF vs Manual Focus Slider)
        if (s.autoFocus) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        } else {
            val minFocusDist = chars?.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 10f
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            val diopters = (1f - s.focusNormalized.coerceIn(0f, 1f)) * minFocusDist
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, diopters)
        }

        // OIS / EIS Stabilization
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

    private fun kelvinToRggb(kelvin: Int): RggbChannelVector {
        val k = kelvin.coerceIn(2800, 8000)
        val t = (k - 5600f) / 2400f
        val r = (1.85f + t * 0.55f).coerceIn(1.0f, 3.2f)
        val b = (1.85f - t * 0.55f).coerceIn(1.0f, 3.2f)
        return RggbChannelVector(r, 1.0f, 1.0f, b)
    }

    fun closeCamera() {
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
    }

    fun release() {
        closeCamera()
        bgThread.quitSafely()
        sessionExecutor.shutdown()
    }
}