package com.cinemarawcam

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.util.Size
import android.content.res.Configuration
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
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
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.MediaStore
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), SensorEventListener {

    companion object {
        private const val REQ_PERMISSIONS = 101
        private const val REQ_EXTERNAL_TREE = 202
        private const val PREFS_NAME = "cinemaraw_prefs_v21"
    }

    private val state = CameraState()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val shutterSteps = listOf(24, 30, 48, 50, 60, 100, 120, 240, 500, 1000)
    private val bitrateOptions = listOf(50, 80, 100, 150, 200)
    private val soundFx = CinemaSoundFx()

    private lateinit var surfaceView: SurfaceView
    private lateinit var gridView: ReferenceGridView
    private lateinit var horizonView: HorizonLevelView
    private lateinit var focusReticleView: FocusReticleView
    private lateinit var histogramView: FujiHistogramView
    private lateinit var vuMeterView: HorizontalVuMeterView
    private lateinit var stillFlashView: View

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
    private var isPortraitLayout = false
    private var recStartMs = 0L
    private var clipCounter = 1
    private var stillCounter = 1
    private var lastTempC = 34
    private var extFreeGbCached: Int? = null

    private var activeSliderKey: String? = null
    private var activePopoverKey: String? = null
    private var activeResTab: ResFormat = ResFormat.UHD_4K
    private var activeExpBitTab10: Boolean = true
    private var audioOptions: List<AudioInputOption> = emptyList()
    private var activeAudioId: String = "int"

    // Main containers
    private lateinit var rootLayout: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var topLeft: LinearLayout
    private lateinit var telemetryPill: LinearLayout
    private lateinit var bottomDock: LinearLayout
    private lateinit var histSlot: FrameLayout
    private lateinit var manualBar: LinearLayout
    private lateinit var audioBar: LinearLayout
    private lateinit var rightWrap: LinearLayout
    private lateinit var recBorderView: View
    private lateinit var txtRecLogBanner: TextView
    private lateinit var txtOgBadge: TextView
    private lateinit var txtAsyncSaveBadge: TextView

    // Top bar views
    private lateinit var btnResFps: TextView
    private lateinit var btnBitrate: TextView
    private lateinit var btnProfile: TextView
    private lateinit var btnLut709: TextView
    private lateinit var btnStorage: TextView
    private lateinit var txtRecDot: TextView
    private lateinit var txtTimecode: TextView
    private lateinit var txtStorageTemp: TextView
    private lateinit var txtDropFrames: TextView

    // Left TOOLS drawer (no arrows, selfie camera margin)
    private lateinit var toolsDrawer: LinearLayout
    private lateinit var btnFc: TextView
    private lateinit var btnZeb: TextView
    private lateinit var btnPeak: TextView
    private lateinit var btnGrid: TextView
    private lateinit var btnLvl: TextView

    // Bottom dock views
    private lateinit var histEdgeBtn: TextView
    private lateinit var histDrawer: LinearLayout
    private lateinit var btnHideHud: TextView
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
    private lateinit var btnAudioSrc: TextView
    private lateinit var txtBattery: TextView

    // Right rail views
    private lateinit var btnAfMf: TextView
    private lateinit var btnRec: FrameLayout
    private lateinit var recInnerDot: View
    private lateinit var btnAeAf: TextView
    private lateinit var galleryBtnFrame: FrameLayout
    private lateinit var galleryThumbImg: ImageView
    private lateinit var galleryCountTv: TextView
    private lateinit var btnStill: TextView

    // Minimal HIDE HUD views
    private lateinit var btnShowHud: TextView
    private lateinit var btnMiniTools: TextView
    private lateinit var miniBottomBar: LinearLayout
    private lateinit var btnMiniShutter: TextView
    private lateinit var btnMiniIso: TextView
    private lateinit var btnMiniLvl: TextView

    // Floating Popovers (ALL sit directly in rootLayout with high Z-order)
    private lateinit var resPopover: LinearLayout
    private lateinit var resTabsRow: LinearLayout
    private lateinit var resFpsRow: LinearLayout

    private lateinit var bitratePopover: LinearLayout
    private lateinit var bitrateHeaderTv: TextView
    private lateinit var bitrateTabsRow: LinearLayout
    private lateinit var bitrateGridRow: LinearLayout
    private lateinit var bitrateHintTv: TextView

    private lateinit var profilePopover: LinearLayout
    private lateinit var storagePopover: LinearLayout
    private lateinit var lensPopover: LinearLayout
    private lateinit var storageSpeedTv: TextView
    private lateinit var storageLimitHintTv: TextView
    private lateinit var btnStorageInt: TextView
    private lateinit var btnStorageExt: TextView
    private lateinit var btnStorageTest: TextView

    // Vertical slider (left of REC) + Sony C.Temp/Filter panel (left of slider)
    private lateinit var vSliderPanel: LinearLayout
    private lateinit var vSliderTitle: TextView
    private lateinit var vSliderVal: TextView
    private lateinit var vSliderControl: VerticalCinemaSliderView

    private lateinit var sonyWbPanel: LinearLayout
    private lateinit var sonyPresetsWrap: LinearLayout
    private lateinit var sonyGridView: SonyWbGridView
    private lateinit var txtSonyAbGm: TextView

    // Audio Popover (- / + precise 1 dB gain)
    private lateinit var audioPopover: LinearLayout
    private lateinit var audioSourceListCol: LinearLayout
    private lateinit var btnAudioMute: TextView
    private lateinit var txtAudioGain: TextView

    private val timecodeTick = object : Runnable {
        override fun run() {
            if (!isRecording) return
            val elapsed = System.currentTimeMillis() - recStartMs
            val totalSec = elapsed / 1000L
            val hh = totalSec / 3600L
            val mm = (totalSec % 3600L) / 60L
            val ss = totalSec % 60L
            val ff = ((elapsed % 1000L) * state.fps) / 1000L
            txtTimecode.text = String.format(Locale.US, "%02d:%02d:%02d:%02d", hh, mm, ss, ff)
            mainHandler.postDelayed(this, 80)
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent == null) return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 80)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val pct = (level * 100) / scale
            lastTempC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 340) / 10

            txtBattery.text = "BAT $pct%"
            txtBattery.setTextColor(
                when {
                    pct <= 20 -> Color.parseColor("#F87171")
                    pct <= 45 -> Color.parseColor("#FBBF24")
                    else -> Color.parseColor("#34D399")
                }
            )
            updateTelemetryStorageTemp()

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

    private fun loadSavedPrefs() {
        val sp = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        state.colorProfile = ColorProfile.values().getOrNull(sp.getInt("profile", 0)) ?: ColorProfile.S_LOG3
        state.resFormat = ResFormat.values().getOrNull(sp.getInt("resFormat", 0)) ?: ResFormat.UHD_4K
        state.fps = sp.getInt("fps", 24)
        if (state.fps !in state.resFormat.fpsOptions) state.fps = state.resFormat.fpsOptions.first()
        state.bitrateMbps = sp.getInt("bitrate", 100).coerceIn(50, 200)
        state.stabMode = StabMode.values().getOrNull(sp.getInt("stab", 0)) ?: StabMode.OFF
        state.kelvin = sp.getInt("kelvin", 5600).coerceIn(2500, 9900)
        state.wbAB = sp.getInt("wbAB", 0).coerceIn(-7, 7)
        state.wbGM = sp.getInt("wbGM", 0).coerceIn(-7, 7)
        state.wbPreset = WbPreset.values().getOrNull(sp.getInt("wbPreset", WbPreset.C_TEMP.ordinal)) ?: WbPreset.C_TEMP
        state.autoWb = (state.wbPreset == WbPreset.AWB)
        state.iso = sp.getInt("iso", 400).coerceIn(100, 3200)
        state.shutterDenom = if (state.lock180) state.fps * 2 else sp.getInt("shutter", 48)

        val savedUri = sp.getString("extUri", null)
        if (!savedUri.isNullOrBlank()) {
            val uri = Uri.parse(savedUri)
            val hasPerm = contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
            if (hasPerm) {
                state.externalTreeUri = savedUri
                state.externalVolumeName = sp.getString("extName", "External Memory") ?: "External Memory"
            }
        }
        activeResTab = state.resFormat
    }

    private fun savePrefs() {
        val sp = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        sp.edit()
            .putInt("profile", state.colorProfile.ordinal)
            .putInt("resFormat", state.resFormat.ordinal)
            .putInt("fps", state.fps)
            .putInt("bitrate", state.bitrateMbps)
            .putInt("stab", state.stabMode.ordinal)
            .putInt("kelvin", state.kelvin)
            .putInt("wbAB", state.wbAB)
            .putInt("wbGM", state.wbGM)
            .putInt("wbPreset", state.wbPreset.ordinal)
            .putInt("iso", state.iso)
            .putInt("shutter", state.shutterDenom)
            .putString("extUri", state.externalTreeUri)
            .putString("extName", state.externalVolumeName)
            .apply()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()
        refreshDisplayRotation()
        loadSavedPrefs()
        state.hardwareSupports10Bit = CinemaRecorder.detectHardware10BitSupport()
        if (!state.hardwareSupports10Bit) {
            state.prefer10Bit = false
            activeExpBitTab10 = false
        }

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        galleryDialog = GalleryDialog(
            context = this,
            externalTreeUriProvider = { state.externalTreeUri?.let { Uri.parse(it) } },
            onItemsChanged = { items ->
                val vidCount = items.count { it.kind == MediaKind.VIDEO }
                val stillCount = items.count { it.kind == MediaKind.STILL }
                clipCounter = (vidCount + 1).coerceAtLeast(clipCounter)
                stillCounter = (stillCount + 1).coerceAtLeast(stillCounter)
                refreshGalleryButton(items)
            }
        )

        cameraController = Camera2Controller(this) { autoIso, autoShutter, autoKelvin ->
            runOnUiThread {
                var changed = false
                if (state.autoExposure) {
                    if (autoIso != null && state.iso != autoIso) {
                        state.iso = autoIso
                        changed = true
                    }
                    if (autoShutter != null && state.shutterDenom != autoShutter) {
                        state.shutterDenom = autoShutter
                        changed = true
                    }
                }
                if ((state.autoWb || state.wbPreset == WbPreset.AWB) && autoKelvin != null && state.kelvin != autoKelvin) {
                    state.kelvin = autoKelvin
                    changed = true
                }
                if (changed) {
                    if (isRecording) {
                        if (state.autoExposure) {
                            btnIso.text = "ISO\nA ${state.iso}"
                            btnShutter.text = "SHUTTER\nA 1/${state.shutterDenom}"
                        }
                    } else {
                        syncManualBarLabels()
                    }
                }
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
            onBitDepthActual = { is10, warnMsg ->
                runOnUiThread {
                    if (!is10 && state.effective10Bit()) {
                        state.hardwareSupports10Bit = false
                        state.prefer10Bit = false
                        activeExpBitTab10 = false
                    } else if (state.resFormat == ResFormat.EXPERIMENTAL) {
                        state.prefer10Bit = is10
                    }
                    if (!warnMsg.isNullOrBlank()) {
                        Toast.makeText(this@MainActivity, warnMsg, Toast.LENGTH_SHORT).show()
                    }
                    syncTopBarLabels()
                    rebuildBitratePopover()
                }
            }
        )

        buildUi()
        isPortraitLayout = (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT)
        applyOrientationLayout(isPortraitLayout)
        setContentView(rootLayout)
        scanAudioDevices()
        syncAllLabels()

        if (hasAllPermissions()) {
            initCameraPipeline()
        } else {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
                REQ_PERMISSIONS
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
            galleryDialog.loadAllItems { items ->
                val vidCount = items.count { it.kind == MediaKind.VIDEO }
                val stillCount = items.count { it.kind == MediaKind.STILL }
                clipCounter = (vidCount + 1).coerceAtLeast(clipCounter)
                stillCounter = (stillCount + 1).coerceAtLeast(stillCounter)
                refreshGalleryButton(items)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        savePrefs()
        isStartingRecording = false
        if (isRecording) {
            stopRecordingSafely()
        }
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

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            toggleRecording()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS && hasAllPermissions()) {
            initCameraPipeline()
            recorder.startAudioMonitor()
        } else {
            Toast.makeText(this, "Se requieren permisos de C\u00E1mara y Micr\u00F3fono", Toast.LENGTH_LONG).show()
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_EXTERNAL_TREE && resultCode == RESULT_OK) {
            val treeUri = data?.data ?: return
            try {
                contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) {}

            state.externalTreeUri = treeUri.toString()
            state.storageMode = StorageMode.EXTERNAL
            state.externalVolumeName = "External Memory"
            savePrefs()
            syncTopBarLabels()
            runExternalSpeedTest(treeUri)
        }
    }

    private fun runExternalSpeedTest(treeUri: Uri) {
        showAsyncStatus("MIDIENDO VELOCIDAD EXT...", "#22D3EE", autoHideMs = 0L)
        ioExecutor.execute {
            ExternalStorageManager.ensureSonyFolders(this, treeUri)
            val freeGb = ExternalStorageManager.getExternalFreeGb(this, treeUri)
            val speed = ExternalStorageManager.benchmarkWriteSpeed(this, treeUri)
            mainHandler.post {
                extFreeGbCached = freeGb
                state.externalSpeedInfo = speed
                if (state.bitrateMbps > state.maxAllowedBitrateMbps()) {
                    state.bitrateMbps = state.maxAllowedBitrateMbps()
                }
                syncTopBarLabels()
                rebuildBitratePopover()
                rebuildStoragePopover()
                updateTelemetryStorageTemp()
                val col = if (speed.isLimiting) "#FBBF24" else "#34D399"
                showAsyncStatus(speed.badgeText, col, autoHideMs = 3600L)
                Toast.makeText(this, speed.detailText, Toast.LENGTH_LONG).show()
            }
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

    // ================= EXCLUSIVE POPOVER / Z-ORDER MANAGER =================
    private fun closeAllFloatingPanels() {
        activePopoverKey = null
        activeSliderKey = null
        if (::resPopover.isInitialized) resPopover.visibility = View.GONE
        if (::bitratePopover.isInitialized) bitratePopover.visibility = View.GONE
        if (::profilePopover.isInitialized) profilePopover.visibility = View.GONE
        if (::storagePopover.isInitialized) storagePopover.visibility = View.GONE
        if (::lensPopover.isInitialized) lensPopover.visibility = View.GONE
        if (::audioPopover.isInitialized) audioPopover.visibility = View.GONE
        if (::toolsDrawer.isInitialized) toolsDrawer.visibility = View.GONE
        if (::vSliderPanel.isInitialized) vSliderPanel.visibility = View.GONE
        if (::sonyWbPanel.isInitialized) sonyWbPanel.visibility = View.GONE
        try { syncToolsLabels() } catch (_: Throwable) {}
        try { syncManualBarLabels() } catch (_: Throwable) {}
    }
    private fun togglePopover(key: String, panel: View, onBeforeOpen: () -> Unit = {}) {
        try {
        if (activePopoverKey == key && panel.visibility == View.VISIBLE) {
            closeAllFloatingPanels()
            return
        }
        closeAllFloatingPanels()
        onBeforeOpen()
        activePopoverKey = key
        panel.visibility = View.VISIBLE
        panel.bringToFront()
        rootLayout.invalidate()
        syncToolsLabels()
        } catch (t: Throwable) {
            Toast.makeText(this, "Error menu: ${t.javaClass.simpleName} - ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showAsyncStatus(msg: String, hexColor: String, autoHideMs: Long) {
        txtAsyncSaveBadge.text = msg
        txtAsyncSaveBadge.setTextColor(Color.parseColor(hexColor))
        txtAsyncSaveBadge.background = makeHudDrawable("#D90A0A0D", hexColor, 8)
        txtAsyncSaveBadge.visibility = View.VISIBLE
        txtAsyncSaveBadge.bringToFront()
        mainHandler.removeCallbacks(hideAsyncBadgeRunnable)
        if (autoHideMs > 0L) {
            mainHandler.postDelayed(hideAsyncBadgeRunnable, autoHideMs)
        }
    }

    private val hideAsyncBadgeRunnable = Runnable {
        txtAsyncSaveBadge.visibility = View.GONE
    }

    // ================= MINIMALIST HIDE HUD (REC STAYS IN EXACT SAME POSITION) =================
    private fun detachView(v: View) {
        (v.parent as? ViewGroup)?.removeView(v)
    }

    private fun applyOrientationLayout(portrait: Boolean) {
        isPortraitLayout = portrait
        closeAllFloatingPanels()

        // Detach reusable controls safely before re-parenting
        listOf(
            topLeft, telemetryPill, btnResFps, btnBitrate, btnProfile, btnLut709, btnStorage, txtBattery,
            histSlot, manualBar, audioBar,
            btnHideHud, btnOis, btnTools, btnLens, txtIris, btnIso, btnShutter, btnLock180, btnWb, btnTint, btnAuto,
            btnAfMf, btnRec, btnAeAf, galleryBtnFrame, btnStill,
            btnShowHud, btnMiniTools, btnMiniShutter, btnMiniIso, btnMiniLvl
        ).forEach { detachView(it) }

        topBar.removeAllViews()
        topLeft.removeAllViews()
        manualBar.removeAllViews()
        bottomDock.removeAllViews()
        rightWrap.removeAllViews()
        miniBottomBar.removeAllViews()

        if (portrait) {
            // ===== VERTICAL 9:16 LAYOUT =====
            topBar.orientation = LinearLayout.VERTICAL
            topBar.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            ).apply { setMargins(dp(10), dp(28), dp(10), 0) }

            val topRow1 = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            telemetryPill.layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { rightMargin = dp(6) }
            txtTimecode.textSize = 12.5f
            txtStorageTemp.textSize = 10.5f
            txtDropFrames.textSize = 10.5f
            topRow1.addView(telemetryPill)
            topRow1.addView(txtBattery, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)))

            val topRow2Scroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(6)
                }
            }
            topLeft.orientation = LinearLayout.HORIZONTAL
            topLeft.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            listOf(btnResFps, btnBitrate, btnProfile, btnLut709, btnStorage).forEach {
                topLeft.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = dp(5)
                })
            }
            topRow2Scroll.addView(topLeft)

            topBar.addView(topRow1)
            topBar.addView(topRow2Scroll)

            // Right rail hidden in portrait (controls move into bottom deck)
            rightWrap.visibility = View.GONE

            // Bottom deck: Floating LUMA + Audio | Row 1 Utilities | Row 2 Manual Bar | Row 3 Gallery + REC + STILL
            bottomDock.orientation = LinearLayout.VERTICAL
            bottomDock.gravity = Gravity.BOTTOM
            bottomDock.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply { setMargins(dp(8), 0, dp(8), dp(12)) }

            val widgetsRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            }
            widgetsRow.addView(histSlot)
            widgetsRow.addView(makeSpacer(1f))
            widgetsRow.addView(audioBar)

            val utilRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(6)
                }
            }
            listOf(btnHideHud, btnOis, btnTools, btnAfMf, btnAeAf).forEachIndexed { idx, v ->
                utilRow.addView(v, LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                    if (idx < 4) rightMargin = dp(4)
                })
            }

            val manualScroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                }
            }
            val pManual = listOf(btnLens, txtIris, btnIso, btnShutter, btnLock180, btnWb, btnTint, btnAuto)
            pManual.forEachIndexed { idx, v ->
                manualBar.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx < pManual.lastIndex) rightMargin = dp(4)
                })
            }
            manualScroll.addView(manualBar)

            val captureRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            galleryBtnFrame.layoutParams = LinearLayout.LayoutParams(dp(54), dp(50))
            btnRec.layoutParams = LinearLayout.LayoutParams(dp(72), dp(72))
            btnStill.layoutParams = LinearLayout.LayoutParams(dp(64), dp(42))
            captureRow.addView(galleryBtnFrame)
            captureRow.addView(makeSpacer(1f))
            captureRow.addView(btnRec)
            captureRow.addView(makeSpacer(1f))
            captureRow.addView(btnStill)

            bottomDock.addView(widgetsRow)
            bottomDock.addView(utilRow)
            bottomDock.addView(manualScroll)
            bottomDock.addView(captureRow)

            // Minimal HIDE HUD bottom bar in portrait (Row: SHOW HUD, TOOLS, ISO, SHUTTER, LVL)
            miniBottomBar.orientation = LinearLayout.VERTICAL
            miniBottomBar.gravity = Gravity.CENTER_HORIZONTAL
            miniBottomBar.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply { setMargins(dp(8), 0, dp(8), dp(12)) }
        } else {
            // ===== HORIZONTAL 16:9 LAYOUT (Original) =====
            topBar.orientation = LinearLayout.HORIZONTAL
            topBar.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            ).apply { setMargins(dp(10), dp(8), dp(10), 0) }

            topLeft.orientation = LinearLayout.HORIZONTAL
            topLeft.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            listOf(btnResFps, btnBitrate, btnProfile, btnLut709, btnStorage, txtBattery).forEach {
                topLeft.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = dp(4)
                })
            }
            telemetryPill.layoutParams = LinearLayout.LayoutParams(dp(316), dp(44))
            txtTimecode.textSize = 14.5f
            txtStorageTemp.textSize = 12f
            txtDropFrames.textSize = 12f
            topBar.addView(topLeft)
            topBar.addView(telemetryPill)

            val hManual = listOf(btnHideHud, btnOis, btnTools, btnLens, txtIris, btnIso, btnShutter, btnLock180, btnWb, btnTint, btnAuto)
            hManual.forEachIndexed { idx, v ->
                manualBar.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx < hManual.lastIndex) rightMargin = dp(2)
                })
            }

            bottomDock.orientation = LinearLayout.HORIZONTAL
            bottomDock.gravity = Gravity.BOTTOM or Gravity.CENTER_VERTICAL
            bottomDock.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply { setMargins(dp(8), 0, dp(8), dp(8)) }
            bottomDock.addView(histSlot)
            bottomDock.addView(makeSpacer(1f))
            bottomDock.addView(manualBar)
            bottomDock.addView(makeSpacer(1f))
            bottomDock.addView(audioBar)

            rightWrap.visibility = View.VISIBLE
            btnAfMf.layoutParams = LinearLayout.LayoutParams(dp(56), dp(36)).apply { bottomMargin = dp(5) }
            btnRec.layoutParams = LinearLayout.LayoutParams(dp(66), dp(66)).apply { topMargin = dp(5); bottomMargin = dp(5) }
            btnAeAf.layoutParams = LinearLayout.LayoutParams(dp(56), dp(36)).apply { topMargin = dp(5) }
            galleryBtnFrame.layoutParams = LinearLayout.LayoutParams(dp(52), dp(46)).apply { topMargin = dp(5) }
            btnStill.layoutParams = LinearLayout.LayoutParams(dp(56), dp(36)).apply { topMargin = dp(5) }
            rightWrap.addView(btnAfMf)
            rightWrap.addView(btnRec)
            rightWrap.addView(btnAeAf)
            rightWrap.addView(galleryBtnFrame)
            rightWrap.addView(btnStill)

            btnShowHud.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply { topMargin = dp(10); rightMargin = dp(12) }
            rootLayout.addView(btnShowHud)

            btnMiniTools.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START
            ).apply { leftMargin = dp(48); bottomMargin = dp(12) }
            rootLayout.addView(btnMiniTools)

            miniBottomBar.orientation = LinearLayout.HORIZONTAL
            miniBottomBar.gravity = Gravity.CENTER_VERTICAL
            miniBottomBar.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(10) }
            miniBottomBar.addView(btnMiniShutter, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(4) })
            miniBottomBar.addView(btnMiniIso, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(4) })
            miniBottomBar.addView(btnMiniLvl)
        }

        setHudHidden(isHudHidden)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isRecording || isStartingRecording) return
        refreshDisplayRotation()
        val nowPortrait = (newConfig.orientation == Configuration.ORIENTATION_PORTRAIT)
        if (nowPortrait != isPortraitLayout) {
            applyOrientationLayout(nowPortrait)
        }
    }

    private fun setHudHidden(hidden: Boolean) {
        isHudHidden = hidden
        closeAllFloatingPanels()

        if (isPortraitLayout) {
            if (hidden) {
                // Portrait HIDE HUD: solo timecode arriba, fila (SHOW HUD, TOOLS, ISO, SHUTTER, LVL) + REC centrado abajo
                topBar.visibility = View.VISIBLE
                if (topBar.childCount > 1) topBar.getChildAt(1).visibility = View.GONE
                txtBattery.visibility = View.GONE
                txtStorageTemp.visibility = View.GONE
                txtDropFrames.visibility = View.GONE
                telemetryPill.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34))
                (telemetryPill.parent as? LinearLayout)?.gravity = Gravity.CENTER_HORIZONTAL

                bottomDock.visibility = View.GONE
                txtRecLogBanner.visibility = View.GONE
                txtOgBadge.visibility = View.GONE

                miniBottomBar.removeAllViews()
                listOf(btnShowHud, btnMiniTools, btnMiniIso, btnMiniShutter, btnMiniLvl, btnRec).forEach { detachView(it) }

                val rowBtns = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(10)
                    }
                }
                btnShowHud.visibility = View.VISIBLE
                btnMiniTools.visibility = View.VISIBLE
                listOf(btnShowHud, btnMiniTools, btnMiniIso, btnMiniShutter, btnMiniLvl).forEachIndexed { idx, v ->
                    rowBtns.addView(v, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                        if (idx < 4) rightMargin = dp(4)
                    })
                }
                val recHolder = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                }
                btnRec.layoutParams = LinearLayout.LayoutParams(dp(72), dp(72))
                recHolder.addView(btnRec)

                miniBottomBar.addView(rowBtns)
                miniBottomBar.addView(recHolder)
                miniBottomBar.visibility = View.VISIBLE
                miniBottomBar.bringToFront()
            } else {
                // Restore full Portrait HUD
                miniBottomBar.visibility = View.GONE
                miniBottomBar.removeAllViews()
                btnShowHud.visibility = View.GONE
                btnMiniTools.visibility = View.GONE

                txtBattery.visibility = View.VISIBLE
                txtStorageTemp.visibility = View.VISIBLE
                txtDropFrames.visibility = View.VISIBLE
                if (topBar.childCount > 1) topBar.getChildAt(1).visibility = View.VISIBLE
                telemetryPill.layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { rightMargin = dp(6) }
                (telemetryPill.parent as? LinearLayout)?.gravity = Gravity.CENTER_VERTICAL

                // Return btnRec to bottomDock captureRow if detached
                if (bottomDock.childCount >= 4) {
                    val capRow = bottomDock.getChildAt(3) as? LinearLayout
                    if (capRow != null && btnRec.parent !== capRow) {
                        detachView(btnRec)
                        btnRec.layoutParams = LinearLayout.LayoutParams(dp(72), dp(72))
                        capRow.addView(btnRec, 2.coerceAtMost(capRow.childCount))
                    }
                }
                topBar.visibility = View.VISIBLE
                bottomDock.visibility = View.VISIBLE
                syncTopBarLabels()
            }
        } else {
            if (hidden) {
                topBar.visibility = View.GONE
                bottomDock.visibility = View.GONE
                txtRecLogBanner.visibility = View.GONE
                txtOgBadge.visibility = View.GONE

                btnAfMf.visibility = View.INVISIBLE
                btnAeAf.visibility = View.INVISIBLE
                galleryBtnFrame.visibility = View.INVISIBLE
                btnStill.visibility = View.INVISIBLE

                btnShowHud.visibility = View.VISIBLE
                btnMiniTools.visibility = View.VISIBLE
                miniBottomBar.visibility = View.VISIBLE
                btnShowHud.bringToFront()
                btnMiniTools.bringToFront()
                miniBottomBar.bringToFront()
            } else {
                btnShowHud.visibility = View.GONE
                btnMiniTools.visibility = View.GONE
                miniBottomBar.visibility = View.GONE

                topBar.visibility = View.VISIBLE
                bottomDock.visibility = View.VISIBLE
                btnAfMf.visibility = View.VISIBLE
                btnAeAf.visibility = View.VISIBLE
                galleryBtnFrame.visibility = View.VISIBLE
                btnStill.visibility = View.VISIBLE
                syncTopBarLabels()
            }
        }
        syncToolsLabels()
        syncManualBarLabels()
    }

    // ================= RECORDING START / FAST ASYNC STOP =================
    private fun toggleRecording() {
        if (isStartingRecording) return
        if (!isRecording) {
            if (state.storageMode == StorageMode.EXTERNAL && state.externalTreeUri.isNullOrBlank()) {
                Toast.makeText(this, "Selecciona primero tu carpeta de External Memory", Toast.LENGTH_SHORT).show()
                togglePopover("STORAGE", storagePopover) { rebuildStoragePopover() }
                return
            }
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

    private fun lockCurrentOrientationForRec() {
        refreshDisplayRotation()
        requestedOrientation = when (cachedDisplayRotationDeg) {
            0 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            180 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            270 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
    }

    private fun unlockOrientationAfterRec() {
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
    }

    private fun beginActualRecording() {
        lockCurrentOrientationForRec()
        val recDisplayDeg = cachedDisplayRotationDeg
        val recIsPortrait = (recDisplayDeg == 0 || recDisplayDeg == 180)
        val baseSize = cameraController.currentVideoSize
        val targetSize = if (recIsPortrait) Size(baseSize.height, baseSize.width) else baseSize

        val fileName = ClipNaming.buildFileName(clipCounter, state.colorProfile, state.resFormat)
        val encSurface = recorder.startRecording(
            targetSize,
            state,
            fileName,
            cameraController.activeLens()
        )
        if (encSurface == null) {
            unlockOrientationAfterRec()
            Toast.makeText(this, "No se pudo iniciar la grabaci\u00F3n", Toast.LENGTH_SHORT).show()
            return
        }
        isRecording = true
        recStartMs = System.currentTimeMillis()
        txtDropFrames.text = "0 DF"
        txtDropFrames.setTextColor(Color.parseColor("#34D399"))
        txtRecDot.setTextColor(Color.parseColor("#EF4444"))
        glRenderer.attachEncoderSurface(
            encSurface,
            targetSize.width,
            targetSize.height,
            recDisplayDeg
        ) { tsNs ->
            recorder.onVideoFrameRendered(tsNs)
        }
        recBorderView.visibility = View.VISIBLE
        (recInnerDot.background as? GradientDrawable)?.cornerRadius = dp(7).toFloat()
        recInnerDot.layoutParams = FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER)
        mainHandler.post(timecodeTick)
    }

    private fun stopRecordingSafely() {
        if (!isRecording) return
        isRecording = false
        unlockOrientationAfterRec()
        mainHandler.removeCallbacks(timecodeTick)
        glRenderer.detachEncoderSurface()
        soundFx.playRecStop()
        clipCounter++
        recBorderView.visibility = View.GONE
        txtRecDot.setTextColor(Color.parseColor("#52525B"))
        (recInnerDot.background as? GradientDrawable)?.cornerRadius = dp(24).toFloat()
        recInnerDot.layoutParams = FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER)
        txtTimecode.text = "00:00:00:00"

        recorder.stopRecordingAsync(
            onFinalizing = {
                if (state.storageMode == StorageMode.EXTERNAL) {
                    showAsyncStatus("FINALIZANDO EXT...", "#22D3EE", autoHideMs = 0L)
                }
            },
            onFinished = { savedUri, wasExt, xmlOk ->
                if (savedUri != null) {
                    if (wasExt) {
                        val tag = if (xmlOk) "\u2713 EXT + XML GUARDADO" else "\u2713 EXT GUARDADO"
                        showAsyncStatus(tag, "#34D399", autoHideMs = 2400L)
                    }
                } else {
                    showAsyncStatus("! ERROR AL GUARDAR", "#F87171", autoHideMs = 2600L)
                }
                galleryDialog.loadAllItems { items -> refreshGalleryButton(items) }
            }
        )
    }

    // ================= STILL PNG CAPTURE =================
    private fun captureStillPng() {
        if (!isGlReady) return
        if (!isRecording) {
            soundFx.playAnalogShutter()
        }
        // Subtle shutter flash feedback
        stillFlashView.alpha = 0.65f
        stillFlashView.visibility = View.VISIBLE
        stillFlashView.animate().alpha(0f).setDuration(180L).withEndAction {
            stillFlashView.visibility = View.GONE
        }.start()

        val stillName = ClipNaming.buildStillName(stillCounter, state.colorProfile)
        stillCounter++
        val isExt = (state.storageMode == StorageMode.EXTERNAL && !state.externalTreeUri.isNullOrBlank())
        val treeUri = if (isExt) Uri.parse(state.externalTreeUri) else null

        glRenderer.captureStill { bmp ->
            if (bmp == null) {
                runOnUiThread { Toast.makeText(this, "Error capturando STILL", Toast.LENGTH_SHORT).show() }
                return@captureStill
            }
            ioExecutor.execute {
                val saved = if (isExt && treeUri != null) {
                    ExternalStorageManager.saveExternalStillPng(this, treeUri, stillName, bmp) != null
                } else {
                    saveInternalStillPng(stillName, bmp)
                }
                bmp.recycle()
                mainHandler.post {
                    if (saved) {
                        val dest = if (isExt) "EXT \u00B7 DCIM/$stillName" else "INT \u00B7 $stillName"
                        showAsyncStatus("\u2713 PNG: $dest", "#22D3EE", autoHideMs = 2200L)
                        galleryDialog.loadAllItems { items -> refreshGalleryButton(items) }
                    } else {
                        Toast.makeText(this, "No se pudo guardar el STILL PNG", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun saveInternalStillPng(fileName: String, bmp: Bitmap): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val relPath = "${Environment.DIRECTORY_DCIM}/CinemaRawCam/Stills"
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, relPath)
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
                contentResolver.openOutputStream(uri)?.use { os ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, os)
                    os.flush()
                }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                true
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                    "CinemaRawCam/Stills"
                ).apply { mkdirs() }
                FileOutputStream(File(dir, fileName)).use { fos ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
                    fos.flush()
                }
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    // ================= SENSOR (HORIZON LEVEL) =================
    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type != Sensor.TYPE_ACCELEROMETER || !state.horizonLevel) return
        val ax = event.values[0]
        val ay = event.values[1]
        val orientOffset = when (cachedDisplayRotationDeg) {
            0 -> 0f
            180 -> 180f
            270 -> 90f
            else -> -90f
        }
        val deg = Math.toDegrees(atan2(ax.toDouble(), ay.toDouble())).toFloat() + orientOffset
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
            item.minimumHeight = dp(42)
            item.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(5) }
            audioSourceListCol.addView(item)
        }
    }

    private fun makeSpacer(weight: Float): View {
        return View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, weight)
        }
    }

    // ================= UI BUILDER =================
    private fun buildUi() {
        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        // 1. Live OpenGL Viewfinder + Tap Outside to Dismiss + Touch-to-Focus
        surfaceView = SurfaceView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnTouchListener { v, ev ->
                if (ev.action == MotionEvent.ACTION_UP) {
                    val hadOpenPanel = (activePopoverKey != null || activeSliderKey != null || toolsDrawer.visibility == View.VISIBLE)
                    if (hadOpenPanel) {
                        closeAllFloatingPanels()
                        return@setOnTouchListener true
                    }
                    if (!isHudHidden && state.autoFocus && !state.aeAfLocked) {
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

        // 2. Overlays: Grid, Horizon, Focus Reticle, Still Flash, Rec Border
        gridView = ReferenceGridView(this)
        rootLayout.addView(gridView)

        horizonView = HorizonLevelView(this).apply { visibility = View.GONE }
        rootLayout.addView(horizonView)

        focusReticleView = FocusReticleView(this)
        rootLayout.addView(focusReticleView)

        stillFlashView = View(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        rootLayout.addView(stillFlashView)

        recBorderView = View(this).apply {
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(dp(3), Color.parseColor("#DC2626"))
            }
        }
        rootLayout.addView(recBorderView)

        // 3. Banners (LUT 709 banner, Open Gate badge, Async Save / Speed status pill)
        txtRecLogBanner = TextView(this).apply {
            visibility = View.GONE
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#67E8F9"))
            setPadding(dp(11), dp(4), dp(11), dp(4))
            background = makeHudDrawable("#4006B6D4", "#9922D3EE", 18)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = dp(56) }
        }
        rootLayout.addView(txtRecLogBanner)

        txtOgBadge = TextView(this).apply {
            text = "OPEN GATE 4:3"
            visibility = View.GONE
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#67E8F9"))
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = makeHudDrawable("#CC0A0A0D", "#8822D3EE", 6)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply { rightMargin = dp(10); topMargin = dp(58) }
        }
        rootLayout.addView(txtOgBadge)

        txtAsyncSaveBadge = TextView(this).apply {
            visibility = View.GONE
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            elevation = dp(36).toFloat()
            translationZ = dp(36).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = dp(56) }
        }
        rootLayout.addView(txtAsyncSaveBadge)

        // 4. TOP BAR (Left: Res, Bitrate, Profile, 709, STORAGE | Right: FIXED-WIDTH Large Telemetry)
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            ).apply { setMargins(dp(10), dp(8), dp(10), 0) }
        }

        topLeft = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        btnResFps = makeTopHudBtn("4K \u00B7 24 \u25BE", false) {
            if (isRecording || isStartingRecording) return@makeTopHudBtn
            togglePopover("RES", resPopover) { rebuildResPopover() }
        }
        btnBitrate = makeTopHudBtn("10b \u00B7 100M \u25BE", false) {
            if (isRecording || isStartingRecording) return@makeTopHudBtn
            togglePopover("BIT", bitratePopover) { rebuildBitratePopover() }
        }
        btnProfile = makeTopHudBtn("S-LOG3 \u25BE", true) {
            togglePopover("PROF", profilePopover) { rebuildProfilePopover() }
        }
        btnLut709 = makeTopHudBtn("709", false) {
            if (state.colorProfile != ColorProfile.REC_709) {
                state.lut709 = !state.lut709
                syncTopBarLabels()
            }
        }
        // SAVE TO button (elongated) directly to the RIGHT of 709 + BATTERY right next to it
        btnStorage = makeTopHudBtn("SAVE TO: INT \u25BE", false) {
            if (isRecording || isStartingRecording) return@makeTopHudBtn
            togglePopover("STORAGE", storagePopover) { rebuildStoragePopover() }
        }.apply {
            minimumWidth = dp(112)
            setPadding(dp(10), dp(7), dp(10), dp(7))
        }

        txtBattery = TextView(this).apply {
            text = "BAT 84%"
            textSize = 10.5f
            isSingleLine = true
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            minimumHeight = dp(38)
            setTextColor(Color.parseColor("#34D399"))
            setPadding(dp(9), dp(7), dp(9), dp(7))
            background = makeHudDrawable("#C80A0A0D", "#26FFFFFF", 8)
        }

        listOf(btnResFps, btnBitrate, btnProfile, btnLut709, btnStorage, txtBattery).forEach {
            it.isSingleLine = true
            topLeft.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(4)
            })
        }

        // Fixed-width, larger Telemetry Pill (REC Timecode + Storage/Temp + Drop Frames)
        telemetryPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = makeHudDrawable("#DC0A0A0D", "#5522D3EE", 9)
            layoutParams = LinearLayout.LayoutParams(dp(316), dp(44))
        }
        txtRecDot = TextView(this).apply {
            text = "\u25CF "
            textSize = 13.5f
            setTextColor(Color.parseColor("#52525B"))
        }
        txtTimecode = TextView(this).apply {
            text = "00:00:00:00"
            minWidth = dp(96)
            textSize = 14.5f
            isSingleLine = true
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        txtStorageTemp = TextView(this).apply {
            text = " | 128GB | 34\u00B0C"
            textSize = 12f
            isSingleLine = true
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#E4E4E7"))
        }
        txtDropFrames = TextView(this).apply {
            text = "0 DF"
            textSize = 12f
            isSingleLine = true
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#34D399"))
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = makeHudDrawable("#2410B981", "#6610B981", 5)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(7)
            }
        }
        telemetryPill.addView(txtRecDot)
        telemetryPill.addView(txtTimecode)
        telemetryPill.addView(txtStorageTemp)
        telemetryPill.addView(txtDropFrames)

        topBar.addView(topLeft)
        topBar.addView(telemetryPill)
        rootLayout.addView(topBar)

        // 5. UNIFIED BOTTOM DOCK (Histogram | Manual Bar [HIDE, OIS, TOOLS, LENS, IRIS, ISO, SHUTTER, 180, WB, TINT, AUTO] | Audio | BATTERY)
        bottomDock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM or Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply { setMargins(dp(8), 0, dp(8), dp(8)) }
        }

        histSlot = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        histEdgeBtn = TextView(this).apply {
            text = "HIST\n\u203A"
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#22D3EE"))
            visibility = View.GONE
            minimumHeight = dp(50)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = makeHudDrawable("#CC0A0A0D", "#4422D3EE", 9)
            setOnClickListener {
                histEdgeBtn.visibility = View.GONE
                histDrawer.visibility = View.VISIBLE
                isHistogramVisible = true
            }
        }
        histDrawer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        histogramView = FujiHistogramView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(82), dp(50))
        }
        val btnCollapseHist = TextView(this).apply {
            text = "\u2039"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            minimumWidth = dp(20)
            minimumHeight = dp(50)
            setPadding(dp(4), dp(8), dp(4), dp(8))
            background = makeHudDrawable("#40000000", "#22FFFFFF", 6)
            setOnClickListener {
                histDrawer.visibility = View.GONE
                histEdgeBtn.visibility = View.VISIBLE
                isHistogramVisible = false
            }
        }
        histDrawer.addView(histogramView)
        histDrawer.addView(btnCollapseHist)
        histSlot.addView(histDrawer)
        histSlot.addView(histEdgeBtn)

        manualBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = makeHudDrawable("#D00A0A0D", "#33FFFFFF", 11)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // HIDE HUD on the LEFT of OIS!
        btnHideHud = makeManualCell("HIDE", "HUD", false) {
            setHudHidden(true)
        }
        // OIS on the LEFT of TOOLS!
        btnOis = makeManualCell("OIS", "OFF", false) {
            val modes = StabMode.values()
            state.stabMode = modes[(state.stabMode.ordinal + 1) % modes.size]
            cameraController.updateRepeatingRequest(state)
            syncManualBarLabels()
        }
        btnTools = makeManualCell("TOOLS", "\u25B4", false) {
            togglePopover("TOOLS", toolsDrawer) {
                btnFc.visibility = View.VISIBLE
            }
        }
        btnLens = makeManualCell("LENS", "1x", true) {
            if (isRecording || isStartingRecording || !isGlReady) return@makeManualCell
            try {
                val pop = ensureLensPopover()
                togglePopover("LENS", pop) { rebuildLensPopover() }
            } catch (t: Throwable) {
                Toast.makeText(
                    this@MainActivity,
                    "Error LENS: ${t.javaClass.simpleName} - ${t.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        txtIris = makeManualCell("IRIS", "f/1.88", false) {}
        btnIso = makeManualCell("ISO", "400", false) {
            if (state.autoExposure) {
                state.autoExposure = false
                cameraController.updateRepeatingRequest(state)
                syncManualBarLabels()
            }
            openVerticalControl("ISO")
        }
        btnShutter = makeManualCell("SHUTTER", "1/48", false) {
            if (state.autoExposure) {
                state.autoExposure = false
                cameraController.updateRepeatingRequest(state)
                syncManualBarLabels()
            }
            openVerticalControl("SHUTTER")
        }
        btnLock180 = makeManualPill("180\u00B0", true) {
            state.autoExposure = false
            state.lock180 = !state.lock180
            if (state.lock180) state.shutterDenom = state.fps * 2
            cameraController.updateRepeatingRequest(state)
            syncManualBarLabels()
        }
        btnWb = makeManualCell("WB", "5600K", false) {
            if (state.autoWb || state.wbPreset == WbPreset.AWB) {
                state.autoWb = false
                state.wbPreset = WbPreset.C_TEMP
                cameraController.updateRepeatingRequest(state)
                syncManualBarLabels()
            }
            openVerticalControl("WB")
        }
        btnTint = makeManualCell("TINT", "0", false) {
            if (state.autoWb || state.wbPreset == WbPreset.AWB) {
                state.autoWb = false
                state.wbPreset = WbPreset.C_TEMP
                cameraController.updateRepeatingRequest(state)
                syncManualBarLabels()
            }
            openVerticalControl("TINT")
        }
        // AUTO right next to TINT!
        btnAuto = makeManualPill("AUTO", false) {
            val enableAuto = !(state.autoExposure && state.autoWb)
            state.autoExposure = enableAuto
            state.autoWb = enableAuto
            if (enableAuto) {
                state.lock180 = false
                state.wbPreset = WbPreset.AWB
                closeAllFloatingPanels()
            } else {
                state.wbPreset = WbPreset.C_TEMP
            }
            cameraController.updateRepeatingRequest(state)
            syncManualBarLabels()
        }

        val manualControls = listOf(
            btnHideHud, btnOis, btnTools, btnLens, txtIris,
            btnIso, btnShutter, btnLock180, btnWb, btnTint, btnAuto
        )
        manualControls.forEachIndexed { idx, v ->
            manualBar.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (idx < manualControls.lastIndex) rightMargin = dp(2)
            })
        }

        audioBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), dp(4), dp(5), dp(4))
            background = makeHudDrawable("#D00A0A0D", "#33FFFFFF", 10)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        vuMeterView = HorizontalVuMeterView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(42))
        }
        btnAudioSrc = makeHudBtn("INT\u25B4", true) {
            togglePopover("AUDIO", audioPopover) { scanAudioDevices() }
        }.apply {
            textSize = 10f
            minimumHeight = dp(42)
            minimumWidth = dp(46)
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        audioBar.addView(vuMeterView)
        audioBar.addView(btnAudioSrc)

        bottomDock.addView(histSlot)
        bottomDock.addView(makeSpacer(1f))
        bottomDock.addView(manualBar)
        bottomDock.addView(makeSpacer(1f))
        bottomDock.addView(audioBar)
        rootLayout.addView(bottomDock)

        // 6. RIGHT RAIL (AF, REC [locked position], AE/AF, Gallery, STILL)
        rightWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL
            ).apply { rightMargin = dp(8); bottomMargin = dp(18) }
        }

        btnAfMf = makeRightRailBtn("AF") {
            state.autoFocus = !state.autoFocus
            if (state.autoFocus) {
                state.mfPeakingAssist = false
                if (activeSliderKey == "MF") closeAllFloatingPanels()
                cameraController.clearTapFocus(state)
            } else {
                cameraController.updateRepeatingRequest(state)
                openVerticalControl("MF")
            }
            syncRightRailLabels()
        }

        btnRec = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(66), dp(66)).apply {
                topMargin = dp(5); bottomMargin = dp(5)
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#80000000"))
                cornerRadius = dp(33).toFloat()
                setStroke(dp(2), Color.parseColor("#E4E4E7"))
            }
            setOnClickListener { toggleRecording() }
        }
        recInnerDot = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#DC2626"))
                cornerRadius = dp(24).toFloat()
            }
        }
        btnRec.addView(recInnerDot)

        btnAeAf = makeRightRailBtn("AE/AF") {
            state.aeAfLocked = !state.aeAfLocked
            cameraController.updateRepeatingRequest(state)
            syncRightRailLabels()
        }

        galleryBtnFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(46)).apply { topMargin = dp(5) }
            background = makeHudDrawable("#CC18181B", "#5522D3EE", 9)
            clipToOutline = true
            setOnClickListener {
                try {
                    closeAllFloatingPanels()
                    galleryDialog.show(MediaKind.VIDEO)
                } catch (t: Throwable) {
                    Toast.makeText(
                        this@MainActivity,
                        "Error galer\u00EDa: ${t.javaClass.simpleName} - ${t.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        galleryThumbImg = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        galleryCountTv = TextView(this).apply {
            text = "0"
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#22D3EE"))
            setBackgroundColor(Color.parseColor("#C0000000"))
            setPadding(dp(4), dp(1), dp(4), dp(1))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            )
        }
        galleryBtnFrame.addView(galleryThumbImg)
        galleryBtnFrame.addView(galleryCountTv)

        // STILL PNG button right below Gallery!
        btnStill = TextView(this).apply {
            text = "STILL"
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(36)).apply { topMargin = dp(5) }
            setActiveCyan(this, false)
            setOnClickListener { captureStillPng() }
        }

        rightWrap.addView(btnAfMf)
        rightWrap.addView(btnRec)
        rightWrap.addView(btnAeAf)
        rightWrap.addView(galleryBtnFrame)
        rightWrap.addView(btnStill)
        rootLayout.addView(rightWrap)

        // 7. MINIMAL HIDE HUD CONTROLS
        btnShowHud = TextView(this).apply {
            text = "SHOW HUD"
            visibility = View.GONE
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            minimumHeight = dp(38)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setActiveCyan(this, true)
            elevation = dp(20).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply { topMargin = dp(10); rightMargin = dp(12) }
            setOnClickListener { setHudHidden(false) }
        }
        rootLayout.addView(btnShowHud)

        btnMiniTools = TextView(this).apply {
            text = "TOOLS"
            visibility = View.GONE
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            minimumHeight = dp(38)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            setActiveCyan(this, false)
            elevation = dp(20).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START
            ).apply { leftMargin = dp(48); bottomMargin = dp(12) }
            setOnClickListener {
                togglePopover("TOOLS", toolsDrawer) {
                    // In HIDE HUD mode show only PEAK, ZEB, GRID, LVL (hide FC)
                    btnFc.visibility = View.GONE
                }
            }
        }
        rootLayout.addView(btnMiniTools)

        miniBottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            elevation = dp(20).toFloat()
            setPadding(dp(6), dp(4), dp(6), dp(4))
            background = makeHudDrawable("#CC0A0A0D", "#4422D3EE", 10)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(10) }
        }
        btnMiniShutter = makeManualCell("SHUTTER", "1/48", false) {
            state.autoExposure = false
            openVerticalControl("SHUTTER")
        }
        btnMiniIso = makeManualCell("ISO", "400", false) {
            state.autoExposure = false
            openVerticalControl("ISO")
        }
        btnMiniLvl = makeManualPill("LVL", false) {
            state.horizonLevel = !state.horizonLevel
            horizonView.visibility = if (state.horizonLevel) View.VISIBLE else View.GONE
            syncToolsLabels()
        }
        miniBottomBar.addView(btnMiniShutter, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(4) })
        miniBottomBar.addView(btnMiniIso, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(4) })
        miniBottomBar.addView(btnMiniLvl)
        rootLayout.addView(miniBottomBar)

        // 8. FLOATING PANELS & DRAWERS (ALWAYS ON TOP)
        buildToolsDrawer()
        buildResPopover()
        buildBitratePopover()
        buildProfilePopover()
        buildStoragePopover()
        buildVerticalSliderAndSonyWb()
        buildAudioPopover()
        buildLensPopover()
    }

    private fun buildToolsDrawer() {
        toolsDrawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            elevation = dp(32).toFloat()
            translationZ = dp(32).toFloat()
            setPadding(dp(7), dp(7), dp(7), dp(7))
            background = makeHudDrawable("#F00A0A0D", "#6622D3EE", 12)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.CENTER_VERTICAL
            ).apply { leftMargin = dp(48) } // Margin for selfie punch-hole camera
        }
        btnFc = makeVerticalToolBtn("FC") {
            state.falseColor = !state.falseColor
            syncToolsLabels()
        }
        btnZeb = makeVerticalToolBtn("ZEB") {
            state.zebraMode = (state.zebraMode + 1) % 3
            syncToolsLabels()
        }
        btnPeak = makeVerticalToolBtn("PEAK") {
            state.focusPeaking = !state.focusPeaking
            syncToolsLabels()
        }
        btnGrid = makeVerticalToolBtn("GRID") {
            val all = GridMode.values()
            state.gridMode = all[(state.gridMode.ordinal + 1) % all.size]
            gridView.setGrid(state.gridMode)
            syncToolsLabels()
        }
        btnLvl = makeVerticalToolBtn("LVL") {
            state.horizonLevel = !state.horizonLevel
            horizonView.visibility = if (state.horizonLevel) View.VISIBLE else View.GONE
            syncToolsLabels()
        }
        listOf(btnFc, btnZeb, btnPeak, btnGrid, btnLvl).forEach { toolsDrawer.addView(it) }
        rootLayout.addView(toolsDrawer)
    }

    private fun buildResPopover() {
        resPopover = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            elevation = dp(34).toFloat()
            translationZ = dp(34).toFloat()
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = makeHudDrawable("#F50A0A0D", "#7722D3EE", 12)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply { leftMargin = dp(10); topMargin = dp(56) }
        }
        resTabsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        resFpsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        resPopover.addView(resTabsRow)
        resPopover.addView(resFpsRow)
        rootLayout.addView(resPopover)
    }

    private fun rebuildResPopover() {
        resTabsRow.removeAllViews()
        resFpsRow.removeAllViews()
        for (fmt in ResFormat.values()) {
            val isTab = (fmt == activeResTab)
            val tabBtn = makeHudBtn(fmt.shortLabel, isTab) {
                activeResTab = fmt
                rebuildResPopover()
            }.apply {
                minimumWidth = dp(56)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = dp(5)
                }
            }
            resTabsRow.addView(tabBtn)
        }

        for (fps in activeResTab.fpsOptions) {
            val selected = (state.resFormat == activeResTab && state.fps == fps)
            val lbl = if (activeResTab == ResFormat.EXPERIMENTAL && fps > 60) "${fps}p (8b)" else "$fps fps"
            val fpsBtn = makeHudBtn(lbl, selected) {
                val fmtChanged = state.resFormat != activeResTab
                state.resFormat = activeResTab
                state.fps = fps
                if (!state.hardwareSupports10Bit || (state.resFormat == ResFormat.EXPERIMENTAL && fps > 60)) {
                    state.prefer10Bit = false
                    activeExpBitTab10 = false
                } else if (state.resFormat != ResFormat.EXPERIMENTAL) {
                    state.prefer10Bit = true
                    activeExpBitTab10 = true
                }
                if (state.lock180 && !state.autoExposure) state.shutterDenom = fps * 2
                if (fmtChanged && isGlReady) {
                    openActiveCamera()
                } else {
                    cameraController.updateRepeatingRequest(state)
                }
                savePrefs()
                syncAllLabels()
                closeAllFloatingPanels()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = dp(5)
                }
            }
            resFpsRow.addView(fpsBtn)
        }
    }

    private fun buildBitratePopover() {
        bitratePopover = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            elevation = dp(34).toFloat()
            translationZ = dp(34).toFloat()
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = makeHudDrawable("#F50A0A0D", "#7722D3EE", 12)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply { leftMargin = dp(80); topMargin = dp(56) }
        }
        bitrateHeaderTv = TextView(this).apply {
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#22D3EE"))
            setPadding(0, 0, 0, dp(6))
        }
        bitrateTabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(6))
        }
        bitrateGridRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bitrateHintTv = TextView(this).apply {
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#A1A1AA"))
            setPadding(0, dp(6), 0, 0)
        }
        bitratePopover.addView(bitrateHeaderTv)
        bitratePopover.addView(bitrateTabsRow)
        bitratePopover.addView(bitrateGridRow)
        bitratePopover.addView(bitrateHintTv)
        rootLayout.addView(bitratePopover)
    }

    private fun rebuildBitratePopover() {
        bitrateTabsRow.removeAllViews()
        bitrateGridRow.removeAllViews()

        val isExp = (state.resFormat == ResFormat.EXPERIMENTAL)
        val hw10 = state.hardwareSupports10Bit
        val can10 = hw10 && (!isExp || state.fps <= 60)
        val can8 = !hw10 || isExp

        if (!can10) {
            state.prefer10Bit = false
            activeExpBitTab10 = false
        } else if (!can8) {
            state.prefer10Bit = true
            activeExpBitTab10 = true
        }

        bitrateHeaderTv.text = when {
            !hw10 -> "8-BIT HEVC (10-BIT NO SOPORTADO POR HARDWARE)"
            isExp -> "MODO EXPERIMENTAL (FHD ${state.fps}fps)"
            else -> "10-BIT HEVC DIRECTO"
        }
        bitrateTabsRow.visibility = View.VISIBLE

        val tab10 = makeHudBtn(if (can10) "10-BIT" else "10-BIT \uD83D\uDD12", state.effective10Bit()) {
            if (!can10) {
                val msg = if (!hw10) {
                    "Este tel\u00E9fono solo soporta 8-BIT por hardware"
                } else {
                    "120/240 fps requiere 8-BIT"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            } else {
                activeExpBitTab10 = true
                state.prefer10Bit = true
                syncTopBarLabels()
                rebuildBitratePopover()
            }
        }.apply {
            if (!can10) alpha = 0.45f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(6)
            }
        }

        val tab8 = makeHudBtn(if (can8) "8-BIT" else "8-BIT \uD83D\uDD12", !state.effective10Bit()) {
            if (!can8) {
                Toast.makeText(this, "8-BIT reservado para modo Experimental", Toast.LENGTH_SHORT).show()
            } else {
                activeExpBitTab10 = false
                state.prefer10Bit = false
                syncTopBarLabels()
                rebuildBitratePopover()
            }
        }.apply {
            if (!can8) alpha = 0.45f
        }

        bitrateTabsRow.addView(tab10)
        bitrateTabsRow.addView(tab8)

        val maxSafe = state.maxAllowedBitrateMbps()
        for (mbps in bitrateOptions) {
            val locked = mbps > maxSafe
            val selected = (state.bitrateMbps == mbps)
            val txt = if (locked) "${mbps}M \uD83D\uDD12" else "${mbps}M"
            val btn = makeHudBtn(txt, selected && !locked) {
                if (locked) {
                    val reason = if (state.storageMode == StorageMode.INTERNAL) {
                        "Requiere External Memory r\u00E1pida (>100M bloqueado en interna)"
                    } else {
                        "Memoria externa limitante: m\u00E1ximo seguro ${maxSafe}M"
                    }
                    Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
                } else {
                    state.bitrateMbps = mbps
                    if (!isExp) state.prefer10Bit = state.hardwareSupports10Bit
                    savePrefs()
                    syncTopBarLabels()
                    closeAllFloatingPanels()
                }
            }.apply {
                if (locked) alpha = 0.50f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = dp(5)
                }
            }
            bitrateGridRow.addView(btn)
        }

        bitrateHintTv.text = if (state.storageMode == StorageMode.INTERNAL) {
            "Interna: m\u00E1x. 100M (usa External Memory r\u00E1pida para 150M / 200M)"
        } else {
            state.externalSpeedInfo?.detailText ?: "External Memory: hasta ${maxSafe}M"
        }
    }

    private fun buildProfilePopover() {
        profilePopover = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            elevation = dp(34).toFloat()
            translationZ = dp(34).toFloat()
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = makeHudDrawable("#F50A0A0D", "#7722D3EE", 12)
            layoutParams = FrameLayout.LayoutParams(
                dp(230),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply { leftMargin = dp(165); topMargin = dp(56) }
        }
        rootLayout.addView(profilePopover)
    }

    private fun rebuildProfilePopover() {
        profilePopover.removeAllViews()
        for (p in ColorProfile.values()) {
            val active = (state.colorProfile == p)
            val btn = makeHudBtn("${p.label}\n${p.subtitle}", active) {
                state.colorProfile = p
                if (p == ColorProfile.REC_709) state.lut709 = false
                cameraController.updateRepeatingRequest(state)
                savePrefs()
                syncTopBarLabels()
                closeAllFloatingPanels()
            }.apply {
                gravity = Gravity.START
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(5)
                }
            }
            profilePopover.addView(btn)
        }
    }

    private fun buildStoragePopover() {
        storagePopover = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            elevation = dp(34).toFloat()
            translationZ = dp(34).toFloat()
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = makeHudDrawable("#F50A0A0D", "#7722D3EE", 12)
            layoutParams = FrameLayout.LayoutParams(
                dp(270),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply { leftMargin = dp(245); topMargin = dp(56) }
        }

        storagePopover.addView(TextView(this).apply {
            text = "ALMACENAMIENTO"
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#22D3EE"))
            setPadding(0, 0, 0, dp(6))
        })

        btnStorageInt = makeHudBtn("Memoria Interna\nDCIM/CinemaRawCam \u00B7 Tope 100M", true) {
            state.storageMode = StorageMode.INTERNAL
            if (state.bitrateMbps > 100) state.bitrateMbps = 100
            savePrefs()
            syncTopBarLabels()
            updateTelemetryStorageTemp()
            closeAllFloatingPanels()
        }.apply {
            gravity = Gravity.START
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }

        btnStorageExt = makeHudBtn("External Memory (USB / SD)\nPRIVATE/M4ROOT/CLIP + XML + DCIM", false) {
            val saved = state.externalTreeUri
            if (saved.isNullOrBlank()) {
                launchExternalFolderPicker()
            } else {
                state.storageMode = StorageMode.EXTERNAL
                if (state.externalSpeedInfo == null) {
                    runExternalSpeedTest(Uri.parse(saved))
                }
                syncTopBarLabels()
                updateTelemetryStorageTemp()
                rebuildStoragePopover()
            }
        }.apply {
            gravity = Gravity.START
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }

        storageSpeedTv = TextView(this).apply {
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(8), dp(5), dp(8), dp(5))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(4)
            }
        }

        storageLimitHintTv = TextView(this).apply {
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#D4D4D8"))
            visibility = View.GONE
            setPadding(dp(2), 0, dp(2), dp(6))
        }

        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnPickFolder = makeHudBtn("Elegir USB/SD", false) {
            launchExternalFolderPicker()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(5)
            }
        }
        btnStorageTest = makeHudBtn("Test MB/s", false) {
            val uriStr = state.externalTreeUri
            if (uriStr.isNullOrBlank()) {
                launchExternalFolderPicker()
            } else {
                runExternalSpeedTest(Uri.parse(uriStr))
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        actionsRow.addView(btnPickFolder)
        actionsRow.addView(btnStorageTest)

        storagePopover.addView(btnStorageInt)
        storagePopover.addView(btnStorageExt)
        storagePopover.addView(storageSpeedTv)
        storagePopover.addView(storageLimitHintTv)
        storagePopover.addView(actionsRow)
        rootLayout.addView(storagePopover)
    }

    @Suppress("DEPRECATION")
    private fun launchExternalFolderPicker() {
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                )
            }
            startActivityForResult(intent, REQ_EXTERNAL_TREE)
        } catch (_: Exception) {
            Toast.makeText(this, "No se pudo abrir el selector de almacenamiento", Toast.LENGTH_SHORT).show()
        }
    }

    private fun rebuildStoragePopover() {
        setActiveCyan(btnStorageInt, state.storageMode == StorageMode.INTERNAL)
        setActiveCyan(btnStorageExt, state.storageMode == StorageMode.EXTERNAL)
        val spd = state.externalSpeedInfo
        if (spd != null) {
            storageSpeedTv.visibility = View.VISIBLE
            storageLimitHintTv.visibility = View.VISIBLE
            storageSpeedTv.text = if (spd.isLimiting) "\u26A0 ${spd.badgeText}" else "\u2713 ${spd.badgeText}"
            if (spd.isLimiting) {
                storageSpeedTv.setTextColor(Color.parseColor("#FBBF24"))
                storageSpeedTv.background = makeHudDrawable("#30F59E0B", "#99F59E0B", 7)
            } else {
                storageSpeedTv.setTextColor(Color.parseColor("#34D399"))
                storageSpeedTv.background = makeHudDrawable("#2810B981", "#8810B981", 7)
            }
            storageLimitHintTv.text = spd.detailText
        } else {
            storageSpeedTv.visibility = View.GONE
            storageLimitHintTv.visibility = View.GONE
        }
    }

    private fun buildVerticalSliderAndSonyWb() {
        // Vertical Slider Panel directly to the LEFT of REC (no close button!)
        vSliderPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            elevation = dp(32).toFloat()
            translationZ = dp(32).toFloat()
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = makeHudDrawable("#F00A0A0D", "#6622D3EE", 12)
            layoutParams = FrameLayout.LayoutParams(
                dp(66),
                dp(250),
                Gravity.END or Gravity.CENTER_VERTICAL
            ).apply { rightMargin = dp(84) }
        }
        vSliderTitle = TextView(this).apply {
            text = "ISO"
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#22D3EE"))
        }
        vSliderVal = TextView(this).apply {
            text = "400"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, dp(2), 0, dp(4))
        }
        val btnStepUp = makeStepBtn("+") { nudgeActiveSlider(+1) }
        vSliderControl = VerticalCinemaSliderView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(46), 0, 1f)
            onValueChanged = { frac -> applyVerticalSliderFraction(frac) }
            onDragStateChanged = { dragging ->
                if (activeSliderKey == "MF") {
                    state.mfPeakingAssist = dragging
                }
            }
        }
        val btnStepDown = makeStepBtn("\u2212") { nudgeActiveSlider(-1) }

        vSliderPanel.addView(vSliderTitle)
        vSliderPanel.addView(vSliderVal)
        vSliderPanel.addView(btnStepUp)
        vSliderPanel.addView(vSliderControl)
        vSliderPanel.addView(btnStepDown)
        rootLayout.addView(vSliderPanel)

        // Sony C.Temp./Filter 2D Grid Panel directly to the LEFT of the Vertical Slider (no close button!)
        sonyWbPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            elevation = dp(32).toFloat()
            translationZ = dp(32).toFloat()
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = makeHudDrawable("#F20A0A0D", "#6622D3EE", 12)
            layoutParams = FrameLayout.LayoutParams(
                dp(236),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL
            ).apply { rightMargin = dp(156) }
        }

        sonyWbPanel.addView(TextView(this).apply {
            text = "C.Temp./Filter"
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#22D3EE"))
            setPadding(0, 0, 0, dp(5))
        })

        sonyPresetsWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        sonyWbPanel.addView(sonyPresetsWrap)

        val gridRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(4))
        }

        sonyGridView = SonyWbGridView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(122), dp(122))
            onGridChanged = { ab, gm ->
                state.autoWb = false
                if (state.wbPreset == WbPreset.AWB) state.wbPreset = WbPreset.C_TEMP
                state.wbAB = ab
                state.wbGM = gm
                cameraController.updateRepeatingRequest(state)
                syncSonyWbUi()
                syncManualBarLabels()
            }
        }

        val rightMetaCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(6)
            }
        }
        txtSonyAbGm = TextView(this).apply {
            text = "A-B: 0\nG-M: 0"
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(6))
        }
        val arrowUp = makeStepBtn("\u25B2") { nudgeWbGrid(0, +1) }
        val arrowMidRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(3), 0, dp(3))
        }
        arrowMidRow.addView(makeStepBtn("\u25C0") { nudgeWbGrid(-1, 0) }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(28)).apply { rightMargin = dp(6) }
        })
        arrowMidRow.addView(makeStepBtn("\u25B6") { nudgeWbGrid(+1, 0) }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(28))
        })
        val arrowDown = makeStepBtn("\u25BC") { nudgeWbGrid(0, -1) }
        val btnPosReset = makeHudBtn("Pos. Reset", false) {
            state.wbAB = 0
            state.wbGM = 0
            cameraController.updateRepeatingRequest(state)
            syncSonyWbUi()
            syncManualBarLabels()
        }.apply {
            textSize = 9.5f
            minimumHeight = dp(30)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }

        rightMetaCol.addView(txtSonyAbGm)
        rightMetaCol.addView(arrowUp)
        rightMetaCol.addView(arrowMidRow)
        rightMetaCol.addView(arrowDown)
        rightMetaCol.addView(btnPosReset)

        gridRow.addView(sonyGridView)
        gridRow.addView(rightMetaCol)
        sonyWbPanel.addView(gridRow)
        rootLayout.addView(sonyWbPanel)
    }

    private fun nudgeWbGrid(dAB: Int, dGM: Int) {
        state.autoWb = false
        if (state.wbPreset == WbPreset.AWB) state.wbPreset = WbPreset.C_TEMP
        state.wbAB = (state.wbAB + dAB).coerceIn(-7, 7)
        state.wbGM = (state.wbGM + dGM).coerceIn(-7, 7)
        cameraController.updateRepeatingRequest(state)
        syncSonyWbUi()
        syncManualBarLabels()
    }

    private fun rebuildSonyPresets() {
        sonyPresetsWrap.removeAllViews()
        val presets = WbPreset.values().toList()
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, 0)
        }
        presets.forEachIndexed { idx, p ->
            val active = (state.wbPreset == p)
            val b = makeHudBtn(p.label, active) {
                state.wbPreset = p
                if (p == WbPreset.AWB) {
                    state.autoWb = true
                } else {
                    state.autoWb = false
                    if (p != WbPreset.C_TEMP) {
                        state.kelvin = p.kelvin
                        state.wbAB = p.ab
                        state.wbGM = p.gm
                    }
                }
                cameraController.updateRepeatingRequest(state)
                syncSonyWbUi()
                syncVerticalSliderFromState()
                syncManualBarLabels()
            }.apply {
                textSize = 9f
                minimumHeight = dp(28)
                setPadding(dp(5), dp(4), dp(5), dp(4))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = dp(3)
                }
            }
            if (idx < 4) row1.addView(b) else row2.addView(b)
        }
        sonyPresetsWrap.addView(row1)
        sonyWbPanel.removeView(row2)
        sonyPresetsWrap.addView(row2)
    }

    private fun syncSonyWbUi() {
        rebuildSonyPresets()
        sonyGridView.wbAB = state.wbAB
        sonyGridView.wbGM = state.wbGM
        val abStr = when {
            state.wbAB > 0 -> "A${state.wbAB}"
            state.wbAB < 0 -> "B${-state.wbAB}"
            else -> "0"
        }
        val gmStr = when {
            state.wbGM > 0 -> "G${state.wbGM}"
            state.wbGM < 0 -> "M${-state.wbGM}"
            else -> "0"
        }
        txtSonyAbGm.text = "A-B: $abStr\nG-M: $gmStr"
    }

    private fun openVerticalControl(key: String) {
        if (activeSliderKey == key && vSliderPanel.visibility == View.VISIBLE) {
            closeAllFloatingPanels()
            return
        }
        closeAllFloatingPanels()
        activeSliderKey = key
        syncVerticalSliderFromState()
        vSliderPanel.visibility = View.VISIBLE
        vSliderPanel.bringToFront()
        if (key == "WB" || key == "TINT") {
            syncSonyWbUi()
            sonyWbPanel.visibility = View.VISIBLE
            sonyWbPanel.bringToFront()
        }
        syncManualBarLabels()
    }

    private fun syncVerticalSliderFromState() {
        when (activeSliderKey) {
            "ISO" -> {
                vSliderTitle.text = "ISO"
                vSliderVal.text = "${state.iso}"
                vSliderControl.fraction = ((state.iso - 100f) / 3100f).coerceIn(0f, 1f)
            }
            "SHUTTER" -> {
                vSliderTitle.text = "SHUTTER"
                vSliderVal.text = "1/${state.shutterDenom}"
                val idx = shutterSteps.indices.minByOrNull { abs(shutterSteps[it] - state.shutterDenom) } ?: 2
                vSliderControl.fraction = idx.toFloat() / shutterSteps.lastIndex.toFloat()
            }
            "WB" -> {
                vSliderTitle.text = "KELVIN"
                vSliderVal.text = "${state.kelvin}K"
                vSliderControl.fraction = ((state.kelvin - 2500f) / 7400f).coerceIn(0f, 1f)
            }
            "TINT" -> {
                vSliderTitle.text = "G-M"
                val gmStr = when {
                    state.wbGM > 0 -> "G${state.wbGM}"
                    state.wbGM < 0 -> "M${-state.wbGM}"
                    else -> "0"
                }
                vSliderVal.text = gmStr
                vSliderControl.fraction = ((state.wbGM + 7f) / 14f).coerceIn(0f, 1f)
            }
            "MF" -> {
                vSliderTitle.text = "MF"
                vSliderVal.text = "${(state.focusNormalized * 100f).roundToInt()}%"
                vSliderControl.fraction = state.focusNormalized
            }
        }
    }

    private fun applyVerticalSliderFraction(frac: Float) {
        when (activeSliderKey) {
            "ISO" -> {
                state.autoExposure = false
                val raw = 100 + ((frac * 3100f) / 50f).roundToInt() * 50
                state.iso = raw.coerceIn(100, 3200)
                vSliderVal.text = "${state.iso}"
            }
            "SHUTTER" -> {
                state.autoExposure = false
                state.lock180 = false
                val idx = (frac * shutterSteps.lastIndex).roundToInt().coerceIn(0, shutterSteps.lastIndex)
                state.shutterDenom = shutterSteps[idx]
                vSliderVal.text = "1/${state.shutterDenom}"
            }
            "WB" -> {
                state.autoWb = false
                state.wbPreset = WbPreset.C_TEMP
                val k = 2500 + ((frac * 7400f) / 100f).roundToInt() * 100
                state.kelvin = k.coerceIn(2500, 9900)
                vSliderVal.text = "${state.kelvin}K"
                syncSonyWbUi()
            }
            "TINT" -> {
                state.autoWb = false
                if (state.wbPreset == WbPreset.AWB) state.wbPreset = WbPreset.C_TEMP
                state.wbGM = ((frac * 14f) - 7f).roundToInt().coerceIn(-7, 7)
                vSliderVal.text = when {
                    state.wbGM > 0 -> "G${state.wbGM}"
                    state.wbGM < 0 -> "M${-state.wbGM}"
                    else -> "0"
                }
                syncSonyWbUi()
            }
            "MF" -> {
                state.focusNormalized = frac.coerceIn(0f, 1f)
                vSliderVal.text = "${(state.focusNormalized * 100f).roundToInt()}%"
            }
        }
        cameraController.updateRepeatingRequest(state)
        syncManualBarLabels()
    }

    private fun nudgeActiveSlider(delta: Int) {
        when (activeSliderKey) {
            "ISO" -> {
                state.autoExposure = false
                state.iso = (state.iso + delta * 50).coerceIn(100, 3200)
            }
            "SHUTTER" -> {
                state.autoExposure = false
                state.lock180 = false
                val cur = shutterSteps.indices.minByOrNull { abs(shutterSteps[it] - state.shutterDenom) } ?: 2
                state.shutterDenom = shutterSteps[(cur + delta).coerceIn(0, shutterSteps.lastIndex)]
            }
            "WB" -> {
                state.autoWb = false
                state.wbPreset = WbPreset.C_TEMP
                state.kelvin = (state.kelvin + delta * 100).coerceIn(2500, 9900)
                syncSonyWbUi()
            }
            "TINT" -> {
                state.autoWb = false
                state.wbGM = (state.wbGM + delta).coerceIn(-7, 7)
                syncSonyWbUi()
            }
            "MF" -> {
                state.focusNormalized = (state.focusNormalized + delta * 0.04f).coerceIn(0f, 1f)
            }
        }
        syncVerticalSliderFromState()
        cameraController.updateRepeatingRequest(state)
        syncManualBarLabels()
    }

    private fun buildAudioPopover() {
        audioPopover = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            elevation = dp(36).toFloat()
            translationZ = dp(36).toFloat()
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = makeHudDrawable("#F70A0A0D", "#7722D3EE", 13)
            layoutParams = FrameLayout.LayoutParams(
                dp(270),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply { rightMargin = dp(8); bottomMargin = dp(64) }
        }
        val audioHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        audioHeader.addView(TextView(this).apply {
            text = "FUENTES DE AUDIO"
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#22D3EE"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        audioHeader.addView(makeHudBtn("\u21BB Escanear", false) { scanAudioDevices() })
        audioPopover.addView(audioHeader)

        audioSourceListCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        audioPopover.addView(audioSourceListCol)

        // MUTE + precise - / + 1 dB gain controls (no aggressive SeekBar)
        val audioCtrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnAudioMute = makeHudBtn("MUTE", false) {
            state.audioMuted = !state.audioMuted
            recorder.audioMuted = state.audioMuted
            syncAudioTagUi()
        }
        val btnGainMinus = makeHudBtn("\u2212", false) {
            state.audioGainDb = (state.audioGainDb - 1).coerceIn(-12, 12)
            recorder.audioGainDb = state.audioGainDb
            syncAudioTagUi()
        }.apply {
            textSize = 15f
            minimumWidth = dp(42)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(8)
            }
        }
        txtAudioGain = TextView(this).apply {
            text = "0 dB"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#22D3EE"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnGainPlus = makeHudBtn("+", false) {
            state.audioGainDb = (state.audioGainDb + 1).coerceIn(-12, 12)
            recorder.audioGainDb = state.audioGainDb
            syncAudioTagUi()
        }.apply {
            textSize = 15f
            minimumWidth = dp(42)
        }

        audioCtrlRow.addView(btnAudioMute)
        audioCtrlRow.addView(btnGainMinus)
        audioCtrlRow.addView(txtAudioGain)
        audioCtrlRow.addView(btnGainPlus)
        audioPopover.addView(audioCtrlRow)
        rootLayout.addView(audioPopover)
    }

    private fun ensureLensPopover(): LinearLayout {
        if (!::lensPopover.isInitialized) {
            buildLensPopover()
        }
        return lensPopover
    }

    private fun buildLensPopover() {
        if (::lensPopover.isInitialized) return
        lensPopover = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            elevation = dp(36).toFloat()
            translationZ = dp(36).toFloat()
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = makeHudDrawable("#F50A0A0D", "#8822D3EE", 12)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(66) }
        }
        rootLayout.addView(lensPopover)
    }

    private fun rebuildLensPopover() {
        val pop = ensureLensPopover()
        pop.removeAllViews()
        val prof = cameraController.deviceProfile
        val lenses = cameraController.availableLenses

        pop.addView(TextView(this).apply {
            text = "${prof.family.displayName} \u00B7 ${lenses.size} ${if (lenses.size == 1) "LENTE" else "LENTES"}"
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#22D3EE"))
            setPadding(dp(2), 0, dp(2), dp(6))
        })

        val hScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        lenses.forEachIndexed { idx, lens ->
            val active = (idx == cameraController.activeLensIndex)
            val apStr = String.format(Locale.US, "f/%.1f", lens.aperture)
            val resTag = if (lens.supports4K) "4K" else "FHD"
            val btn = makeHudBtn("${lens.tag}\n${lens.eq35mm}mm \u00B7 $apStr\n$resTag", active) {
                try {
                    val chosen = cameraController.selectLens(idx, state) { chosenSize, sensorOrient, onSurfaceReady ->
                        glRenderer.configureCameraSurface(chosenSize.width, chosenSize.height, sensorOrient) { readySurf ->
                            onSurfaceReady(readySurf)
                        }
                    }
                    syncLensLabels()
                    closeAllFloatingPanels()
                    if (state.resFormat == ResFormat.UHD_4K && !chosen.supports4K) {
                        showAsyncStatus("${chosen.tag}: m\u00E1x FHD en este sensor", "#FBBF24", autoHideMs = 2400L)
                    }
                } catch (t: Throwable) {
                    Toast.makeText(
                        this@MainActivity,
                        "Error cambio lente: ${t.javaClass.simpleName} - ${t.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }.apply {
                textSize = 10f
                minimumWidth = dp(78)
                minimumHeight = dp(56)
                setPadding(dp(9), dp(6), dp(9), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx < lenses.lastIndex) rightMargin = dp(6)
                }
            }
            row.addView(btn)
        }

        hScroll.addView(row)
        pop.addView(hScroll)
    }
    // ================= UI STATE SYNC =================
    private fun syncAllLabels() {
        syncTopBarLabels()
        syncToolsLabels()
        syncLensLabels()
        syncManualBarLabels()
        syncRightRailLabels()
        syncAudioTagUi()
        updateTelemetryStorageTemp()
    }

    private fun syncTopBarLabels() {
        btnResFps.text = "${state.resFormat.shortLabel} \u00B7 ${state.fps} \u25BE"
        setActiveCyan(btnResFps, state.resFormat == ResFormat.EXPERIMENTAL)
        txtOgBadge.visibility = if (!isHudHidden && state.resFormat == ResFormat.OPEN_GATE) View.VISIBLE else View.GONE

        val bTag = if (state.effective10Bit()) "10b" else "8b"
        btnBitrate.text = "$bTag \u00B7 ${state.bitrateMbps}M \u25BE"
        btnProfile.text = "${state.colorProfile.label} \u25BE"
        setActiveCyan(btnProfile, state.colorProfile != ColorProfile.REC_709)

        val isLog = state.colorProfile != ColorProfile.REC_709
        setActiveCyan(btnLut709, isLog && state.lut709)

        val isExt = state.storageMode == StorageMode.EXTERNAL
        val spd = state.externalSpeedInfo
        if (isExt) {
            val icon = when {
                spd == null -> ""
                spd.isLimiting -> " \u26A0"
                else -> " \u2713"
            }
            btnStorage.text = "SAVE TO: EXT$icon \u25BE"
            if (spd?.isLimiting == true) {
                setActiveAmberWarn(btnStorage, true)
            } else {
                setActiveCyan(btnStorage, true)
            }
        } else {
            btnStorage.text = "SAVE TO: INT \u25BE"
            setActiveCyan(btnStorage, false)
        }

        if (!isHudHidden && isLog && state.lut709) {
            txtRecLogBanner.text = "REC: ${state.colorProfile.label} \u2022 MONITOR: LUT REC.709"
            txtRecLogBanner.visibility = View.VISIBLE
        } else {
            txtRecLogBanner.visibility = View.GONE
        }
    }

    private fun syncToolsLabels() {
        setActiveCyan(btnFc, state.falseColor)
        btnZeb.text = when (state.zebraMode) {
            1 -> "Z:70"
            2 -> "Z:95"
            else -> "ZEB"
        }
        setActiveCyan(btnZeb, state.zebraMode > 0)
        setActiveRed(btnPeak, state.focusPeaking)
        btnGrid.text = state.gridMode.label
        setActiveCyan(btnGrid, state.gridMode != GridMode.OFF)
        setActiveEmerald(btnLvl, state.horizonLevel)
        setActiveEmerald(btnMiniLvl, state.horizonLevel)

        val anyToolActive = state.falseColor || state.zebraMode > 0 || state.focusPeaking ||
            state.gridMode != GridMode.OFF || state.horizonLevel
        val drawerOpen = toolsDrawer.visibility == View.VISIBLE
        btnTools.text = if (drawerOpen) "TOOLS\n\u25BE" else "TOOLS\n\u25B4"
        setActiveCyan(btnTools, drawerOpen || anyToolActive)
        setActiveCyan(btnMiniTools, drawerOpen || anyToolActive)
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
        btnShutter.text = if (state.autoExposure) "SHUTTER\nA 1/${state.shutterDenom}" else "SHUTTER\n1/${state.shutterDenom}"
        btnMiniIso.text = "ISO\n${state.iso}"
        btnMiniShutter.text = "SHUTTER\n1/${state.shutterDenom}"

        if (state.autoExposure) {
            setActiveEmerald(btnIso, true)
            setActiveEmerald(btnShutter, true)
        } else {
            setActiveCyan(btnIso, activeSliderKey == "ISO")
            setActiveCyan(btnShutter, activeSliderKey == "SHUTTER")
        }
        setActiveCyan(btnMiniIso, activeSliderKey == "ISO")
        setActiveCyan(btnMiniShutter, activeSliderKey == "SHUTTER")
        setActiveCyan(btnLock180, !state.autoExposure && state.lock180)

        val isAwb = state.autoWb || state.wbPreset == WbPreset.AWB
        btnWb.text = if (isAwb) "WB\nAWB" else "WB\n${state.kelvin}K"
        if (isAwb) setActiveEmerald(btnWb, true) else setActiveCyan(btnWb, activeSliderKey == "WB")

        val tintLbl = when {
            state.wbGM > 0 -> "G${state.wbGM}"
            state.wbGM < 0 -> "M${-state.wbGM}"
            else -> "0"
        }
        btnTint.text = "TINT\n$tintLbl"
        setActiveCyan(btnTint, activeSliderKey == "TINT" || state.wbGM != 0 || state.wbAB != 0)

        val anyAuto = state.autoExposure || isAwb
        btnAuto.text = if (state.autoExposure && isAwb) "AUTO" else if (anyAuto) "AUTO*" else "AUTO"
        setActiveEmerald(btnAuto, anyAuto)
    }

    private fun syncRightRailLabels() {
        btnAfMf.text = if (state.autoFocus) "AF" else "MF"
        if (state.autoFocus) setActiveEmerald(btnAfMf, true) else setActiveCyan(btnAfMf, true)
        setActiveCyan(btnAeAf, state.aeAfLocked)
    }

    private fun syncAudioTagUi() {
        val opt = audioOptions.firstOrNull { it.id == activeAudioId }
        if (state.audioMuted) {
            btnAudioSrc.text = "MUTE"
            setActiveRed(btnAudioSrc, true)
        } else {
            btnAudioSrc.text = "${opt?.tag ?: "INT"}\u25B4"
            setActiveCyan(btnAudioSrc, true)
        }
        setActiveRed(btnAudioMute, state.audioMuted)
        val sign = if (state.audioGainDb > 0) "+" else ""
        txtAudioGain.text = "$sign${state.audioGainDb} dB"
    }

    private fun updateTelemetryStorageTemp() {
        val memStr = if (state.storageMode == StorageMode.EXTERNAL) {
            extFreeGbCached?.let { "EXT ${it}G" } ?: "EXT"
        } else {
            val stat = StatFs(Environment.getDataDirectory().path)
            val freeGb = (stat.availableBytes / (1024L * 1024L * 1024L)).toInt()
            "${freeGb}GB"
        }
        txtStorageTemp.text = " | $memStr | ${lastTempC}\u00B0C"
    }

    private fun refreshGalleryButton(items: List<GalleryItem>) {
        galleryCountTv.text = items.size.toString()
        val latest = items.firstOrNull()
        if (latest != null) {
            galleryDialog.loadSquareThumbnail(latest) { bmp ->
                if (bmp != null) galleryThumbImg.setImageBitmap(bmp)
            }
        } else {
            galleryThumbImg.setImageBitmap(null)
        }
    }

    // ================= CYAN CINEMA HUD HELPERS =================
    private fun makeHudDrawable(fillHex: String, strokeHex: String, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
            cornerRadius = dp(radiusDp).toFloat()
        }
    }

    private fun makeTopHudBtn(label: String, activeCyan: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            minimumHeight = dp(38)
            setPadding(dp(8), dp(7), dp(8), dp(7))
            setActiveCyan(this, activeCyan)
            setOnClickListener { onClick() }
        }
    }

    private fun makeHudBtn(label: String, activeCyan: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            minimumHeight = dp(38)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            setActiveCyan(this, activeCyan)
            setOnClickListener { onClick() }
        }
    }

    private fun makeStepBtn(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = makeHudDrawable("#CC18181B", "#5522D3EE", 7)
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(28))
            setOnClickListener { onClick() }
        }
    }

    private fun makeVerticalToolBtn(label: String, onClick: () -> Unit): TextView {
        return makeHudBtn(label, false, onClick).apply {
            textSize = 11f
            isSingleLine = true
            minimumHeight = dp(40)
            minimumWidth = dp(54)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(40)).apply {
                bottomMargin = dp(5)
            }
        }
    }

    private fun makeManualCell(title: String, value: String, highlight: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = "$title\n$value"
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            minimumHeight = dp(46)
            minimumWidth = dp(40)
            setPadding(dp(5), dp(5), dp(5), dp(5))
            setActiveCyan(this, highlight)
            setOnClickListener { onClick() }
        }
    }

    private fun makeManualPill(label: String, highlight: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            minimumHeight = dp(46)
            minimumWidth = dp(38)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setActiveCyan(this, highlight)
            setOnClickListener { onClick() }
        }
    }

    private fun makeRightRailBtn(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            minimumWidth = dp(56)
            minimumHeight = dp(38)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setActiveCyan(this, false)
            setOnClickListener { onClick() }
        }
    }

    private fun setActiveCyan(tv: TextView, active: Boolean) {
        if (active) {
            tv.background = makeHudDrawable("#3806B6D4", "#CC22D3EE", 8)
            tv.setTextColor(Color.parseColor("#67E8F9"))
        } else {
            tv.background = makeHudDrawable("#C80A0A0D", "#26FFFFFF", 8)
            tv.setTextColor(Color.parseColor("#E4E4E7"))
        }
    }

    private fun setActiveAmberWarn(tv: TextView, active: Boolean) {
        if (active) {
            tv.background = makeHudDrawable("#38F59E0B", "#CCF59E0B", 8)
            tv.setTextColor(Color.parseColor("#FBBF24"))
        } else {
            tv.background = makeHudDrawable("#C80A0A0D", "#26FFFFFF", 8)
            tv.setTextColor(Color.parseColor("#E4E4E7"))
        }
    }

    private fun setActiveEmerald(tv: TextView, active: Boolean) {
        if (active) {
            tv.background = makeHudDrawable("#3310B981", "#BF10B981", 8)
            tv.setTextColor(Color.parseColor("#34D399"))
        } else {
            tv.background = makeHudDrawable("#C80A0A0D", "#26FFFFFF", 8)
            tv.setTextColor(Color.parseColor("#D4D4D8"))
        }
    }

    private fun setActiveRed(tv: TextView, active: Boolean) {
        if (active) {
            tv.background = makeHudDrawable("#3DEF4444", "#D9EF4444", 8)
            tv.setTextColor(Color.parseColor("#F87171"))
        } else {
            tv.background = makeHudDrawable("#C80A0A0D", "#26FFFFFF", 8)
            tv.setTextColor(Color.parseColor("#D4D4D8"))
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}