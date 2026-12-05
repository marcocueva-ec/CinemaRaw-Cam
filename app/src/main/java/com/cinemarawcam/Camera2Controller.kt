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
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import java.util.concurrent.Executors
import kotlin.math.abs

class Camera2Controller(
    context: Context,
    private val onSizeSelected: (Size) -> Unit
) {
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
    private var targetSurface: Surface? = null
    private var activeCharacteristics: CameraCharacteristics? = null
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

        // Main wide is usually first / larger focal length; ultrawide has shorter focal length
        val sortedDesc = candidates.sortedByDescending { it.focalMm }
        val main = sortedDesc.first().copy(tag = "1x", sensorName = "LYTIA 700C")
        val ultra = sortedDesc.lastOrNull { it.cameraId != main.cameraId && it.focalMm < main.focalMm * 0.78f }
            ?.copy(tag = "0.5x", sensorName = "ULTRAWIDE")

        return if (ultra != null) listOf(main, ultra) else listOf(main)
    }

    fun activeLens(): LensInfo = availableLenses[activeLensIndex.coerceIn(0, availableLenses.lastIndex)]

    fun switchLens(surface: Surface, state: CameraState): LensInfo {
        if (availableLenses.size > 1) {
            activeLensIndex = (activeLensIndex + 1) % availableLenses.size
            openCamera(surface, state)
        }
        return activeLens()
    }

    @SuppressLint("MissingPermission")
    fun openCamera(surface: Surface, state: CameraState) {
        closeCamera()
        targetSurface = surface
        val lens = activeLens()
        try {
            val chars = cameraManager.getCameraCharacteristics(lens.cameraId)
            activeCharacteristics = chars
            currentVideoSize = chooseBestSize(chars, state.resFormat)
            onSizeSelected(currentVideoSize)

            cameraManager.openCamera(lens.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createSession(camera, surface, state)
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

    fun chooseBestSize(chars: CameraCharacteristics, format: ResFormat): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return Size(1920, 1080)
        val sizes = map.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        if (sizes.isEmpty()) return Size(1920, 1080)

        return when (format) {
            ResFormat.UHD_4K -> {
                sizes.firstOrNull { it.width == 3840 && it.height == 2160 }
                    ?: sizes.filter { it.width <= 3840 && abs((it.width.toFloat() / it.height) - 16f / 9f) < 0.05f }
                        .maxByOrNull { it.width * it.height }
                    ?: Size(1920, 1080)
            }
            ResFormat.FHD -> {
                sizes.firstOrNull { it.width == 1920 && it.height == 1080 }
                    ?: sizes.filter { it.width <= 1920 && abs((it.width.toFloat() / it.height) - 16f / 9f) < 0.05f }
                        .maxByOrNull { it.width * it.height }
                    ?: Size(1920, 1080)
            }
            ResFormat.OPEN_GATE -> {
                // Largest 4:3 sensor stream within Snapdragon 6 Gen 1 encoder envelope (max 3840 width)
                sizes.filter {
                    it.width <= 3264 && it.height <= 2448 &&
                        abs((it.width.toFloat() / it.height) - (4f / 3f)) < 0.05f
                }.maxByOrNull { it.width * it.height }
                    ?: sizes.firstOrNull { abs((it.width.toFloat() / it.height) - (4f / 3f)) < 0.05f }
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
        val sensorRect: Rect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return

        val cx = (normX.coerceIn(0f, 1f) * sensorRect.width()).toInt()
        val cy = (normY.coerceIn(0f, 1f) * sensorRect.height()).toInt()
        val half = (sensorRect.width() * 0.08f).toInt().coerceAtLeast(80)
        val focusRect = Rect(
            (cx - half).coerceAtLeast(0),
            (cy - half).coerceAtLeast(0),
            (cx + half).coerceAtMost(sensorRect.width()),
            (cy + half).coerceAtMost(sensorRect.height())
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

    private fun applySettingsToBuilder(builder: CaptureRequest.Builder, s: CameraState) {
        val chars = activeCharacteristics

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
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(s.fps, s.fps))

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
            // focusNormalized = 1.0 -> infinity (0 diopters), 0.0 -> closest focus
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
