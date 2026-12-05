package com.cinemarawcam

import android.Manifest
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
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.view.Gravity
import android.view.MotionEvent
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
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.atan2

class MainActivity : AppCompatActivity(), SensorEventListener {

    private val state = CameraState()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val shutterSteps = listOf(24, 30, 48, 50, 60, 100, 120, 240, 500, 1000)

    private lateinit var surfaceView: SurfaceView
    private lateinit var gridView: ReferenceGridView
    private lateinit var horizonView: HorizonLevelView
    private lateinit var histogramView: FujiHistogramView
    private lateinit var vuMeterView: HorizontalVuMeterView

    private lateinit var glRenderer: GlCinemaRenderer
    private lateinit var cameraController: Camera2Controller
    private lateinit var recorder: CinemaRecorder
    private lateinit var galleryDialog: GalleryDialog
    private lateinit var sensorManager: SensorManager

    private var isGlReady = false
    private var surfaceCallbackAdded = false
    private var lastViewportRect = Rect()
    private var isRecording = false
    private var recStartMs = 0L
    private var clipCounter = 1
    private var activeSliderKey: String? = null
    private var audioOptions: List<AudioInputOption> = emptyList()
    private var activeAudioId: String = "int"

    // HUD View references
    private lateinit var rootLayout: FrameLayout
    private lateinit var recBorderView: View
    private lateinit var btnResFps: TextView
    private lateinit var btnBitrate: TextView
    private lateinit var btnProfile: TextView
    private lateinit var btnLut709: TextView
    private lateinit var btnGammaAssist: TextView
    private lateinit var btnOis: TextView
    private lateinit var txtStorageTemp: TextView
    private lateinit var txtTimecode: TextView
    private lateinit var txtDropFrames: TextView
    private lateinit var txtBattery: TextView
    private lateinit var txtRecLogBanner: TextView
    private lateinit var txtOgBadge: TextView

    private lateinit var toolsEdgeBtn: TextView
    private lateinit var toolsDrawer: LinearLayout
    private lateinit var histEdgeBtn: TextView
    private lateinit var histDrawer: LinearLayout
    private lateinit var btnFc: TextView
    private lateinit var btnZeb: TextView
    private lateinit var btnPeak: TextView
    private lateinit var btnGrid: TextView
    private lateinit var btnLvl: TextView

    private lateinit var sliderPanel: LinearLayout
    private lateinit var sliderTitle: TextView
    private lateinit var sliderBar: SeekBar
    private lateinit var sliderVal: TextView

    private lateinit var btnLens: TextView
    private lateinit var txtIris: TextView
    private lateinit var btnIso: TextView
    private lateinit var btnShutter: TextView
    private lateinit var btnLock180: TextView
    private lateinit var btnWb: TextView
    private lateinit var btnWbLock: TextView

    private lateinit var btnAudioSrc: TextView
    private lateinit var audioPopover: LinearLayout
    private lateinit var audioSourceListCol: LinearLayout
    private lateinit var btnAudioMute: TextView
    private lateinit var txtAudioGain: TextView

    private lateinit var btnAfMf: TextView
    private lateinit var mfSliderPanel: LinearLayout
    private lateinit var btnRec: FrameLayout
    private lateinit var recInnerDot: View
    private lateinit var btnAeAf: TextView
    private lateinit var galleryThumbImg: ImageView
    private lateinit var galleryCountTv: TextView

    private val timecodeTick = object : Runnable {
        override fun run() {
            if (!isRecording) return
            val elapsed = System.currentTimeMillis() - recStartMs
            val totalSec = elapsed / 1000L
            val hh = totalSec / 3600L
            val mm = (totalSec % 3600L) / 60L
            val ss = totalSec % 60L
            val ff = ((elapsed % 1000L) * state.fps) / 1000L
            txtTimecode.text = String.format("%02d:%02d:%02d:%02d", hh, mm, ss, ff)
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
                    pct <= 45 -> Color.parseColor("#FBBF24")
                    else -> Color.parseColor("#34D399")
                }
            )
            updateStorageAndTemp(tempC)

