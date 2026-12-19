package com.cinemarawcam

import android.media.AudioDeviceInfo
import android.net.Uri
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

enum class ColorProfile(
    val shaderIndex: Int,
    val label: String,
    val subtitle: String,
    val fileCode: String,
    val sonyGamma: String,
    val sonyGamut: String
) {
    S_LOG3(1, "S-LOG3", "S-Gamut3.Cine", "SL3", "s-log3", "s-gamut3.cine"),
    APPLE_LOG_2(2, "Apple Log 2", "Apple Wide / Rec.2020", "AL2", "apple-log-2", "rec2020"),
    MOTO_LOG(3, "MOTO LOG", "LYTIA Max Latitude", "MLG", "moto-log", "rec2020"),
    REC_709(0, "REC.709", "Est\u00E1ndar Directo", "709", "rec709", "rec709")
}

enum class ResFormat(val shortLabel: String, val fpsOptions: List<Int>, val isFourThree: Boolean) {
    UHD_4K("4K", listOf(24, 30), false),
    FHD("FHD", listOf(24, 30), false),
    OPEN_GATE("OG", listOf(24, 30), true),
    EXPERIMENTAL("\uD83E\uDDEA", listOf(60, 120, 240), false)
}

enum class GridMode(val label: String) {
    OFF("GRID"),
    THIRDS("3x3"),
    SCOPE_235("2.35"),
    SCOPE_239("2.39"),
    VERTICAL_916("9:16")
}

enum class StabMode(val shortLabel: String, val ois: Boolean, val eis: Boolean) {
    OFF("OFF", false, false),
    OIS("ON", true, false),
    OIS_EIS("O+E", true, true)
}

enum class WbPreset(val label: String, val kelvin: Int, val ab: Int, val gm: Int) {
    AWB("AWB", 5400, 0, 0),
    DAYLIGHT("Daylight", 5500, 0, 0),
    SHADE("Shade", 7500, 1, 0),
    CLOUDY("Cloudy", 6500, 0, 0),
    INCANDESCENT("Incand.", 3200, -1, 0),
    UNDERWATER("Underw.", 6000, 2, -4),
    C_TEMP("C.Temp", 5600, 0, 0)
}

enum class StorageMode(val tag: String) {
    INTERNAL("INT"),
    EXTERNAL("EXT MEM")
}

enum class MediaKind {
    VIDEO,
    STILL
}

data class GalleryItem(
    val uri: Uri,
    val name: String,
    val kind: MediaKind,
    val durationMs: Long = 0L,
    val isExternal: Boolean = false,
    val dateAddedSec: Long = 0L
)

data class StorageSpeedInfo(
    val writeMBps: Float,
    val maxSafeMbps: Int,
    val isLimiting: Boolean,
    val badgeText: String,
    val detailText: String
)

data class LensInfo(
    val cameraId: String,
    val tag: String,
    val focalMm: Float,
    val aperture: Float,
    val sensorName: String,
    val zoomRatio: Float = 1.0f,
    val eq35mm: Int = 24,
    val supports4K: Boolean = true,
    val maxFps: Int = 30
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
    var lut709: Boolean = false,
    var stabMode: StabMode = StabMode.OFF,
    var storageMode: StorageMode = StorageMode.INTERNAL,
    var externalTreeUri: String? = null,
    var externalVolumeName: String = "External Memory",
    var externalSpeedInfo: StorageSpeedInfo? = null,
    var falseColor: Boolean = false,
    var zebraMode: Int = 0,
    var focusPeaking: Boolean = false,
    var mfPeakingAssist: Boolean = false,
    var gridMode: GridMode = GridMode.OFF,
    var horizonLevel: Boolean = false,
    var autoExposure: Boolean = false,
    var autoWb: Boolean = false,
    var iso: Int = 400,
    var lock180: Boolean = true,
    var shutterDenom: Int = 48,
    var wbPreset: WbPreset = WbPreset.C_TEMP,
    var kelvin: Int = 5600,
    var wbAB: Int = 0,
    var wbGM: Int = 0,
    var autoFocus: Boolean = true,
    var focusNormalized: Float = 0.62f,
    var aeAfLocked: Boolean = false,
    var audioMuted: Boolean = false,
    var audioGainDb: Int = 0,
    var hardwareSupports10Bit: Boolean = true
) {
    fun effective10Bit(): Boolean {
        if (!hardwareSupports10Bit) return false
        return if (resFormat == ResFormat.EXPERIMENTAL) {
            prefer10Bit && fps <= 60
        } else {
            prefer10Bit
        }
    }

    fun maxAllowedBitrateMbps(): Int {
        return if (storageMode == StorageMode.INTERNAL) {
            100
        } else {
            externalSpeedInfo?.maxSafeMbps ?: 200
        }
    }
}

