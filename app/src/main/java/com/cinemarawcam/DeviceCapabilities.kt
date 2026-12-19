package com.cinemarawcam

import android.os.Build
import java.util.Locale

enum class DeviceFamily(val displayName: String) {
    SAMSUNG_ULTRA("SAMSUNG ULTRA"),
    GOOGLE_PIXEL("GOOGLE PIXEL"),
    XIAOMI_FAMILY("XIAOMI / POCO"),
    MOTOROLA_EDGE("MOTOROLA EDGE"),
    STANDARD_AUTO("EST\u00C1NDAR AUTO")
}

data class DeviceProfile(
    val family: DeviceFamily,
    val manufacturer: String,
    val model: String,
    val preferLogicalZoomLenses: Boolean,
    val avoidTonemapBypassOnSecondary: Boolean,
    val wbBaseR: Float,
    val wbBaseB: Float
)

object DeviceCapabilities {
    fun detect(): DeviceProfile {
        val mfg = (Build.MANUFACTURER ?: "Android").trim()
        val model = (Build.MODEL ?: "Device").trim()
        val mfgLow = mfg.lowercase(Locale.US)
        val modelLow = model.lowercase(Locale.US)

        val isSamsungFlagship = mfgLow.contains("samsung") && (
            modelLow.contains("ultra") ||
                modelLow.contains("s908") || modelLow.contains("s918") ||
                modelLow.contains("s928") || modelLow.contains("s938") ||
                modelLow.contains("s948") ||
                modelLow.contains("s911") || modelLow.contains("s916") ||
                modelLow.contains("s921") || modelLow.contains("s926") ||
                modelLow.contains("s931") || modelLow.contains("s936")
            )

        val family = when {
            isSamsungFlagship -> DeviceFamily.SAMSUNG_ULTRA
            mfgLow.contains("google") || modelLow.contains("pixel") -> DeviceFamily.GOOGLE_PIXEL
            mfgLow.contains("xiaomi") || mfgLow.contains("redmi") || mfgLow.contains("poco") ||
                modelLow.contains("poco") || modelLow.contains("redmi") -> DeviceFamily.XIAOMI_FAMILY
            mfgLow.contains("motorola") || modelLow.contains("edge") || modelLow.contains("moto") -> DeviceFamily.MOTOROLA_EDGE
            else -> DeviceFamily.STANDARD_AUTO
        }

        return when (family) {
            DeviceFamily.MOTOROLA_EDGE -> DeviceProfile(
                family = family,
                manufacturer = mfg,
                model = model,
                preferLogicalZoomLenses = false,
                avoidTonemapBypassOnSecondary = false,
                wbBaseR = 1.92f,
                wbBaseB = 1.78f
            )
            DeviceFamily.SAMSUNG_ULTRA -> DeviceProfile(
                family = family,
                manufacturer = mfg,
                model = model,
                preferLogicalZoomLenses = true,
                avoidTonemapBypassOnSecondary = false,
                wbBaseR = 1.86f,
                wbBaseB = 1.84f
            )
            DeviceFamily.GOOGLE_PIXEL -> DeviceProfile(
                family = family,
                manufacturer = mfg,
                model = model,
                preferLogicalZoomLenses = true,
                avoidTonemapBypassOnSecondary = false,
                wbBaseR = 1.88f,
                wbBaseB = 1.82f
            )
            DeviceFamily.XIAOMI_FAMILY -> DeviceProfile(
                family = family,
                manufacturer = mfg,
                model = model,
                preferLogicalZoomLenses = false,
                avoidTonemapBypassOnSecondary = true,
                wbBaseR = 1.90f,
                wbBaseB = 1.80f
            )
            DeviceFamily.STANDARD_AUTO -> DeviceProfile(
                family = family,
                manufacturer = mfg,
                model = model,
                preferLogicalZoomLenses = false,
                avoidTonemapBypassOnSecondary = false,
                wbBaseR = 1.88f,
                wbBaseB = 1.82f
            )
        }
    }
}