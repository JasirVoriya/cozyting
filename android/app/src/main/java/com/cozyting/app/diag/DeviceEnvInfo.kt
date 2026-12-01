package com.cozyting.app.diag

import android.os.Build
import com.cozyting.app.BuildConfig
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * 跨厂商设备环境摘要：优先商品名与 OEM ROM，回退 Build.*。
 * 仅用于用户主动反馈预览与上报，不含序列号 / MAC / 局域网 IP。
 */
data class DeviceEnvInfo(
    val brand: String,
    val manufacturer: String,
    val modelCode: String,
    val marketName: String,
    val displayDeviceName: String,
    val androidRelease: String,
    val androidSdk: Int,
    val oemRomLabel: String,
    val buildDisplay: String,
    val appVersion: String,
    val appVersionCode: Int,
) {
    companion object {
        fun capture(): DeviceEnvInfo {
            val brand = Build.BRAND.orEmpty().ifBlank { Build.MANUFACTURER.orEmpty() }.trim()
            val manufacturer = Build.MANUFACTURER.orEmpty().trim()
            val modelCode = Build.MODEL.orEmpty().trim()
            val marketName = firstProp(
                "ro.product.marketname",
                "ro.product.odm.marketname",
                "ro.vendor.oplus.market.name",
                "ro.oppo.market.name",
                "ro.vivo.market.name",
                "ro.config.marketing_name",
            )
            val displayDeviceName = when {
                marketName.isNotBlank() -> marketName
                brand.isNotBlank() && modelCode.isNotBlank() &&
                    !modelCode.contains(brand, ignoreCase = true) -> "$brand $modelCode"
                modelCode.isNotBlank() -> modelCode
                else -> listOf(manufacturer, brand).firstOrNull { it.isNotBlank() } ?: "Android"
            }

            return DeviceEnvInfo(
                brand = brand,
                manufacturer = manufacturer,
                modelCode = modelCode,
                marketName = marketName,
                displayDeviceName = displayDeviceName,
                androidRelease = Build.VERSION.RELEASE.orEmpty(),
                androidSdk = Build.VERSION.SDK_INT,
                oemRomLabel = resolveOemRom(brand, manufacturer),
                buildDisplay = Build.DISPLAY.orEmpty(),
                appVersion = BuildConfig.VERSION_NAME,
                appVersionCode = BuildConfig.VERSION_CODE,
            )
        }

        private fun resolveOemRom(brand: String, manufacturer: String): String {
            val b = "$brand $manufacturer".lowercase()
            val hyperIncremental = firstProp("ro.mi.os.version.incremental")
            val hyperName = firstProp("ro.mi.os.version.name")
            val miui = firstProp("ro.miui.ui.version.name")
            if (hyperIncremental.isNotBlank() || hyperName.isNotBlank() || miui.isNotBlank() ||
                b.contains("xiaomi") || b.contains("redmi") || b.contains("poco")
            ) {
                return when {
                    hyperIncremental.isNotBlank() && hyperName.isNotBlank() &&
                        !hyperIncremental.contains(hyperName, ignoreCase = true) ->
                        "HyperOS $hyperName ($hyperIncremental)"
                    hyperIncremental.isNotBlank() -> "HyperOS $hyperIncremental"
                    hyperName.isNotBlank() -> "HyperOS $hyperName"
                    miui.isNotBlank() -> "MIUI $miui"
                    else -> Build.DISPLAY.orEmpty().ifBlank { "Xiaomi ROM" }
                }
            }

            val colorOs = firstProp(
                "ro.build.version.oplusrom",
                "ro.build.version.opporom",
                "ro.oppo.version",
            )
            val oxygen = firstProp("ro.oxygen.version", "ro.rom.version")
            if (colorOs.isNotBlank() || oxygen.isNotBlank() ||
                b.contains("oppo") || b.contains("realme") || b.contains("oneplus")
            ) {
                return when {
                    colorOs.isNotBlank() -> "ColorOS $colorOs"
                    oxygen.isNotBlank() -> "OxygenOS $oxygen"
                    else -> Build.DISPLAY.orEmpty().ifBlank { "ColorOS/OxygenOS" }
                }
            }

            val origin = firstProp("ro.vivo.os.build.display.id", "ro.vivo.os.name", "ro.vivo.os.version")
            if (origin.isNotBlank() || b.contains("vivo") || b.contains("iqoo")) {
                return when {
                    origin.isBlank() -> Build.DISPLAY.orEmpty().ifBlank { "OriginOS" }
                    origin.contains("Origin", ignoreCase = true) ||
                        origin.contains("Funtouch", ignoreCase = true) -> origin
                    else -> "OriginOS/Funtouch $origin"
                }
            }

            val emui = firstProp("ro.build.version.emui", "ro.huawei.build.display.id")
            val magic = firstProp("ro.build.version.magic", "ro.honor.build.display.id")
            if (emui.isNotBlank() || magic.isNotBlank() || b.contains("huawei") || b.contains("honor")) {
                return when {
                    magic.isNotBlank() -> "MagicOS $magic"
                    emui.isNotBlank() -> "EMUI/Harmony $emui"
                    else -> Build.DISPLAY.orEmpty().ifBlank { "Harmony/EMUI" }
                }
            }

            val oneUi = firstProp("ro.build.version.oneui", "ro.build.version.sem")
            if (oneUi.isNotBlank() || b.contains("samsung")) {
                return if (oneUi.isNotBlank()) "One UI $oneUi" else Build.DISPLAY.orEmpty().ifBlank { "One UI" }
            }

            if (b.contains("google") || b.contains("pixel")) {
                return Build.DISPLAY.orEmpty().ifBlank { "Pixel / AOSP" }
            }

            return Build.DISPLAY.orEmpty().ifBlank {
                firstProp("ro.build.display.id").ifBlank { "OEM ROM unknown" }
            }
        }

        private fun firstProp(vararg keys: String): String {
            for (key in keys) {
                val v = systemProperty(key)
                if (v.isNotBlank()) return v.trim()
            }
            return ""
        }

        private fun systemProperty(key: String): String {
            val viaReflect = runCatching {
                val clazz = Class.forName("android.os.SystemProperties")
                val get = clazz.getMethod("get", String::class.java, String::class.java)
                (get.invoke(null, key, "") as? String).orEmpty()
            }.getOrDefault("")
            if (viaReflect.isNotBlank()) return viaReflect

            return runCatching {
                val proc = ProcessBuilder("getprop", key)
                    .redirectErrorStream(true)
                    .start()
                BufferedReader(InputStreamReader(proc.inputStream)).use { it.readLine().orEmpty() }
                    .also { proc.destroy() }
            }.getOrDefault("").trim()
        }
    }
}
