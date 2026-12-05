package com.cinemarawcam

import android.media.AudioDeviceInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class ColorProfile(
    val shaderIndex: Int,
    val label: String,
    val subtitle: String,
    val fileCode: String
) {
    S_LOG3(1, "S-LOG3", "S-Gamut3.Cine", "SL3"),
    MOTO_LOG(4, "MOTO LOG", "LYTIA Max Latitude", "MLG"),
    APPLE_LOG_2(5, "Apple Log 2", "Rec.2020 Apple Log", "AL2"),
    LOGC3(2, "ARRI LogC3", "AWG3 EI 800", "LC3"),
    C_LOG2(3, "Canon Log 2", "Cinema Gamut", "CL2"),
    REC_709(0, "REC.709", "Est\u00E1ndar Directo", "709")
}

enum class MonitorAssist(val shaderIndex: Int) {
    NONE(0),
    LUT_709(1),
    GAMMA_ASSIST(2)
}

enum class ResFormat(val shortLabel: String, val fpsOptions: List<Int>, val isFourThree: Boolean) {
    UHD_4K("4K", listOf(24, 30), false),
    FHD("FHD", listOf(24, 30, 60), false),
    OPEN_GATE("OG", listOf(24, 30), true)
}

enum class GridMode(val label: String) {
    OFF("GRID"),
    THIRDS("3x3"),
    SCOPE_235("2.35"),
    SCOPE_239("2.39")
}

enum class StabMode(val label: String, val ois: Boolean, val eis: Boolean) {
    OFF("OIS: OFF", false, false),
    OIS("OIS: ON", true, false),
    OIS_EIS("OIS+EIS", true, true)
}

data class LensInfo(
    val cameraId: String,
    val tag: String,
    val focalMm: Float,
    val aperture: Float,
    val sensorName: String,
    val zoomRatio: Float = 1.0f
)

data class AudioInputOption(
    val id: String,
    val tag: String,
    val name: String,
    val subtitle: String,
    val deviceInfo: AudioDeviceInfo?
)

data class CameraState(
    var resFormat: ResFormat = ResFormat.UHD_4K,
    var fps: Int = 24,
    var prefer10Bit: Boolean = true,
    var bitrateMbps: Int = 100,
    var colorProfile: ColorProfile = ColorProfile.S_LOG3,
    var monitorAssist: MonitorAssist = MonitorAssist.NONE,
    var stabMode: StabMode = StabMode.OFF,
    var falseColor: Boolean = false,
    var zebraMode: Int = 0,
    var focusPeaking: Boolean = false,
    var gridMode: GridMode = GridMode.OFF,
    var horizonLevel: Boolean = false,
    var autoExposure: Boolean = false,
    var autoWb: Boolean = false,
    var autoEvBias: Float = 0.0f,
    var iso: Int = 400,
    var lock180: Boolean = true,
    var shutterDenom: Int = 48,
    var kelvin: Int = 5600,
    var wbLocked: Boolean = false,
    var autoFocus: Boolean = true,
    var focusNormalized: Float = 0.5f,
    var aeAfLocked: Boolean = false,
    var audioMuted: Boolean = false,
    var audioGainDb: Int = 0
)

object ClipNaming {
    fun buildFileName(sequenceNumber: Int, profile: ColorProfile, resFormat: ResFormat): String {
        val seq = String.format(Locale.US, "%04d", sequenceNumber)
        val dateStr = SimpleDateFormat("yyMMdd", Locale.US).format(Date())
        val ogTag = if (resFormat == ResFormat.OPEN_GATE) "_OG" else ""
        return "M${seq}_${dateStr}${ogTag}_${profile.fileCode}.MP4"
    }

    fun todayFolder(): String {
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    }
}