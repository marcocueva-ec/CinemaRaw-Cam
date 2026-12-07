package com.cinemarawcam

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2

class MainActivity : AppCompatActivity(), SensorEventListener {

    private val state = CameraState()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val shutterSteps = listOf(24, 30, 48, 50, 60, 100, 120, 240, 500, 1000)
    private val soundFx = CinemaSoundFx()

    private lateinit var surfaceView: SurfaceView
    private lateinit var gridView: ReferenceGridView
    private lateinit var horizonView: HorizonLevelView
    private lateinit var focusReticleView: FocusReticleView
    private lateinit var histogramView: FujiHistogramView
    private lateinit var vuMeterView: HorizontalVuMeterView

    private lateinit var glRenderer: GlCinemaRenderer
    private lateinit var cameraController: Camera2Controller
    private lateinit var recorder: CinemaRecorder
    private lateinit var galleryDialog: GalleryDialog
    private lateinit var sensorManager: SensorManager

    @Volatile private var cachedDisplayRotationDeg = 90
    @Volatile private var isHistogramVisible = true
    private var isGlReady = false
    private var surfaceCallbackAdded = false
    private var lastViewportRect = Rect()
    private var isStartingRecording = false
    private var isRecording = false
    private var isHudHidden = false
    private var recStartMs = 0L
    private var clipCounter = 1
    private var stillCounter = 1
    private var activeVSliderKey: String? = null
    private var audioOptions: List<AudioInputOption> = emptyList()
    private var activeAudioId: String = "int"

    private lateinit var rootLayout: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var bottomDock: LinearLayout
    private lateinit var rightWrap: LinearLayout
    private lateinit var toolsLeftDock: LinearLayout
    private lateinit var vControlWrap: LinearLayout
    private lateinit var vSliderPanel: LinearLayout
    private lateinit var sonyWbPanel: LinearLayout
    private lateinit var audioPopover: LinearLayout
    private lateinit var minTopBar: LinearLayout
    private lateinit var minBottomBar: LinearLayout

    private lateinit var recBorderView: View
    private lateinit var btnResFps: TextView
    private lateinit var btnBitrate: TextView
    private lateinit var btnProfile: TextView
    private lateinit var btnLut709: TextView
    private lateinit var btnStorage: TextView
    private lateinit var btnHideHud: TextView
    private lateinit var txtStorageTemp: TextView
    private lateinit var txtTimecode: TextView
    private lateinit var txtDropFrames: TextView
    private lateinit var txtBattery: TextView
    private lateinit var txtRecLogBanner: TextView
    private lateinit var txtMinRecTc: TextView

    private lateinit var btnFc: TextView
    private lateinit var btnZeb: TextView
    private lateinit var btnPeak: TextView
    private lateinit var btnGrid: TextView
    private lateinit var btnLvl: TextView

    private lateinit var vSliderTitle: TextView
    private lateinit var vSliderBar: SeekBar
    private lateinit var vSliderVal: TextView
    private lateinit var txtWbAbGm: TextView

    private lateinit var btnOis: TextView
    private lateinit var btnTools: TextView
    private lateinit var btnLens: TextView
    private lateinit var txtIris: TextView
    private lateinit var btnIso: TextView
    private lateinit var btnShutter: TextView
    private lateinit var btnLock180: TextView
    private lateinit var btnWb: TextView
    private lateinit var btnTint: TextView
    private lateinit var btnAuto: TextView

    private lateinit var histEdgeBtn: TextView
    private lateinit var histDrawer: LinearLayout
    private lateinit var btnAudioSrc: TextView
    private lateinit var audioSourceListCol: LinearLayout
    private lateinit var btnAudioMute: TextView
    private lateinit var txtAudioGain: TextView

    private lateinit var btnAfMf: TextView
    private lateinit var btnRec: FrameLayout
    private lateinit var recInnerDot: View
    private lateinit var btnAeAf: TextView
    private lateinit var galleryBtnFrame: FrameLayout
    private lateinit var galleryThumbImg: ImageView
    private lateinit var galleryCountTv: TextView
    private lateinit var btnStill: TextView

    private lateinit var btnMinShutter: TextView
    private lateinit var btnMinIso: TextView
    private lateinit var btnMinLvl: TextView