            if (pct <= 2 && isRecording) {
                stopRecordingSafely()
                Toast.makeText(this@MainActivity, "Bater\u00EDa cr\u00EDtica (2%): clip guardado de forma segura", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        galleryDialog = GalleryDialog(this) { clips ->
            clipCounter = (clips.size + 1).coerceAtLeast(clipCounter)
            refreshGalleryButton(clips)
        }

        cameraController = Camera2Controller(this)

        glRenderer = GlCinemaRenderer(
            stateProvider = { state },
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
        if (isRecording) {
            stopRecordingSafely()
        }
        recorder.stopAudioMonitor()
        try { unregisterReceiver(batteryReceiver) } catch (_: Exception) {}
        sensorManager.unregisterListener(this)
    }

    override fun onDestroy() {
        super.onDestroy()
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
        cameraController.openCamera(state) { chosenSize, onSurfaceReady ->
            glRenderer.configureCameraSurface(chosenSize.width, chosenSize.height) { readySurf ->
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
                glRenderer.initPreview(holder.surface, surfaceView.width, surfaceView.height) {
                    isGlReady = true
                    runOnUiThread { openActiveCamera() }
                }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                glRenderer.updatePreviewSurface(holder.surface, width, height)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                isGlReady = false
                cameraController.closeCamera()
            }
        })

        if (surfaceView.holder.surface?.isValid == true && surfaceView.width > 0) {
            glRenderer.initPreview(surfaceView.holder.surface, surfaceView.width, surfaceView.height) {
                isGlReady = true
                runOnUiThread { openActiveCamera() }
            }
        }
    }

    // ================= RECORDING START / STOP =================
    private fun toggleRecording() {
        if (!isRecording) {
            val fileName = ClipNaming.buildFileName(clipCounter, state.colorProfile, state.resFormat)
            val encSurface = recorder.startRecording(cameraController.currentVideoSize, state, fileName)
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
            ) {
                recorder.onVideoFrameRendered()
            }
            recBorderView.visibility = View.VISIBLE
            (recInnerDot.background as? GradientDrawable)?.cornerRadius = dp(6).toFloat()
            recInnerDot.layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
            mainHandler.post(timecodeTick)
        } else {
            stopRecordingSafely()
        }
    }

    private fun stopRecordingSafely() {
        if (!isRecording) return
        isRecording = false
        mainHandler.removeCallbacks(timecodeTick)
        glRenderer.detachEncoderSurface()
        recorder.stopRecording()
        clipCounter++
        recBorderView.visibility = View.GONE
        (recInnerDot.background as? GradientDrawable)?.cornerRadius = dp(20).toFloat()
        recInnerDot.layoutParams = FrameLayout.LayoutParams(dp(38), dp(38), Gravity.CENTER)
        txtTimecode.text = "00:00:00:00"
        galleryDialog.loadClips { clips -> refreshGalleryButton(clips) }
    }

    // ================= SENSOR (HORIZON LEVEL) =================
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