object ClipNaming {
    fun buildFileName(sequenceNumber: Int, profile: ColorProfile, resFormat: ResFormat): String {
        val seq = String.format(Locale.US, "%04d", sequenceNumber)
        val dateStr = SimpleDateFormat("yyMMdd", Locale.US).format(Date())
        val ogTag = if (resFormat == ResFormat.OPEN_GATE) "_OG" else ""
        return "M${seq}_${dateStr}${ogTag}_${profile.fileCode}.MP4"
    }

    fun buildStillName(sequenceNumber: Int, profile: ColorProfile): String {
        val seq = String.format(Locale.US, "%04d", sequenceNumber)
        val dateStr = SimpleDateFormat("yyMMdd", Locale.US).format(Date())
        return "STILL_${seq}_${dateStr}_${profile.fileCode}.PNG"
    }

    fun buildSonyXmlName(mp4FileName: String): String {
        val base = mp4FileName.removeSuffix(".MP4").removeSuffix(".mp4")
        return "${base}M01.XML"
    }

    fun todayFolder(): String {
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    }

    fun buildSonySidecarXml(
        mp4Name: String,
        state: CameraState,
        width: Int,
        height: Int,
        lens: LensInfo,
        durationSec: Int
    ): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val nowIso = sdf.format(Date())
        val frames = (durationSec.coerceAtLeast(1) * state.fps).coerceAtLeast(1)
        val baseId = mp4Name.removeSuffix(".MP4").removeSuffix(".mp4")
        val bitTag = if (state.effective10Bit()) "10b" else "8b"
        val ar = if (state.resFormat.isFourThree) "4:3" else "16:9"

        return """<?xml version="1.0" encoding="UTF-8"?>
<NonRealTimeMeta xmlns="urn:schemas-professionalDisc:nonRealTimeMeta:ver.2.00" lastUpdate="$nowIso">
  <TargetMaterial umidRef="060A2B340101010501010D4313000000$baseId"/>
  <Duration value="$frames"/>
  <LtcChangeTable tcFps="${state.fps}" halfStep="false">
    <LtcChange frameCount="0" value="00000000" status="increment"/>
    <LtcChange frameCount="${frames - 1}" value="000000${String.format(Locale.US, "%02d", durationSec % 60)}" status="end"/>
  </LtcChangeTable>
  <CreationDate value="$nowIso"/>
  <VideoFormat>
    <VideoRecPort port="DIRECT"/>
    <VideoFrame videoCodec="HEVC_${bitTag}_${state.bitrateMbps}M" captureFps="${state.fps}.00p" formatFps="${state.fps}.00p"/>
    <VideoLayout pixel="$width" numOfVerticalLine="$height" aspectRatio="$ar"/>
  </VideoFormat>
  <AudioFormat numOfChannel="2">
    <AudioRecPort port="DIRECT" audioCodec="AAC_48KHZ_256K" trackDst="CH1"/>
    <AudioRecPort port="DIRECT" audioCodec="AAC_48KHZ_256K" trackDst="CH2"/>
  </AudioFormat>
  <Device manufacturer="${Build.MANUFACTURER}" modelName="${Build.MODEL} (CinemaRaw Cam)" serialNo="${lens.sensorName}"/>
  <AcquisitionRecord>
    <Group name="CameraUnitMetadataSet">
      <Item name="CaptureGammaEquation" value="${state.colorProfile.sonyGamma}"/>
      <Item name="CaptureColorPrimaries" value="${state.colorProfile.sonyGamut}"/>
      <Item name="ISOSensitivity" value="${state.iso}"/>
      <Item name="ShutterSpeed" value="1/${state.shutterDenom}s"/>
      <Item name="WhiteBalanceKelvin" value="${state.kelvin}K"/>
      <Item name="WhiteBalanceFilter" value="A-B:${state.wbAB}, G-M:${state.wbGM}"/>
      <Item name="LensMount" value="${lens.tag} (${lens.eq35mm}mm) f/${String.format(Locale.US, "%.2f", lens.aperture)}"/>
    </Group>
  </AcquisitionRecord>
</NonRealTimeMeta>"""
    }
}