    private val externalTreeLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val uri = result.data?.data
            if (uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                } catch (_: Exception) {}
                state.externalTreeUri = uri.toString()
                state.storageMode = StorageMode.EXTERNAL
                Toast.makeText(this, "External Memory listo (Sony XML + DCIM)", Toast.LENGTH_SHORT).show()
                syncAllLabels()
            }
        }
    }

    private val timecodeTick = object : Runnable {
        override fun run() {
            if (!isRecording) return
            val elapsed = System.currentTimeMillis() - recStartMs
            val totalSec = elapsed / 1000L
            val hh = totalSec / 3600L
            val mm = (totalSec % 3600L) / 60L
            val ss = totalSec % 60L
            val ff = ((elapsed % 1000L) * state.fps) / 1000L
            val formatted = String.format(Locale.US, "%02d:%02d:%02d:%02d", hh, mm, ss, ff)
            txtTimecode.text = formatted
            txtMinRecTc.text = "\u25CF REC  $formatted"
            mainHandler.postDelayed(this, 40)
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent == null) return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 80)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val pct = (level * 100) / scale
            val tempC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 340) / 10

            txtBattery.text = "BAT $pct%"
            txtBattery.setTextColor(
                when {
                    pct <= 20 -> Color.parseColor("#F87171")
                    pct <= 45 -> Color.parseColor("#22D3EE")
                    else -> Color.parseColor("#34D399")
                }
            )
            updateStorageAndTemp(tempC)

            if (pct <= 2 && isRecording) {
                stopRecordingSafely()
                Toast.makeText(this@MainActivity, "Bater\u00EDa cr\u00EDtica (2%): clip guardado", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun refreshDisplayRotation() {
        val rot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_90
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }
        cachedDisplayRotationDeg = when (rot) {
            Surface.ROTATION_0 -> 0
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 90
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()
        refreshDisplayRotation()

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        galleryDialog = GalleryDialog(this) { clips ->
            clipCounter = (clips.size + 1).coerceAtLeast(clipCounter)
            refreshGalleryButton(clips)
        }

        cameraController = Camera2Controller(this) { autoIso, autoShutter, autoKelvin ->
            runOnUiThread {
                var changed = false
                if (state.autoExposure) {
                    if (autoIso != null && state.iso != autoIso) { state.iso = autoIso; changed = true }
                    if (autoShutter != null && state.shutterDenom != autoShutter) { state.shutterDenom = autoShutter; changed = true }
                }
                if (state.autoWb && autoKelvin != null && state.kelvin != autoKelvin) {
                    state.kelvin = autoKelvin; changed = true
                }
                if (changed) syncManualBarLabels()
            }
        }

        glRenderer = GlCinemaRenderer(
            stateProvider = { state },
            displayRotationProvider = { cachedDisplayRotationDeg },
            histogramVisibleProvider = { isHistogramVisible && !isHudHidden },
            onHistogramReady = { bins -> histogramView.updateBins(bins) },
            onViewportChanged = { rect ->
                lastViewportRect = Rect(rect)
                gridView.setViewport(rect)
            }
        )

        recorder = CinemaRecorder(
            context = this,
            onVuLevel = { l, r -> vuMeterView.updateLevels(l, r) },
            onDroppedFrames = { df ->
                runOnUiThread {
                    if (df == 0) {
                        txtDropFrames.text = "0 DF"
                        txtDropFrames.setTextColor(Color.parseColor("#34D399"))
                    } else {
                        txtDropFrames.text = "! $df DF"
                        txtDropFrames.setTextColor(Color.parseColor("#F87171"))
                    }
                }
            },
            onBitDepthActual = { is10 ->
                runOnUiThread {
                    state.prefer10Bit = is10
                    syncTopBarLabels()
                }
            }
        )

        buildUi()
        setContentView(rootLayout)
        scanAudioDevices()
        syncAllLabels()

        if (hasAllPermissions()) {
            initCameraPipeline()
        } else {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
                101
            )
        }
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        refreshDisplayRotation()
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        if (hasAllPermissions()) {
            recorder.startAudioMonitor()
            galleryDialog.loadClips { clips ->
                clipCounter = (clips.size + 1).coerceAtLeast(clipCounter)
                refreshGalleryButton(clips)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        isStartingRecording = false
        if (isRecording) stopRecordingSafely()
        recorder.stopAudioMonitor()
        try { unregisterReceiver(batteryReceiver) } catch (_: Exception) {}
        sensorManager.unregisterListener(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        soundFx.release()
        cameraController.release()
        glRenderer.release()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101 && hasAllPermissions()) {
            initCameraPipeline()
            recorder.startAudioMonitor()
        } else {
            Toast.makeText(this, "Se requieren permisos de C\u00E1mara y Micr\u00F3fono", Toast.LENGTH_LONG).show()
        }
    }

    private fun hasAllPermissions(): Boolean {
        val cam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val aud = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        return cam && aud
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun openActiveCamera() {
        if (!isGlReady) return
        cameraController.openCamera(state) { chosenSize, sensorOrient, onSurfaceReady ->
            glRenderer.configureCameraSurface(chosenSize.width, chosenSize.height, sensorOrient) { readySurf ->
                onSurfaceReady(readySurf)
            }
        }
        syncLensLabels()
    }

    private fun initCameraPipeline() {
        if (surfaceCallbackAdded) return
        surfaceCallbackAdded = true

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                refreshDisplayRotation()
                glRenderer.initPreview(holder.surface, surfaceView.width, surfaceView.height) {
                    isGlReady = true
                    runOnUiThread { openActiveCamera() }
                }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                refreshDisplayRotation()
                glRenderer.updatePreviewSurface(holder.surface, width, height)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                isGlReady = false
                cameraController.closeCamera()
            }
        })

        if (surfaceView.holder.surface?.isValid == true && surfaceView.width > 0) {
            refreshDisplayRotation()
            glRenderer.initPreview(surfaceView.holder.surface, surfaceView.width, surfaceView.height) {
                isGlReady = true
                runOnUiThread { openActiveCamera() }
            }
        }
    }

    private fun closeAllFloatingPanels() {
        activeVSliderKey = null
        state.mfPeakingAssist = false
        vControlWrap.visibility = View.GONE
        sonyWbPanel.visibility = View.GONE
        toolsLeftDock.visibility = View.GONE
        audioPopover.visibility = View.GONE
        syncToolsLabels()
        syncManualBarLabels()
    }

    private fun setHudHidden(hidden: Boolean) {
        isHudHidden = hidden
        closeAllFloatingPanels()
        topBar.visibility = if (hidden) View.GONE else View.VISIBLE
        bottomDock.visibility = if (hidden) View.GONE else View.VISIBLE
        txtRecLogBanner.visibility = View.GONE

        // Keep btnRec in exact same spot on right rail!
        val sideVis = if (hidden) View.INVISIBLE else View.VISIBLE
        btnAfMf.visibility = sideVis
        btnAeAf.visibility = sideVis
        galleryBtnFrame.visibility = sideVis
        btnStill.visibility = sideVis

        minTopBar.visibility = if (hidden) View.VISIBLE else View.GONE
        minBottomBar.visibility = if (hidden) View.VISIBLE else View.GONE
        txtMinRecTc.visibility = if (hidden && isRecording) View.VISIBLE else View.GONE
        if (hidden) {
            minTopBar.bringToFront()
            minBottomBar.bringToFront()
        }
        syncAllLabels()
    }

    private fun toggleRecording() {
        if (isStartingRecording) return
        if (!isRecording) {
            isStartingRecording = true
            soundFx.playRecStart {
                runOnUiThread {
                    if (!isStartingRecording || isFinishing || isDestroyed || !isGlReady) {
                        isStartingRecording = false
                        return@runOnUiThread
                    }
                    isStartingRecording = false
                    beginActualRecording()
                }
            }
        } else {
            stopRecordingSafely()
        }
    }

    private fun beginActualRecording() {
        val fileName = ClipNaming.buildFileName(clipCounter, state.colorProfile, state.resFormat)
        val encSurface = recorder.startRecording(cameraController.currentVideoSize, state, cameraController.activeLens(), fileName)
        if (encSurface == null) {
            Toast.makeText(this, "No se pudo iniciar la grabaci\u00F3n", Toast.LENGTH_SHORT).show()
            return
        }
        isRecording = true
        recStartMs = System.currentTimeMillis()
        txtDropFrames.text = "0 DF"
        txtDropFrames.setTextColor(Color.parseColor("#34D399"))
        glRenderer.attachEncoderSurface(
            encSurface,
            cameraController.currentVideoSize.width,
            cameraController.currentVideoSize.height
        ) { tsNs ->
            recorder.onVideoFrameRendered(tsNs)
        }
        recBorderView.visibility = View.VISIBLE
        if (isHudHidden) txtMinRecTc.visibility = View.VISIBLE
        (recInnerDot.background as? GradientDrawable)?.cornerRadius = dp(7).toFloat()
        recInnerDot.layoutParams = FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER)
        mainHandler.post(timecodeTick)
    }

    private fun stopRecordingSafely() {
        if (!isRecording) return
        isRecording = false
        mainHandler.removeCallbacks(timecodeTick)
        glRenderer.detachEncoderSurface()
        recorder.stopRecording()
        soundFx.playRecStop()
        clipCounter++
        recBorderView.visibility = View.GONE
        txtMinRecTc.visibility = View.GONE
        (recInnerDot.background as? GradientDrawable)?.cornerRadius = dp(23).toFloat()
        recInnerDot.layoutParams = FrameLayout.LayoutParams(dp(46), dp(46), Gravity.CENTER)
        txtTimecode.text = "00:00:00:00"
        galleryDialog.loadClips { clips -> refreshGalleryButton(clips) }
    }

    private fun captureStillPng() {
        if (!isGlReady) return
        if (!isRecording) soundFx.playAnalogShutter()
        val fileName = ClipNaming.buildStillName(stillCounter++, state.colorProfile)
        glRenderer.requestStillCapture { bmp ->
            if (bmp == null) return@requestStillCapture
            recorder.saveStillPng(bmp, state, fileName) { ok ->
                runOnUiThread {
                    val dest = if (state.storageMode == StorageMode.EXTERNAL) "External Memory / DCIM" else "DCIM/CinemaRawCam"
                    Toast.makeText(this, if (ok) "Still PNG guardado ($dest)" else "Error al guardar Still", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type != Sensor.TYPE_ACCELEROMETER || !state.horizonLevel) return
        val ax = event.values[0]
        val ay = event.values[1]
        val deg = Math.toDegrees(atan2(ax.toDouble(), ay.toDouble())).toFloat() - 90f
        val normalized = when {
            deg < -180f -> deg + 360f
            deg > 180f -> deg - 360f
            else -> deg
        }
        horizonView.updateRoll(normalized)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun scanAudioDevices() {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val found = mutableListOf(
            AudioInputOption("int", "INT", "Interno (Est\u00E9reo)", "48 kHz \u00B7 256 kbps AAC", null)
        )
        for (dev in inputs) {
            when (dev.type) {
                AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> {
                    val label = dev.productName?.toString()?.takeIf { it.isNotBlank() } ?: "USB-C Mic"
                    found.add(AudioInputOption("usb_${dev.id}", "USB-C", label, "Audio USB", dev))
                }
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> {
                    val label = dev.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Bluetooth Mic"
                    found.add(AudioInputOption("bt_${dev.id}", "BT", label, "Micr\u00F3fono BT", dev))
                }
                AudioDeviceInfo.TYPE_WIRED_HEADSET -> {
                    found.add(AudioInputOption("jack_${dev.id}", "EXT", "Micr\u00F3fono TRRS", "Cable", dev))
                }
            }
        }
        audioOptions = found
        if (audioOptions.none { it.id == activeAudioId }) {
            activeAudioId = "int"
            recorder.preferredDevice = null
        }
        rebuildAudioListUi()
        syncAudioTagUi()
    }

    private fun rebuildAudioListUi() {
        if (!::audioSourceListCol.isInitialized) return
        audioSourceListCol.removeAllViews()
        for (opt in audioOptions) {
            val active = opt.id == activeAudioId
            val item = makeHudBtn("${opt.name}\n${opt.subtitle}", active) {
                activeAudioId = opt.id
                recorder.preferredDevice = opt.deviceInfo
                rebuildAudioListUi()
                syncAudioTagUi()
            }
            item.gravity = Gravity.START
            item.minimumHeight = dp(42)
            item.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(5) }
            audioSourceListCol.addView(item)
        }
    }

    private fun makeSpacer(weight: Float): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(0, 1, weight)
    }

    private fun is10BitAllowed(): Boolean = !(state.resFormat == ResFormat.EXPERIMENTAL && state.fps >= 120)
    private fun maxAllowedBitrate(): Int {
        if (state.resFormat == ResFormat.EXPERIMENTAL && state.fps >= 240) return if (state.storageMode == StorageMode.EXTERNAL) 100 else 80
        if (state.resFormat == ResFormat.EXPERIMENTAL && state.fps >= 120) return if (state.storageMode == StorageMode.EXTERNAL) 150 else 100
        return if (state.storageMode == StorageMode.EXTERNAL) 200 else 100
    }

    private fun enforceHardwareLimits() {
        if (!is10BitAllowed() && state.prefer10Bit) {
            state.prefer10Bit = false
            Toast.makeText(this, "${state.fps} fps usa 8-bit por l\u00EDmite del procesador", Toast.LENGTH_SHORT).show()
        }
        val maxB = maxAllowedBitrate()
        if (state.bitrateMbps > maxB) {
            state.bitrateMbps = maxB
        }
    }

    // ================= UI BUILDER (CYAN v2.0) =================
    private fun buildUi() {
        rootLayout = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        surfaceView = SurfaceView(this).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setOnTouchListener { v, ev ->
                if (ev.action == MotionEvent.ACTION_UP) {
                    val hadPanels = activeVSliderKey != null || toolsLeftDock.visibility == View.VISIBLE || audioPopover.visibility == View.VISIBLE
                    closeAllFloatingPanels()
                    if (!hadPanels && state.autoFocus && !state.aeAfLocked) {
                        val vp = lastViewportRect
                        val nx = if (!vp.isEmpty) ((ev.x - vp.left) / vp.width().toFloat()) else (ev.x / v.width.toFloat())
                        val ny = if (!vp.isEmpty) ((ev.y - vp.top) / vp.height().toFloat()) else (ev.y / v.height.toFloat())
                        if (nx in 0f..1f && ny in 0f..1f) {
                            focusReticleView.showAt(ev.x, ev.y)
                            cameraController.triggerTapToFocus(nx, ny, cachedDisplayRotationDeg, state) { locked ->
                                runOnUiThread { focusReticleView.markFocused(locked) }
                            }
                        }
                    }
                }
                true
            }
        }
        rootLayout.addView(surfaceView)

        gridView = ReferenceGridView(this)
        rootLayout.addView(gridView)

        horizonView = HorizonLevelView(this).apply { visibility = View.GONE }
        rootLayout.addView(horizonView)

        focusReticleView = FocusReticleView(this)
        rootLayout.addView(focusReticleView)

        recBorderView = View(this).apply {
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(dp(3), Color.parseColor("#DC2626"))
            }
        }
        rootLayout.addView(recBorderView)

        txtRecLogBanner = TextView(this).apply {
            visibility = View.GONE
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#67E8F9"))
            setPadding(dp(12), dp(4), dp(12), dp(4))
            background = makeHudDrawable("#4006B6D4", "#9922D3EE", 20)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = dp(52) }
        }
        rootLayout.addView(txtRecLogBanner)

        // 1. TOP BAR
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP
            ).apply { setMargins(dp(10), dp(8), dp(10), 0) }
        }

        val topLeft = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        btnResFps = makeTopHudBtn("4K \u00B7 24 \u25BE", false) { showResFpsMenu() }
        btnBitrate = makeTopHudBtn("10b \u00B7 100M \u25BE", false) { showBitrateMenu() }
        btnProfile = makeTopHudBtn("S-LOG3 \u25BE", true) { showProfileMenu() }
        btnLut709 = makeTopHudBtn("709", false) {
            if (state.colorProfile != ColorProfile.REC_709) {
                state.lut709 = !state.lut709
                syncTopBarLabels()
            }
        }
        listOf(btnResFps, btnBitrate, btnProfile, btnLut709).forEach {
            it.isSingleLine = true
            topLeft.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(4)
            })
        }

        val topRightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        val topRightRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        btnStorage = makeTopHudBtn("INT \u25BE", false) { showStorageMenu() }.apply { isSingleLine = true }

        val telemetryPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(7), dp(8), dp(7))
            minimumHeight = dp(38)
            background = makeHudDrawable("#C80A0C10", "#26FFFFFF", 8)
        }
        txtStorageTemp = TextView(this).apply {
            text = "128GB | 34\u00B0C | "
            textSize = 9.5f; isSingleLine = true; typeface = Typeface.MONOSPACE; setTextColor(Color.parseColor("#D4D4D8"))
        }
        txtTimecode = TextView(this).apply {
            text = "00:00:00:00"
            textSize = 10.5f; isSingleLine = true; typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD); setTextColor(Color.WHITE)
        }
        txtDropFrames = TextView(this).apply {
            text = "0 DF"
            textSize = 9.5f; isSingleLine = true; typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD); setTextColor(Color.parseColor("#34D399"))
            setPadding(dp(5), dp(2), dp(5), dp(2))
            background = makeHudDrawable("#2410B981", "#6610B981", 5)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(5) }
        }
        telemetryPill.addView(txtStorageTemp); telemetryPill.addView(txtTimecode); telemetryPill.addView(txtDropFrames)

        topRightRow.addView(btnStorage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(4) })
        topRightRow.addView(telemetryPill)

        val topRightSubRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(5) }
        }
        btnHideHud = TextView(this).apply {
            text = "HIDE HUD"
            textSize = 10f; isSingleLine = true; typeface = Typeface.MONOSPACE; setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER; minimumHeight = dp(30); setPadding(dp(10), dp(4), dp(10), dp(4))
            setActiveCyan(this, false)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(5) }
            setOnClickListener { setHudHidden(true) }
        }
        txtBattery = TextView(this).apply {
            text = "BAT 84%"
            textSize = 10f; isSingleLine = true; typeface = Typeface.MONOSPACE; setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER; minimumHeight = dp(30); setTextColor(Color.parseColor("#34D399"))
            setPadding(dp(9), dp(4), dp(9), dp(4))
            background = makeHudDrawable("#C80A0C10", "#26FFFFFF", 7)
        }
        topRightSubRow.addView(btnHideHud); topRightSubRow.addView(txtBattery)
        topRightCol.addView(topRightRow); topRightCol.addView(topRightSubRow)

        topBar.addView(topLeft); topBar.addView(topRightCol)
        rootLayout.addView(topBar)

        // 2. LEFT VERTICAL TOOLS BAR (HIDDEN BY DEFAULT, 46dp CLEARANCE FOR SELFIE CAMERA, NO ARROW)
        toolsLeftDock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            isClickable = true; isFocusable = true
            elevation = dp(24).toFloat(); translationZ = dp(24).toFloat()
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = makeHudDrawable("#EB0A0C10", "#4522D3EE", 12)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.CENTER_VERTICAL
            ).apply { leftMargin = dp(46) }
        }
        btnFc = makeToolBtn("FC") { state.falseColor = !state.falseColor; syncToolsLabels() }
        btnZeb = makeToolBtn("ZEB") { state.zebraMode = (state.zebraMode + 1) % 3; syncToolsLabels() }
        btnPeak = makeToolBtn("PEAK") { state.focusPeaking = !state.focusPeaking; syncToolsLabels() }
        btnGrid = makeToolBtn("GRID") {
            val all = GridMode.values()
            state.gridMode = all[(state.gridMode.ordinal + 1) % all.size]
            gridView.setGrid(state.gridMode)
            syncToolsLabels()
        }
        btnLvl = makeToolBtn("LVL") {
            state.horizonLevel = !state.horizonLevel
            horizonView.visibility = if (state.horizonLevel) View.VISIBLE else View.GONE
            syncToolsLabels()
        }
        listOf(btnFc, btnZeb, btnPeak, btnGrid, btnLvl).forEach { toolsLeftDock.addView(it) }
        rootLayout.addView(toolsLeftDock)

        // 3. BOTTOM DOCK
        bottomDock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM or Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM
            ).apply { setMargins(dp(10), 0, dp(10), dp(8)) }
        }

        val histSlot = FrameLayout(this)
        histEdgeBtn = TextView(this).apply {
            text = "HIST \u203A"
            textSize = 10.5f; typeface = Typeface.MONOSPACE; setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#22D3EE")); visibility = View.GONE; minimumHeight = dp(50)
            gravity = Gravity.CENTER; setPadding(dp(10), dp(8), dp(10), dp(8))
            background = makeHudDrawable("#CC0A0C10", "#33FFFFFF", 9)
            setOnClickListener { histEdgeBtn.visibility = View.GONE; histDrawer.visibility = View.VISIBLE; isHistogramVisible = true }
        }
        histDrawer = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        histogramView = FujiHistogramView(this).apply { layoutParams = LinearLayout.LayoutParams(dp(90), dp(50)) }
        val btnCollapseHist = TextView(this).apply {
            text = "\u2039"; textSize = 17f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            minimumWidth = dp(22); minimumHeight = dp(50); setPadding(dp(5), dp(8), dp(5), dp(8))
            background = makeHudDrawable("#40000000", "#22FFFFFF", 6)
            setOnClickListener { histDrawer.visibility = View.GONE; histEdgeBtn.visibility = View.VISIBLE; isHistogramVisible = false }
        }
        histDrawer.addView(histogramView); histDrawer.addView(btnCollapseHist)
        histSlot.addView(histDrawer); histSlot.addView(histEdgeBtn)

        val manualBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = makeHudDrawable("#CC0A0C10", "#26FFFFFF", 12)
        }

        btnOis = makeManualCell("OIS", "OFF", false) {
            val modes = StabMode.values()
            state.stabMode = modes[(state.stabMode.ordinal + 1) % modes.size]
            cameraController.updateRepeatingRequest(state)
            syncManualBarLabels()
        }
        btnTools = makeManualCell("TOOLS", "OFF", false) {
            val opening = toolsLeftDock.visibility != View.VISIBLE
            closeAllFloatingPanels()
            if (opening) {
                toolsLeftDock.visibility = View.VISIBLE
                toolsLeftDock.bringToFront()
            }
            syncToolsLabels()
        }
        btnLens = makeManualCell("LENS", "1x", true) {
            if (isRecording || isStartingRecording || !isGlReady) return@makeManualCell
            if (cameraController.availableLenses.size <= 1) {
                Toast.makeText(this@MainActivity, "Solo 1 lente trasero disponible", Toast.LENGTH_SHORT).show()
                return@makeManualCell
            }
            cameraController.switchLens(state) { chosenSize, sensorOrient, onSurfaceReady ->
                glRenderer.configureCameraSurface(chosenSize.width, chosenSize.height, sensorOrient) { readySurf -> onSurfaceReady(readySurf) }
            }
            syncLensLabels()
        }
        txtIris = makeManualCell("IRIS", "f/1.88", false) {}
        btnIso = makeManualCell("ISO", "400", false) { openVerticalSlider("ISO") }
        btnShutter = makeManualCell("SHUTTER", "1/48s", false) { openVerticalSlider("SHUTTER") }
        btnLock180 = makeManualPill("180\u00B0", true) {
            state.autoExposure = false
            state.lock180 = !state.lock180
            if (state.lock180) state.shutterDenom = state.fps * 2
            cameraController.updateRepeatingRequest(state)
            syncManualBarLabels()
        }
        btnWb = makeManualCell("WB", "5600K", false) { openVerticalSlider("WB") }
        btnTint = makeManualCell("TINT", "0", false) { openVerticalSlider("TINT") }
        btnAuto = makeManualPill("AUTO", false) {
            val en = !(state.autoExposure && state.autoWb)
            state.autoExposure = en
            state.autoWb = en
            if (en) { state.lock180 = false; closeAllFloatingPanels() }
            cameraController.updateRepeatingRequest(state)
            syncManualBarLabels()
        }

        val manualControls = listOf(btnOis, btnTools, btnLens, txtIris, btnIso, btnShutter, btnLock180, btnWb, btnTint, btnAuto)
        manualControls.forEachIndexed { idx, v ->
            manualBar.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (idx < manualControls.lastIndex) rightMargin = dp(2)
            })
        }

        val audioBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), dp(4), dp(5), dp(4))
            background = makeHudDrawable("#CC0A0C10", "#26FFFFFF", 11)
        }
        vuMeterView = HorizontalVuMeterView(this).apply { layoutParams = LinearLayout.LayoutParams(dp(68), dp(44)) }
        btnAudioSrc = makeHudBtn("INT \u25B4", true) {
            val opening = audioPopover.visibility != View.VISIBLE
            closeAllFloatingPanels()
            if (opening) {
                scanAudioDevices()
                audioPopover.visibility = View.VISIBLE
                audioPopover.bringToFront()
            }
        }.apply { minimumHeight = dp(44); minimumWidth = dp(58) }
        audioBar.addView(vuMeterView); audioBar.addView(btnAudioSrc)

        bottomDock.addView(histSlot); bottomDock.addView(makeSpacer(1f))
        bottomDock.addView(manualBar); bottomDock.addView(makeSpacer(1f))
        bottomDock.addView(audioBar)
        rootLayout.addView(bottomDock)

        // 4. RIGHT RAIL + VERTICAL SLIDERS & SONY WB PANEL (LEFT OF REC)
        rightWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = dp(20).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL
            ).apply { rightMargin = dp(10) }
        }

        vControlWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            isClickable = true; isFocusable = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(8)
            }
        }

        // Sony C.Temp./Filter Panel
        sonyWbPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = makeHudDrawable("#F2090B10", "#5522D3EE", 12)
            layoutParams = LinearLayout.LayoutParams(dp(206), ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) }
        }
        sonyWbPanel.addView(TextView(this).apply {
            text = "C.Temp./Filter"
            textSize = 10f; typeface = Typeface.MONOSPACE; setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#67E8F9"))
            setPadding(0, 0, 0, dp(6))
        })
        val presetRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val presetRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(4), 0, dp(6)) }
        WbPreset.values().forEachIndexed { idx, preset ->
            val pBtn = TextView(this).apply {
                text = preset.label; textSize = 8.5f; typeface = Typeface.MONOSPACE; setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER; minimumHeight = dp(28); setPadding(dp(5), dp(4), dp(5), dp(4))
                setActiveCyan(this, state.wbPreset == preset)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(3) }
                setOnClickListener {
                    state.wbPreset = preset
                    if (preset == WbPreset.AWB) {
                        state.autoWb = true
                    } else {
                        state.autoWb = false
                        state.kelvin = preset.kelvin
                        state.wbAB = preset.ab
                        state.wbGM = preset.gm
                    }
                    cameraController.updateRepeatingRequest(state)
                    syncVerticalSliderUi()
                    syncManualBarLabels()
                }
            }
            if (idx < 4) presetRow1.addView(pBtn) else presetRow2.addView(pBtn)
        }
        sonyWbPanel.addView(presetRow1); sonyWbPanel.addView(presetRow2)

        txtWbAbGm = TextView(this).apply {
            text = "A-B: 0   |   G-M: 0"
            textSize = 10f; typeface = Typeface.MONOSPACE; setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE); gravity = Gravity.CENTER; setPadding(0, dp(2), 0, dp(6))
        }
        sonyWbPanel.addView(txtWbAbGm)

        val shiftRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        shiftRow.addView(makeSmallWbBtn("B") { state.autoWb = false; state.wbAB = (state.wbAB - 1).coerceIn(-7, 7); syncVerticalSliderUi(); syncManualBarLabels() })
        shiftRow.addView(makeSmallWbBtn("A") { state.autoWb = false; state.wbAB = (state.wbAB + 1).coerceIn(-7, 7); syncVerticalSliderUi(); syncManualBarLabels() })
        shiftRow.addView(makeSmallWbBtn("M") { state.autoWb = false; state.wbGM = (state.wbGM - 1).coerceIn(-7, 7); syncVerticalSliderUi(); syncManualBarLabels() })
        shiftRow.addView(makeSmallWbBtn("G") { state.autoWb = false; state.wbGM = (state.wbGM + 1).coerceIn(-7, 7); syncVerticalSliderUi(); syncManualBarLabels() })
        shiftRow.addView(makeSmallWbBtn("RST") { state.wbAB = 0; state.wbGM = 0; syncVerticalSliderUi(); syncManualBarLabels() })
        sonyWbPanel.addView(shiftRow)

        // Vertical Slider Panel (No Close Button)
        vSliderPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(7), dp(8), dp(7), dp(8))
            background = makeHudDrawable("#F2090B10", "#5522D3EE", 12)
        }
        vSliderTitle = TextView(this).apply {
            text = "ISO"; textSize = 10f; typeface = Typeface.MONOSPACE; setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#67E8F9"))
        }
        vSliderBar = SeekBar(this).apply {
            max = 100; progress = 50; rotation = -90f
            layoutParams = LinearLayout.LayoutParams(dp(122), dp(34)).apply { topMargin = dp(44); bottomMargin = dp(44) }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    when (activeVSliderKey) {
                        "ISO" -> { state.autoExposure = false; state.iso = 100 + progress * 50 }
                        "SHUTTER" -> { state.autoExposure = false; state.lock180 = false; state.shutterDenom = shutterSteps[progress.coerceIn(0, shutterSteps.lastIndex)] }
                        "WB" -> { state.autoWb = false; state.wbPreset = WbPreset.C_TEMP; state.kelvin = 2500 + progress * 100 }
                        "TINT" -> { state.autoWb = false; state.wbGM = progress - 7 }
                        "MF" -> { state.focusNormalized = progress / 100f }
                    }
                    cameraController.updateRepeatingRequest(state)
                    syncVerticalSliderUi()
                    syncManualBarLabels()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    if (activeVSliderKey == "MF") state.mfPeakingAssist = true
                }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    state.mfPeakingAssist = false
                }
            })
        }
        vSliderVal = TextView(this).apply {
            text = "400"; textSize = 10f; typeface = Typeface.MONOSPACE; setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        vSliderPanel.addView(vSliderTitle); vSliderPanel.addView(vSliderBar); vSliderPanel.addView(vSliderVal)
        vControlWrap.addView(sonyWbPanel); vControlWrap.addView(vSliderPanel)

        val rightRail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        btnAfMf = makeRightRailBtn("AF") {
            state.autoFocus = !state.autoFocus
            if (!state.autoFocus) {
                openVerticalSlider("MF")
            } else {
                if (activeVSliderKey == "MF") closeAllFloatingPanels()
                cameraController.clearTapFocus(state)
            }
            syncRightRailLabels()
        }

        btnRec = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64)).apply { topMargin = dp(5); bottomMargin = dp(5) }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#80000000"))
                cornerRadius = dp(32).toFloat()
                setStroke(dp(2), Color.parseColor("#E4E4E7"))
            }
            setOnClickListener { toggleRecording() }
        }
        recInnerDot = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(46), dp(46), Gravity.CENTER)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#DC2626"))
                cornerRadius = dp(23).toFloat()
            }
        }
        btnRec.addView(recInnerDot)

        btnAeAf = makeRightRailBtn("AE/AF") {
            state.aeAfLocked = !state.aeAfLocked
            cameraController.updateRepeatingRequest(state)
            syncRightRailLabels()
        }

        galleryBtnFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(50), dp(46)).apply { topMargin = dp(5) }
            background = makeHudDrawable("#CC18181B", "#40FFFFFF", 10)
            clipToOutline = true
            setOnClickListener { closeAllFloatingPanels(); galleryDialog.show() }
        }
        galleryThumbImg = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        galleryCountTv = TextView(this).apply {
            text = "0"; textSize = 9f; typeface = Typeface.MONOSPACE; setTextColor(Color.parseColor("#67E8F9"))
            setBackgroundColor(Color.parseColor("#B0000000")); setPadding(dp(4), dp(1), dp(4), dp(1))
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END)
        }
        galleryBtnFrame.addView(galleryThumbImg); galleryBtnFrame.addView(galleryCountTv)

        btnStill = TextView(this).apply {
            text = "STILL"; textSize = 10f; typeface = Typeface.MONOSPACE; setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER; minimumWidth = dp(50); minimumHeight = dp(34)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setActiveCyan(this, false)
            layoutParams = LinearLayout.LayoutParams(dp(50), dp(34)).apply { topMargin = dp(5) }
            setOnClickListener { captureStillPng() }
        }

        rightRail.addView(btnAfMf); rightRail.addView(btnRec); rightRail.addView(btnAeAf)
        rightRail.addView(galleryBtnFrame); rightRail.addView(btnStill)
        rightWrap.addView(vControlWrap); rightWrap.addView(rightRail)
        rootLayout.addView(rightWrap)

        // 5. FLOATING AUDIO POPOVER (ALWAYS ON TOP, - / + 1 dB GAIN)
        audioPopover = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            isClickable = true; isFocusable = true
            elevation = dp(30).toFloat(); translationZ = dp(30).toFloat()
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = makeHudDrawable("#F7090B10", "#6622D3EE", 13)
            layoutParams = FrameLayout.LayoutParams(dp(265), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                rightMargin = dp(10); bottomMargin = dp(68)
            }
        }
        val audioHeader = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        audioHeader.addView(TextView(this).apply {
            text = "FUENTES DE AUDIO"; textSize = 10f; typeface = Typeface.MONOSPACE; setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#D4D4D8")); layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        audioHeader.addView(makeHudBtn("\u21BB Escanear", false) { scanAudioDevices() })
        audioPopover.addView(audioHeader)

        audioSourceListCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, dp(8)) }
        audioPopover.addView(audioSourceListCol)

        val audioCtrlRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        btnAudioMute = makeHudBtn("MUTE", false) {
            state.audioMuted = !state.audioMuted; recorder.audioMuted = state.audioMuted; syncAudioTagUi()
        }
        val btnGainDown = makeHudBtn("\u2212", false) {
            state.audioGainDb = (state.audioGainDb - 1).coerceIn(-12, 12); recorder.audioGainDb = state.audioGainDb; syncAudioTagUi()
        }.apply { minimumWidth = dp(42) }
        txtAudioGain = TextView(this).apply {
            text = "0 dB"; textSize = 11f; typeface = Typeface.MONOSPACE; setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#67E8F9")); gravity = Gravity.CENTER; minWidth = dp(52)
        }
        val btnGainUp = makeHudBtn("+", false) {
            state.audioGainDb = (state.audioGainDb + 1).coerceIn(-12, 12); recorder.audioGainDb = state.audioGainDb; syncAudioTagUi()
        }.apply { minimumWidth = dp(42) }

        audioCtrlRow.addView(btnAudioMute)
        audioCtrlRow.addView(makeSpacer(1f))
        audioCtrlRow.addView(btnGainDown)
        audioCtrlRow.addView(txtAudioGain)
        audioCtrlRow.addView(btnGainUp)
        audioPopover.addView(audioCtrlRow)
        rootLayout.addView(audioPopover)

        // 6. HIDE HUD MINIMAL OVERLAYS
        minTopBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            elevation = dp(26).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END
            ).apply { topMargin = dp(10); rightMargin = dp(12) }
        }
        txtMinRecTc = TextView(this).apply {
            text = "\u25CF REC  00:00:00:00"; visibility = View.GONE; textSize = 11f
            typeface = Typeface.MONOSPACE; setTypeface(typeface, Typeface.BOLD); setTextColor(Color.parseColor("#FCA5A5"))
            setPadding(dp(10), dp(7), dp(10), dp(7)); background = makeHudDrawable("#A87F1D1D", "#99EF4444", 9)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) }
        }
        val btnShowHud = makeHudBtn("SHOW HUD", true) { setHudHidden(false) }
        minTopBar.addView(txtMinRecTc); minTopBar.addView(btnShowHud)
        rootLayout.addView(minTopBar)

        minBottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            elevation = dp(26).toFloat()
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = makeHudDrawable("#D40A0C10", "#33FFFFFF", 12)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(10) }
        }
        btnMinShutter = makeManualCell("SHUTTER", "1/48s", false) { openVerticalSlider("SHUTTER") }
        btnMinIso = makeManualCell("ISO", "400", false) { openVerticalSlider("ISO") }
        btnMinLvl = makeManualPill("LVL", false) {
            state.horizonLevel = !state.horizonLevel
            horizonView.visibility = if (state.horizonLevel) View.VISIBLE else View.GONE
            syncToolsLabels()
        }
        minBottomBar.addView(btnMinShutter, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(4) })
        minBottomBar.addView(btnMinIso, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(4) })
        minBottomBar.addView(btnMinLvl)
        rootLayout.addView(minBottomBar)
    }

    // ================= POPUP MENUS =================
    private fun showResFpsMenu() {
        if (isRecording || isStartingRecording) return
        closeAllFloatingPanels()
        val menu = PopupMenu(this, btnResFps)
        var itemId = 0
        val pairs = mutableListOf<Pair<ResFormat, Int>>()
        for (fmt in ResFormat.values()) {
            for (fps in fmt.fpsOptions) {
                val mark = if (state.resFormat == fmt && state.fps == fps) "\u25CF " else "   "
                val extra = if (fmt == ResFormat.EXPERIMENTAL) " (FHD)" else ""
                menu.menu.add(0, itemId++, 0, "$mark${fmt.shortLabel} \u00B7 ${fps} fps$extra")
                pairs.add(fmt to fps)
            }
        }
        menu.setOnMenuItemClickListener { item ->
            val (fmt, fps) = pairs[item.itemId]
            val fmtChanged = state.resFormat != fmt
            state.resFormat = fmt
            state.fps = fps
            if (state.lock180 && !state.autoExposure) state.shutterDenom = fps * 2
            enforceHardwareLimits()
            if (fmtChanged && isGlReady) openActiveCamera() else cameraController.updateRepeatingRequest(state)
            syncAllLabels()
            true
        }
        menu.show()
    }

    private fun showBitrateMenu() {
        if (isRecording || isStartingRecording) return
        closeAllFloatingPanels()
        val menu = PopupMenu(this, btnBitrate)
        val allow10 = is10BitAllowed()
        val maxB = maxAllowedBitrate()
        val options = mutableListOf<Triple<String, Boolean, Int>>()
        if (allow10) {
            listOf(50, 80, 100, 150, 200).filter { it <= maxB }.forEach {
                options.add(Triple("10-BIT \u00B7 ${it}M", true, it))
            }
        }
        listOf(50, 80, 100, 150, 200).filter { it <= maxB }.forEach {
            options.add(Triple("8-BIT \u00B7 ${it}M", false, it))
        }
        options.forEachIndexed { idx, (label, is10, mbps) ->
            val mark = if (state.prefer10Bit == is10 && state.bitrateMbps == mbps) "\u25CF " else "   "
            menu.menu.add(0, idx, 0, "$mark$label")
        }
        menu.setOnMenuItemClickListener { item ->
            val (_, is10, mbps) = options[item.itemId]
            state.prefer10Bit = is10
            state.bitrateMbps = mbps
            syncTopBarLabels()
            true
        }
        menu.show()
    }

    private fun showProfileMenu() {
        closeAllFloatingPanels()
        val menu = PopupMenu(this, btnProfile)
        val profiles = ColorProfile.values()
        profiles.forEachIndexed { idx, p ->
            val mark = if (state.colorProfile == p) "\u25CF " else "   "
            menu.menu.add(0, idx, 0, "$mark${p.label} (${p.subtitle})")
        }
        menu.setOnMenuItemClickListener { item ->
            state.colorProfile = profiles[item.itemId]
            if (state.colorProfile == ColorProfile.REC_709) state.lut709 = false
            cameraController.updateRepeatingRequest(state)
            syncTopBarLabels()
            true
        }
        menu.show()
    }

    private fun showStorageMenu() {
        if (isRecording || isStartingRecording) return
        closeAllFloatingPanels()
        val menu = PopupMenu(this, btnStorage)
        val intMark = if (state.storageMode == StorageMode.INTERNAL) "\u25CF " else "   "
        val extMark = if (state.storageMode == StorageMode.EXTERNAL) "\u25CF " else "   "
        menu.menu.add(0, 0, 0, "${intMark}Memoria Interna (M\u00E1x 100M)")
        menu.menu.add(0, 1, 0, "${extMark}External Memory (Sony XML + DCIM)")
        menu.setOnMenuItemClickListener { item ->
            if (item.itemId == 0) {
                state.storageMode = StorageMode.INTERNAL
                enforceHardwareLimits()
                syncAllLabels()
            } else {
                if (state.externalTreeUri != null) {
                    state.storageMode = StorageMode.EXTERNAL
                    syncAllLabels()
                } else {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                    }
                    externalTreeLauncher.launch(intent)
                }
            }
            true
        }
        menu.show()
    }

    private fun openVerticalSlider(key: String) {
        val togglingOff = (activeVSliderKey == key)
        closeAllFloatingPanels()
        if (togglingOff) return
        activeVSliderKey = key
        vControlWrap.visibility = View.VISIBLE
        sonyWbPanel.visibility = if (key == "WB") View.VISIBLE else View.GONE
        syncVerticalSliderUi()
        rightWrap.bringToFront()
        syncManualBarLabels()
    }

    private fun syncVerticalSliderUi() {
        when (activeVSliderKey) {
            "ISO" -> {
                vSliderTitle.text = "ISO"
                vSliderBar.max = 62
                vSliderBar.progress = ((state.iso - 100) / 50).coerceIn(0, 62)
                vSliderVal.text = "${state.iso}"
            }
            "SHUTTER" -> {
                vSliderTitle.text = "SHUTTER"
                vSliderBar.max = shutterSteps.lastIndex
                vSliderBar.progress = shutterSteps.indices.minByOrNull { abs(shutterSteps[it] - state.shutterDenom) } ?: 0
                vSliderVal.text = "1/${state.shutterDenom}"
            }
            "WB" -> {
                vSliderTitle.text = "KELVIN"
                vSliderBar.max = 74
                vSliderBar.progress = ((state.kelvin - 2500) / 100).coerceIn(0, 74)
                vSliderVal.text = "${state.kelvin}K"
                val abTxt = if (state.wbAB == 0) "0" else if (state.wbAB > 0) "A${state.wbAB}" else "B${abs(state.wbAB)}"
                val gmTxt = if (state.wbGM == 0) "0" else if (state.wbGM > 0) "G${state.wbGM}" else "M${abs(state.wbGM)}"
                txtWbAbGm.text = "A-B: $abTxt   |   G-M: $gmTxt"
            }
            "TINT" -> {
                vSliderTitle.text = "TINT"
                vSliderBar.max = 14
                vSliderBar.progress = (state.wbGM + 7).coerceIn(0, 14)
                vSliderVal.text = if (state.wbGM == 0) "0" else if (state.wbGM > 0) "G${state.wbGM}" else "M${abs(state.wbGM)}"
            }
            "MF" -> {
                vSliderTitle.text = "MF"
                vSliderBar.max = 100
                vSliderBar.progress = (state.focusNormalized * 100f).toInt().coerceIn(0, 100)
                vSliderVal.text = "${vSliderBar.progress}%"
            }
        }
    }

    // ================= UI STATE SYNC =================
    private fun syncAllLabels() {
        syncTopBarLabels()
        syncToolsLabels()
        syncLensLabels()
        syncManualBarLabels()
        syncRightRailLabels()
        syncAudioTagUi()
        updateStorageAndTemp(34)
    }

    private fun syncTopBarLabels() {
        btnResFps.text = "${state.resFormat.shortLabel} \u00B7 ${state.fps} \u25BE"
        setActiveCyan(btnResFps, state.resFormat == ResFormat.EXPERIMENTAL)
        val bTag = if (state.prefer10Bit) "10b" else "8b"
        btnBitrate.text = "$bTag \u00B7 ${state.bitrateMbps}M \u25BE"
        btnProfile.text = "${state.colorProfile.label} \u25BE"

        val isLog = state.colorProfile != ColorProfile.REC_709
        setActiveCyan(btnLut709, isLog && state.lut709)

        if (!isHudHidden && isLog && state.lut709) {
            txtRecLogBanner.text = "REC: ${state.colorProfile.label} \u2022 MONITOR: LUT REC.709"
            txtRecLogBanner.visibility = View.VISIBLE
        } else {
            txtRecLogBanner.visibility = View.GONE
        }

        btnStorage.text = "${state.storageMode.tag} \u25BE"
        setActiveEmerald(btnStorage, state.storageMode == StorageMode.EXTERNAL)
    }

    private fun syncToolsLabels() {
        setActiveCyan(btnFc, state.falseColor)
        btnZeb.text = when (state.zebraMode) { 1 -> "Z:70%"; 2 -> "Z:95%"; else -> "ZEB" }
        setActiveCyan(btnZeb, state.zebraMode > 0)
        setActiveRed(btnPeak, state.focusPeaking)
        btnGrid.text = state.gridMode.label
        setActiveCyan(btnGrid, state.gridMode != GridMode.OFF)
        setActiveEmerald(btnLvl, state.horizonLevel)
        setActiveEmerald(btnMinLvl, state.horizonLevel)

        val open = toolsLeftDock.visibility == View.VISIBLE
        btnTools.text = if (open) "TOOLS\nON" else "TOOLS\nOFF"
        setActiveCyan(btnTools, open)
    }

    private fun syncLensLabels() {
        val lens = cameraController.activeLens()
        btnLens.text = "LENS\n${lens.tag}"
        txtIris.text = "IRIS\n" + String.format(Locale.US, "f/%.2f", lens.aperture)
    }

    private fun syncManualBarLabels() {
        btnOis.text = "OIS\n${state.stabMode.shortLabel}"
        setActiveEmerald(btnOis, state.stabMode != StabMode.OFF)

        btnIso.text = if (state.autoExposure) "ISO\nA ${state.iso}" else "ISO\n${state.iso}"
        btnShutter.text = if (state.autoExposure) "SHUTTER\nA 1/${state.shutterDenom}" else "SHUTTER\n1/${state.shutterDenom}s"
        btnMinIso.text = "ISO\n${state.iso}"
        btnMinShutter.text = "SHUTTER\n1/${state.shutterDenom}s"

        if (activeVSliderKey == "ISO") setActiveCyan(btnIso, true) else setActiveEmerald(btnIso, state.autoExposure)
        if (activeVSliderKey == "SHUTTER") setActiveCyan(btnShutter, true) else setActiveEmerald(btnShutter, state.autoExposure)
        setActiveCyan(btnLock180, !state.autoExposure && state.lock180)

        btnWb.text = if (state.autoWb) "WB\nA ${state.kelvin}K" else "WB\n${state.kelvin}K"
        if (activeVSliderKey == "WB") setActiveCyan(btnWb, true) else setActiveEmerald(btnWb, state.autoWb)

        val gmTxt = if (state.wbGM == 0) "0" else if (state.wbGM > 0) "G${state.wbGM}" else "M${abs(state.wbGM)}"
        btnTint.text = "TINT\n$gmTxt"
        setActiveCyan(btnTint, activeVSliderKey == "TINT" || state.wbGM != 0)

        setActiveEmerald(btnAuto, state.autoExposure || state.autoWb)
    }

    private fun syncRightRailLabels() {
        btnAfMf.text = if (state.autoFocus) "AF" else "MF"
        if (state.autoFocus) setActiveEmerald(btnAfMf, true) else setActiveCyan(btnAfMf, true)
        setActiveCyan(btnAeAf, state.aeAfLocked)
    }

    private fun syncAudioTagUi() {
        val opt = audioOptions.firstOrNull { it.id == activeAudioId }
        if (state.audioMuted) {
            btnAudioSrc.text = "MUTE \u25B4"
            setActiveRed(btnAudioSrc, true)
        } else {
            btnAudioSrc.text = "${opt?.tag ?: "INT"} \u25B4"
            setActiveCyan(btnAudioSrc, true)
        }
        setActiveRed(btnAudioMute, state.audioMuted)
        val sign = if (state.audioGainDb > 0) "+" else ""
        txtAudioGain.text = "$sign${state.audioGainDb} dB"
    }

    private fun updateStorageAndTemp(tempC: Int) {
        val stat = StatFs(Environment.getDataDirectory().path)
        val freeGb = (stat.availableBytes / (1024L * 1024L * 1024L)).toInt()
        txtStorageTemp.text = "${freeGb}GB | ${tempC}\u00B0C | "
    }

    private fun refreshGalleryButton(clips: List<RecordedClip>) {
        galleryCountTv.text = clips.size.toString()
        val latest = clips.firstOrNull()
        if (latest != null) {
            galleryDialog.loadSquareThumbnail(latest.uri) { bmp ->
                if (bmp != null) galleryThumbImg.setImageBitmap(bmp)
            }
        } else {
            galleryThumbImg.setImageBitmap(null)
        }
    }

    // ================= CYAN UI HELPERS =================
    private fun makeHudDrawable(fillHex: String, strokeHex: String, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
            cornerRadius = dp(radiusDp).toFloat()
        }
    }

    private fun makeTopHudBtn(label: String, activeCyan: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label; textSize = 10.5f; typeface = Typeface.MONOSPACE; setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER; minimumHeight = dp(38); setPadding(dp(9), dp(7), dp(9), dp(7))
            setActiveCyan(this, activeCyan)
            setOnClickListener { onClick() }
        }
    }

    private fun makeHudBtn(label: String, activeCyan: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label; textSize = 11f; typeface = Typeface.MONOSPACE; setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER; minimumHeight = dp(38); setPadding(dp(10), dp(7), dp(10), dp(7))
            setActiveCyan(this, activeCyan)
            setOnClickListener { onClick() }
        }
    }

    private fun makeSmallWbBtn(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label; textSize = 9.5f; typeface = Typeface.MONOSPACE; setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER; minimumHeight = dp(32); setPadding(dp(6), dp(4), dp(6), dp(4))
            setActiveCyan(this, false)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(3) }
            setOnClickListener { onClick() }
        }
    }

    private fun makeToolBtn(label: String, onClick: () -> Unit): TextView {
        return makeHudBtn(label, false, onClick).apply {
            textSize = 11f; isSingleLine = true; minimumHeight = dp(40); minimumWidth = dp(52)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(dp(54), dp(40)).apply { bottomMargin = dp(5) }
        }
    }

    private fun makeManualCell(title: String, value: String, highlight: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = "$title\n$value"; textSize = 9.5f; typeface = Typeface.MONOSPACE; setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER; minimumHeight = dp(48); minimumWidth = dp(44)
            setPadding(dp(6), dp(5), dp(6), dp(5))
            setActiveCyan(this, highlight)
            setOnClickListener { onClick() }
        }
    }

    private fun makeManualPill(label: String, highlight: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label; textSize = 10f; typeface = Typeface.MONOSPACE; setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER; minimumHeight = dp(48); minimumWidth = dp(42)
            setPadding(dp(7), dp(6), dp(7), dp(6))
            setActiveCyan(this, highlight)
            setOnClickListener { onClick() }
        }
    }

    private fun makeRightRailBtn(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label; textSize = 11f; typeface = Typeface.MONOSPACE; setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER; minimumWidth = dp(54); minimumHeight = dp(38)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setActiveCyan(this, false)
            setOnClickListener { onClick() }
        }
    }

    private fun setActiveCyan(tv: TextView, active: Boolean) {
        if (active) {
            tv.background = makeHudDrawable("#3D06B6D4", "#CC22D3EE", 9)
            tv.setTextColor(Color.parseColor("#67E8F9"))
        } else {
            tv.background = makeHudDrawable("#C80A0C10", "#26FFFFFF", 9)
            tv.setTextColor(Color.parseColor("#E4E4E7"))
        }
    }

    private fun setActiveEmerald(tv: TextView, active: Boolean) {
        if (active) {
            tv.background = makeHudDrawable("#3310B981", "#BF10B981", 9)
            tv.setTextColor(Color.parseColor("#34D399"))
        } else {
            tv.background = makeHudDrawable("#C80A0C10", "#26FFFFFF", 9)
            tv.setTextColor(Color.parseColor("#D4D4D8"))
        }
    }

    private fun setActiveRed(tv: TextView, active: Boolean) {
        if (active) {
            tv.background = makeHudDrawable("#3DEF4444", "#D9EF4444", 9)
            tv.setTextColor(Color.parseColor("#F87171"))
        } else {
            tv.background = makeHudDrawable("#C80A0C10", "#26FFFFFF", 9)
            tv.setTextColor(Color.parseColor("#D4D4D8"))
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}