    // ================= AUDIO SOURCES SCANNER =================
    private fun scanAudioDevices() {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val found = mutableListOf(
            AudioInputOption("int", "INT", "Interno (Est\u00E9reo)", "48 kHz \u00B7 256 kbps AAC", null)
        )
        for (dev in inputs) {
            when (dev.type) {
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_HEADSET -> {
                    val label = dev.productName?.toString()?.takeIf { it.isNotBlank() } ?: "USB-C Mic"
                    found.add(AudioInputOption("usb_${dev.id}", "USB-C", label, "Detectado \u00B7 Audio USB", dev))
                }
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLE_HEADSET -> {
                    val label = dev.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Bluetooth Mic"
                    found.add(AudioInputOption("bt_${dev.id}", "BT", label, "Micr\u00F3fono Bluetooth", dev))
                }
                AudioDeviceInfo.TYPE_WIRED_HEADSET -> {
                    found.add(AudioInputOption("jack_${dev.id}", "EXT", "Micr\u00F3fono TRRS", "Entrada por cable", dev))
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
            item.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
            audioSourceListCol.addView(item)
        }
    }

    // ================= UI BUILDER =================
    private fun buildUi() {
        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        // 1. Live OpenGL Viewfinder
        surfaceView = SurfaceView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnTouchListener { v, ev ->
                if (ev.action == MotionEvent.ACTION_UP) {
                    audioPopover.visibility = View.GONE
                    if (state.autoFocus && !state.aeAfLocked) {
                        val vp = lastViewportRect
                        val nx = if (!vp.isEmpty) ((ev.x - vp.left) / vp.width().toFloat()) else (ev.x / v.width.toFloat())
                        val ny = if (!vp.isEmpty) ((ev.y - vp.top) / vp.height().toFloat()) else (ev.y / v.height.toFloat())
                        if (nx in 0f..1f && ny in 0f..1f) {
                            cameraController.triggerTapToFocus(nx, ny, state)
                            Toast.makeText(this@MainActivity, "Enfoque fijado", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                true
            }
        }
        rootLayout.addView(surfaceView)

        // 2. Reference Guidelines & Horizon Level
        gridView = ReferenceGridView(this)
        rootLayout.addView(gridView)

        horizonView = HorizonLevelView(this).apply { visibility = View.GONE }
        rootLayout.addView(horizonView)

        // 3. Red Recording Border
        recBorderView = View(this).apply {
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(dp(3), Color.parseColor("#DC2626"))
            }
        }
        rootLayout.addView(recBorderView)

        // 4. Center Monitor Assist Banner + Open Gate Badge
        txtRecLogBanner = TextView(this).apply {
            visibility = View.GONE
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#FCD34D"))
            setPadding(dp(10), dp(3), dp(10), dp(3))
            background = makeHudDrawable("#40F59E0B", "#99F59E0B", 20)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = dp(44) }
        }
        rootLayout.addView(txtRecLogBanner)

        txtOgBadge = TextView(this).apply {
            text = "OPEN GATE 4:3"
            visibility = View.GONE
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#FCD34D"))
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = makeHudDrawable("#CC18181B", "#88F59E0B", 6)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply { leftMargin = dp(18); topMargin = dp(44) }
        }
        rootLayout.addView(txtOgBadge)

        // 5. TOP BAR (Fixed WRAP_CONTENT layout so OIS + Telemetry never clip)
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            ).apply { setMargins(dp(14), dp(8), dp(10), 0) }
        }

        val topLeft = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        btnResFps = makeHudBtn("4K \u00B7 24 \u25BE", false) { showResFpsMenu() }
        btnBitrate = makeHudBtn("10b \u00B7 100M \u25BE", false) { showBitrateMenu() }
        btnProfile = makeHudBtn("S-LOG3 \u25BE", true) { showProfileMenu() }
        btnLut709 = makeHudBtn("709", false) {
            if (state.colorProfile != ColorProfile.REC_709) {
                state.monitorAssist = if (state.monitorAssist == MonitorAssist.LUT_709) MonitorAssist.NONE else MonitorAssist.LUT_709
                syncTopBarLabels()
            }
        }
        btnGammaAssist = makeHudBtn("G-AST", false) {
            if (state.colorProfile != ColorProfile.REC_709) {
                state.monitorAssist = if (state.monitorAssist == MonitorAssist.GAMMA_ASSIST) MonitorAssist.NONE else MonitorAssist.GAMMA_ASSIST
                syncTopBarLabels()
            }
        }

        listOf(btnResFps, btnBitrate, btnProfile, btnLut709, btnGammaAssist).forEach {
            it.isSingleLine = true
            topLeft.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(5)
            })
        }

        val topRightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val topRightRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        btnOis = makeHudBtn("OIS: OFF", false) {
            val modes = StabMode.values()
            state.stabMode = modes[(state.stabMode.ordinal + 1) % modes.size]
            cameraController.updateRepeatingRequest(state)
            syncTopBarLabels()
        }.apply { isSingleLine = true }

        val telemetryPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = makeHudDrawable("#C80A0A0D", "#26FFFFFF", 7)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        txtStorageTemp = TextView(this).apply {
            text = "128GB | 34\u00B0C | "
            textSize = 9.5f
            isSingleLine = true
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#D4D4D8"))
        }
        txtTimecode = TextView(this).apply {
            text = "00:00:00:00"
            textSize = 10f
            isSingleLine = true
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        txtDropFrames = TextView(this).apply {
            text = "0 DF"
            textSize = 8.5f
            isSingleLine = true
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#34D399"))
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = makeHudDrawable("#2410B981", "#6610B981", 5)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(6)
            }
        }
        telemetryPill.addView(txtStorageTemp)
        telemetryPill.addView(txtTimecode)
        telemetryPill.addView(txtDropFrames)

        topRightRow.addView(btnOis, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = dp(5)
        })
        topRightRow.addView(telemetryPill)

        txtBattery = TextView(this).apply {
            text = "BAT 84%"
            textSize = 9f
            isSingleLine = true
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#34D399"))
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = makeHudDrawable("#C80A0A0D", "#26FFFFFF", 6)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(3)
            }
        }
        topRightCol.addView(topRightRow)
        topRightCol.addView(txtBattery)

        topBar.addView(topLeft)
        topBar.addView(topRightCol)
        rootLayout.addView(topBar)

        // 6. COLLAPSIBLE MONITORING TOOLS DRAWER
        toolsEdgeBtn = TextView(this).apply {
            text = "TOOLS"
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F59E0B"))
            setPadding(dp(8), dp(9), dp(8), dp(9))
            background = makeHudDrawable("#CC0A0A0D", "#33FFFFFF", 8)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.CENTER_VERTICAL
            )
            setOnClickListener {
                toolsEdgeBtn.visibility = View.GONE
                toolsDrawer.visibility = View.VISIBLE
            }
        }
        rootLayout.addView(toolsEdgeBtn)

        toolsDrawer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(5), dp(5), dp(4), dp(5))
            background = makeHudDrawable("#CC0A0A0D", "#28FFFFFF", 10)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.CENTER_VERTICAL
            ).apply { leftMargin = dp(10) }
        }
        val toolsCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        btnFc = makeToolBtn("FC") {
            state.falseColor = !state.falseColor
            syncToolsLabels()
        }
        btnZeb = makeToolBtn("ZEB") {
            state.zebraMode = (state.zebraMode + 1) % 3
            syncToolsLabels()
        }
        btnPeak = makeToolBtn("PEAK") {
            state.focusPeaking = !state.focusPeaking
            syncToolsLabels()
        }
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
        listOf(btnFc, btnZeb, btnPeak, btnGrid, btnLvl).forEach { toolsCol.addView(it) }

        val btnCollapseTools = TextView(this).apply {
            text = "\u2039"
            textSize = 14f
            setTextColor(Color.parseColor("#A1A1AA"))
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(24), dp(4), dp(24))
            setOnClickListener {
                toolsDrawer.visibility = View.GONE
                toolsEdgeBtn.visibility = View.VISIBLE
            }
        }
        toolsDrawer.addView(toolsCol)
        toolsDrawer.addView(btnCollapseTools)
        rootLayout.addView(toolsDrawer)

        // 7. COLLAPSIBLE FUJIFILM-STYLE TRANSLUCENT HISTOGRAM (BOTTOM-LEFT)
        histEdgeBtn = TextView(this).apply {
            text = "HIST \u203A"
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#F59E0B"))
            visibility = View.GONE
            setPadding(dp(7), dp(8), dp(7), dp(8))
            background = makeHudDrawable("#CC0A0A0D", "#33FFFFFF", 8)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START
            ).apply { bottomMargin = dp(10) }
            setOnClickListener {
                histEdgeBtn.visibility = View.GONE
                histDrawer.visibility = View.VISIBLE
            }
        }
        rootLayout.addView(histEdgeBtn)

        histDrawer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START
            ).apply { leftMargin = dp(14); bottomMargin = dp(10) }
        }
        histogramView = FujiHistogramView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(122), dp(50))
        }
        val btnCollapseHist = TextView(this).apply {
            text = "\u2039"
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(5), dp(12), dp(5), dp(12))
            background = makeHudDrawable("#40000000", "#22FFFFFF", 6)
            setOnClickListener {
                histDrawer.visibility = View.GONE
                histEdgeBtn.visibility = View.VISIBLE
            }
        }
        histDrawer.addView(histogramView)
        histDrawer.addView(btnCollapseHist)
        rootLayout.addView(histDrawer)

        // 8. BOTTOM-CENTER MANUAL CONTROLS + INLINE SLIDER
        sliderPanel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(7), dp(10), dp(7))
            background = makeHudDrawable("#DC0A0A0D", "#33FFFFFF", 12)
            layoutParams = FrameLayout.LayoutParams(dp(310), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(58)
            }
        }
        sliderTitle = TextView(this).apply {
            text = "ISO"
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F59E0B"))
            minWidth = dp(48)
        }
        sliderBar = SeekBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    when (activeSliderKey) {
                        "ISO" -> {
                            state.iso = 100 + progress * 50
                            sliderVal.text = "${state.iso}"
                        }
                        "SHUTTER" -> {
                            state.lock180 = false
                            state.shutterDenom = shutterSteps[progress.coerceIn(0, shutterSteps.lastIndex)]
                            sliderVal.text = "1/${state.shutterDenom}s"
                        }
                        "WB" -> {
                            state.kelvin = 2800 + progress * 100
                            sliderVal.text = "${state.kelvin}K"
                        }
                    }
                    cameraController.updateRepeatingRequest(state)
                    syncManualBarLabels()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        sliderVal = TextView(this).apply {
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.WHITE)
            minWidth = dp(48)
            gravity = Gravity.END
        }
        val btnCloseSlider = makeHudBtn("\u2715", false) {
            activeSliderKey = null
            sliderPanel.visibility = View.GONE
        }
        sliderPanel.addView(sliderTitle)
        sliderPanel.addView(sliderBar)
        sliderPanel.addView(sliderVal)
        sliderPanel.addView(btnCloseSlider)
        rootLayout.addView(sliderPanel)

        val manualBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
            background = makeHudDrawable("#CC0A0A0D", "#26FFFFFF", 12)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(10) }
        }
        btnLens = makeManualCell("LENS", "1x", true) {
            if (isRecording || !isGlReady) return@makeManualCell
            cameraController.switchLens(state) { chosenSize, onSurfaceReady ->
                glRenderer.configureCameraSurface(chosenSize.width, chosenSize.height) { readySurf ->
                    onSurfaceReady(readySurf)
                }
            }
            syncLensLabels()
        }
        txtIris = makeManualCell("IRIS", "f/1.88", false) {}
        btnIso = makeManualCell("ISO", "400", false) { openInlineSlider("ISO") }
        btnShutter = makeManualCell("SHUTTER", "1/48s", false) { openInlineSlider("SHUTTER") }
        btnLock180 = makeHudBtn("180\u00B0", true) {
            state.lock180 = !state.lock180
            if (state.lock180) state.shutterDenom = state.fps * 2
            cameraController.updateRepeatingRequest(state)
            syncManualBarLabels()
        }
        btnWb = makeManualCell("WB", "5600K", false) {
            if (!state.wbLocked) openInlineSlider("WB")
        }
        btnWbLock = makeHudBtn("AWB", false) {
            state.wbLocked = !state.wbLocked
            if (state.wbLocked && activeSliderKey == "WB") {
                activeSliderKey = null
                sliderPanel.visibility = View.GONE
            }
            cameraController.updateRepeatingRequest(state)
            syncManualBarLabels()
        }
        listOf(btnLens, txtIris, btnIso, btnShutter, btnLock180, btnWb, btnWbLock).forEach {
            manualBar.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(4)
            })
        }
        rootLayout.addView(manualBar)

        // 9. BOTTOM-RIGHT HORIZONTAL AUDIO MODULE + POPOVER
        val audioBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(7), dp(5), dp(7), dp(5))
            background = makeHudDrawable("#CC0A0A0D", "#26FFFFFF", 10)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply { rightMargin = dp(10); bottomMargin = dp(10) }
        }
        vuMeterView = HorizontalVuMeterView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(116), dp(42))
        }
        btnAudioSrc = makeHudBtn("INT \u25B4", true) {
            audioPopover.visibility = if (audioPopover.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            if (audioPopover.visibility == View.VISIBLE) scanAudioDevices()
        }
        audioBar.addView(vuMeterView)
        audioBar.addView(btnAudioSrc)
        rootLayout.addView(audioBar)

        audioPopover = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = makeHudDrawable("#EB0A0A0D", "#33FFFFFF", 12)
            layoutParams = FrameLayout.LayoutParams(dp(230), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                rightMargin = dp(10); bottomMargin = dp(66)
            }
        }
        val audioHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        audioHeader.addView(TextView(this).apply {
            text = "FUENTES DE AUDIO"
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#A1A1AA"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        audioHeader.addView(makeHudBtn("\u21BB Escanear", false) { scanAudioDevices() })
        audioPopover.addView(audioHeader)

        audioSourceListCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        audioPopover.addView(audioSourceListCol)

        val audioCtrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnAudioMute = makeHudBtn("MUTE", false) {
            state.audioMuted = !state.audioMuted
            recorder.audioMuted = state.audioMuted
            syncAudioTagUi()
        }
        txtAudioGain = TextView(this).apply {
            text = "0 dB"
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#F59E0B"))
            setPadding(dp(6), 0, dp(4), 0)
        }
        val gainSeek = SeekBar(this).apply {
            max = 24
            progress = 12
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    state.audioGainDb = progress - 12
                    recorder.audioGainDb = state.audioGainDb
                    syncAudioTagUi()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        audioCtrlRow.addView(btnAudioMute)
        audioCtrlRow.addView(txtAudioGain)
        audioCtrlRow.addView(gainSeek)
        audioPopover.addView(audioCtrlRow)
        rootLayout.addView(audioPopover)

        // 10. RIGHT RAIL (AF/MF + MF SLIDER + REC + AE/AF + SQUARE GALLERY)
        val rightWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL
            ).apply { rightMargin = dp(10) }
        }

        mfSliderPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = makeHudDrawable("#CC0A0A0D", "#26FFFFFF", 10)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(8)
            }
        }
        val mfLabel = TextView(this).apply {
            text = "MF"
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#F59E0B"))
        }
        val mfSeek = SeekBar(this).apply {
            max = 100
            progress = 50
            rotation = -90f
            layoutParams = LinearLayout.LayoutParams(dp(100), dp(26)).apply {
                topMargin = dp(34); bottomMargin = dp(34)
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    state.focusNormalized = progress / 100f
                    cameraController.updateRepeatingRequest(state)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        mfSliderPanel.addView(mfLabel)
        mfSliderPanel.addView(mfSeek)

        val rightRail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        btnAfMf = makeHudBtn("AF", false) {
            state.autoFocus = !state.autoFocus
            mfSliderPanel.visibility = if (state.autoFocus) View.GONE else View.VISIBLE
            cameraController.updateRepeatingRequest(state)
            syncRightRailLabels()
        }

        btnRec = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply {
                topMargin = dp(8); bottomMargin = dp(8)
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#80000000"))
                cornerRadius = dp(28).toFloat()
                setStroke(dp(2), Color.parseColor("#E4E4E7"))
            }
            setOnClickListener { toggleRecording() }
        }
        recInnerDot = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(38), dp(38), Gravity.CENTER)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#DC2626"))
                cornerRadius = dp(20).toFloat()
            }
        }
        btnRec.addView(recInnerDot)

        btnAeAf = makeHudBtn("AE/AF", false) {
            state.aeAfLocked = !state.aeAfLocked
            cameraController.updateRepeatingRequest(state)
            syncRightRailLabels()
        }

        val galleryBtnFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply { topMargin = dp(8) }
            background = makeHudDrawable("#CC18181B", "#40FFFFFF", 8)
            clipToOutline = true
            setOnClickListener { galleryDialog.show() }
        }
        galleryThumbImg = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        galleryCountTv = TextView(this).apply {
            text = "0"
            textSize = 8f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#F59E0B"))
            setBackgroundColor(Color.parseColor("#B0000000"))
            setPadding(dp(3), dp(1), dp(3), dp(1))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            )
        }
        galleryBtnFrame.addView(galleryThumbImg)
        galleryBtnFrame.addView(galleryCountTv)

        rightRail.addView(btnAfMf)
        rightRail.addView(btnRec)
        rightRail.addView(btnAeAf)
        rightRail.addView(galleryBtnFrame)

        rightWrap.addView(mfSliderPanel)
        rightWrap.addView(rightRail)
        rootLayout.addView(rightWrap)
    }

    // ================= POPUP MENUS =================
    private fun showResFpsMenu() {
        if (isRecording) return
        val menu = PopupMenu(this, btnResFps)
        var itemId = 0
        val pairs = mutableListOf<Pair<ResFormat, Int>>()
        for (fmt in ResFormat.values()) {
            for (fps in fmt.fpsOptions) {
                val mark = if (state.resFormat == fmt && state.fps == fps) "\u25CF " else "   "
                menu.menu.add(0, itemId++, 0, "$mark${fmt.shortLabel} \u00B7 ${fps} fps")
                pairs.add(fmt to fps)
            }
        }
        menu.setOnMenuItemClickListener { item ->
            val (fmt, fps) = pairs[item.itemId]
            val fmtChanged = state.resFormat != fmt
            state.resFormat = fmt
            state.fps = fps
            if (state.lock180) state.shutterDenom = fps * 2
            if (fmtChanged && isGlReady) {
                openActiveCamera()
            } else {
                cameraController.updateRepeatingRequest(state)
            }
            syncAllLabels()
            true
        }
        menu.show()
    }

    private fun showBitrateMenu() {
        if (isRecording) return
        val menu = PopupMenu(this, btnBitrate)
        val options = listOf(
            Triple("10-bit \u00B7 50M", true, 50),
            Triple("10-bit \u00B7 80M", true, 80),
            Triple("10-bit \u00B7 100M", true, 100),
            Triple("10-bit \u00B7 150M", true, 150),
            Triple("8-bit \u00B7 80M", false, 80),
            Triple("8-bit \u00B7 100M", false, 100)
        )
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
        val menu = PopupMenu(this, btnProfile)
        val profiles = ColorProfile.values()
        profiles.forEachIndexed { idx, p ->
            val mark = if (state.colorProfile == p) "\u25CF " else "   "
            menu.menu.add(0, idx, 0, "$mark${p.label} (${p.subtitle})")
        }
        menu.setOnMenuItemClickListener { item ->
            state.colorProfile = profiles[item.itemId]
            if (state.colorProfile == ColorProfile.REC_709) {
                state.monitorAssist = MonitorAssist.NONE
            }
            syncTopBarLabels()
            true
        }
        menu.show()
    }

    private fun openInlineSlider(key: String) {
        if (activeSliderKey == key) {
            activeSliderKey = null
            sliderPanel.visibility = View.GONE
            return
        }
        activeSliderKey = key
        when (key) {
            "ISO" -> {
                sliderTitle.text = "ISO"
                sliderBar.max = 62
                sliderBar.progress = ((state.iso - 100) / 50).coerceIn(0, 62)
                sliderVal.text = "${state.iso}"
            }
            "SHUTTER" -> {
                sliderTitle.text = "SHUTTER"
                sliderBar.max = shutterSteps.lastIndex
                sliderBar.progress = shutterSteps.indexOf(state.shutterDenom).coerceAtLeast(0)
                sliderVal.text = "1/${state.shutterDenom}s"
            }
            "WB" -> {
                sliderTitle.text = "KELVIN"
                sliderBar.max = 52
                sliderBar.progress = ((state.kelvin - 2800) / 100).coerceIn(0, 52)
                sliderVal.text = "${state.kelvin}K"
            }
        }
        sliderPanel.visibility = View.VISIBLE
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
        txtOgBadge.visibility = if (state.resFormat == ResFormat.OPEN_GATE) View.VISIBLE else View.GONE
        val bTag = if (state.prefer10Bit) "10b" else "8b"
        btnBitrate.text = "$bTag \u00B7 ${state.bitrateMbps}M \u25BE"
        btnProfile.text = "${state.colorProfile.label} \u25BE"

        val isLog = state.colorProfile != ColorProfile.REC_709
        setActiveAmber(btnLut709, isLog && state.monitorAssist == MonitorAssist.LUT_709)
        setActiveAmber(btnGammaAssist, isLog && state.monitorAssist == MonitorAssist.GAMMA_ASSIST)

        if (isLog && state.monitorAssist != MonitorAssist.NONE) {
            val mon = if (state.monitorAssist == MonitorAssist.LUT_709) "LUT REC.709" else "GAMMA ASSIST (NO LUT)"
            txtRecLogBanner.text = "REC: ${state.colorProfile.label} \u2022 MONITOR: $mon"
            txtRecLogBanner.visibility = View.VISIBLE
        } else {
            txtRecLogBanner.visibility = View.GONE
        }

        btnOis.text = state.stabMode.label
        setActiveEmerald(btnOis, state.stabMode != StabMode.OFF)
    }

    private fun syncToolsLabels() {
        setActiveAmber(btnFc, state.falseColor)
        btnZeb.text = when (state.zebraMode) {
            1 -> "Z:70%"
            2 -> "Z:95%"
            else -> "ZEB"
        }
        setActiveAmber(btnZeb, state.zebraMode > 0)
        setActiveRed(btnPeak, state.focusPeaking)
        btnGrid.text = state.gridMode.label
        setActiveAmber(btnGrid, state.gridMode != GridMode.OFF)
        setActiveEmerald(btnLvl, state.horizonLevel)
    }

    private fun syncLensLabels() {
        val lens = cameraController.activeLens()
        btnLens.text = "LENS\n${lens.tag}"
        txtIris.text = "IRIS\n" + String.format("f/%.2f", lens.aperture)
    }

    private fun syncManualBarLabels() {
        btnIso.text = "ISO\n${state.iso}"
        btnShutter.text = "SHUTTER\n1/${state.shutterDenom}s"
        setActiveAmber(btnLock180, state.lock180)
        btnWb.text = "WB\n${state.kelvin}K"
        btnWbLock.text = if (state.wbLocked) "LOCK" else "FREE"
        setActiveAmber(btnWbLock, state.wbLocked)
    }

    private fun syncRightRailLabels() {
        btnAfMf.text = if (state.autoFocus) "AF" else "MF"
        if (state.autoFocus) setActiveEmerald(btnAfMf, true) else setActiveAmber(btnAfMf, true)
        setActiveAmber(btnAeAf, state.aeAfLocked)
    }

    private fun syncAudioTagUi() {
        val opt = audioOptions.firstOrNull { it.id == activeAudioId }
        if (state.audioMuted) {
            btnAudioSrc.text = "MUTE \u25B4"
            setActiveRed(btnAudioSrc, true)
        } else {
            btnAudioSrc.text = "${opt?.tag ?: "INT"} \u25B4"
            setActiveAmber(btnAudioSrc, true)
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

    // ================= SMALL UI HELPERS =================
    private fun makeHudDrawable(fillHex: String, strokeHex: String, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
            cornerRadius = dp(radiusDp).toFloat()
        }
    }

    private fun makeHudBtn(label: String, activeAmber: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(5), dp(8), dp(5))
            setActiveAmber(this, activeAmber)
            setOnClickListener { onClick() }
        }
    }

    private fun makeToolBtn(label: String, onClick: () -> Unit): TextView {
        return makeHudBtn(label, false, onClick).apply {
            minWidth = dp(48)
            layoutParams = LinearLayout.LayoutParams(dp(50), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(4)
            }
        }
    }

    private fun makeManualCell(title: String, value: String, highlight: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = "$title\n$value"
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setActiveAmber(this, highlight)
            setOnClickListener { onClick() }
        }
    }

    private fun setActiveAmber(tv: TextView, active: Boolean) {
        if (active) {
            tv.background = makeHudDrawable("#38F59E0B", "#CCF59E0B", 7)
            tv.setTextColor(Color.parseColor("#FBBF24"))
        } else {
            tv.background = makeHudDrawable("#C80A0A0D", "#26FFFFFF", 7)
            tv.setTextColor(Color.parseColor("#E4E4E7"))
        }
    }

    private fun setActiveEmerald(tv: TextView, active: Boolean) {
        if (active) {
            tv.background = makeHudDrawable("#3310B981", "#BF10B981", 7)
            tv.setTextColor(Color.parseColor("#34D399"))
        } else {
            tv.background = makeHudDrawable("#C80A0A0D", "#26FFFFFF", 7)
            tv.setTextColor(Color.parseColor("#D4D4D8"))
        }
    }

    private fun setActiveRed(tv: TextView, active: Boolean) {
        if (active) {
            tv.background = makeHudDrawable("#3DEF4444", "#D9EF4444", 7)
            tv.setTextColor(Color.parseColor("#F87171"))
        } else {
            tv.background = makeHudDrawable("#C80A0A0D", "#26FFFFFF", 7)
            tv.setTextColor(Color.parseColor("#D4D4D8"))
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}