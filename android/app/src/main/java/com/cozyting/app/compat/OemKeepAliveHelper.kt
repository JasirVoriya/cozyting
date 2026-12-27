package com.cozyting.app.compat

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.cozyting.app.R
import org.json.JSONObject
import java.util.Locale

/**
 * 零上报、纯本地的厂商 ROM 后台保活检测与安全多级回退跳转器。
 *
 * 针对 OriginOS / ColorOS / HyperOS / EMUI / MagicOS / Flyme 等厂商 ROM 在锁屏或后台下
 * 即使已开启标准电池优化豁免仍可能强断 TCP（`os error 103`）或静默回收进程的场景：
 * - 纯本地基于 `Build.*` 与系统属性识别 ROM 家族（不采集序列号/机型码/PII，零网络出网）；
 * - 按 ROM 优先级依次校验并尝试打开厂商后台耗电/自启动/启动管理页；
 * - 每一步均先校验 `resolveActivity` 并用 `runCatching` 捕获所有异常，始终平滑回退至
 *   标准电池优化或系统应用信息页，保证在任意机型与系统版本上永不崩溃。
 */
object OemKeepAliveHelper {

    enum class OemRomFamily {
        ORIGIN_OS,
        COLOR_OS,
        HYPER_OS,
        EMUI_HARMONY,
        MAGIC_OS,
        FLYME,
        GENERIC,
    }

    data class OemRomInfo(
        val family: OemRomFamily,
        /** 厂商 ROM 品牌名（如 OriginOS、ColorOS、HyperOS）；GENERIC 时为空字符串，展示时回退本地化文案。 */
        val romBrandName: String,
    ) {
        fun localizedDisplayName(context: Context): String =
            romBrandName.ifBlank { context.getString(R.string.oem_keepalive_rom_generic) }
    }

    enum class LaunchTargetKind {
        OEM_SETTINGS,
        BATTERY_OPTIMIZATION,
        APP_DETAILS,
    }

    data class LaunchCandidate(
        val kind: LaunchTargetKind,
        val label: String,
        val intent: Intent,
    )

    data class LaunchOutcome(
        val launched: Boolean,
        val targetKind: LaunchTargetKind?,
        val candidateLabel: String?,
    )

    data class DisconnectSignal(
        val isCircuitBroken: Boolean,
        val detail: String,
    )

    @Volatile
    private var cachedCurrentRom: OemRomInfo? = null

    /** 测试注入覆盖（默认 null 时走真实 ROM 检测）。 */
    @Volatile
    internal var romOverrideForTest: OemRomInfo? = null

    fun detectCurrentRom(): OemRomInfo {
        romOverrideForTest?.let { return it }
        cachedCurrentRom?.let { return it }
        val detected = detectRom(
            manufacturer = Build.MANUFACTURER.orEmpty(),
            brand = Build.BRAND.orEmpty(),
            display = Build.DISPLAY.orEmpty(),
            propReader = ::readSystemProperty,
        )
        cachedCurrentRom = detected
        return detected
    }

    internal fun clearCacheForTest() {
        cachedCurrentRom = null
        romOverrideForTest = null
    }

    /**
     * 纯函数 ROM 家族检测逻辑，供 JVM 单测直接覆盖所有厂商/属性组合。
     */
    fun detectRom(
        manufacturer: String,
        brand: String,
        display: String = "",
        propReader: (String) -> String = { "" },
    ): OemRomInfo {
        val normBrand = brand.trim().lowercase(Locale.ROOT)
        val normMfr = manufacturer.trim().lowercase(Locale.ROOT)
        val tokens = "$normBrand $normMfr"
        val normDisplay = display.trim()

        fun firstProp(vararg keys: String): String {
            for (k in keys) {
                val v = runCatching { propReader(k) }.getOrDefault("").trim()
                if (v.isNotBlank()) return v
            }
            return ""
        }

        // 1. vivo / iQOO -> OriginOS / FuntouchOS
        val vivoProp = firstProp(
            "ro.vivo.os.build.display.id",
            "ro.vivo.os.name",
            "ro.vivo.os.version",
            "ro.iqoo.os.build.display.id",
        )
        if (vivoProp.isNotBlank() || tokens.contains("vivo") || tokens.contains("iqoo")) {
            val combined = "$vivoProp $normDisplay"
            val label = if (combined.contains("funtouch", ignoreCase = true) &&
                !combined.contains("origin", ignoreCase = true)
            ) {
                "FuntouchOS"
            } else {
                "OriginOS"
            }
            return OemRomInfo(OemRomFamily.ORIGIN_OS, label)
        }

        // 2. OPPO / OnePlus / realme -> ColorOS / OxygenOS / realme UI
        val oplusProp = firstProp(
            "ro.build.version.oplusrom",
            "ro.build.version.opporom",
            "ro.oppo.version",
        )
        val realmeUiProp = firstProp("ro.build.version.realmeui")
        val oxygenProp = firstProp("ro.oxygen.version")
        val romVersionProp = firstProp("ro.rom.version")
        val romVersionIsOplus = romVersionProp.contains("oxygen", ignoreCase = true) ||
            romVersionProp.contains("coloros", ignoreCase = true) ||
            romVersionProp.contains("hydrogen", ignoreCase = true)
        if (oplusProp.isNotBlank() || realmeUiProp.isNotBlank() || oxygenProp.isNotBlank() ||
            romVersionIsOplus || tokens.contains("oppo") || tokens.contains("oneplus") || tokens.contains("realme")
        ) {
            val label = when {
                (oxygenProp.isNotBlank() || romVersionProp.contains("oxygen", ignoreCase = true)) &&
                    oplusProp.isBlank() -> "OxygenOS"
                realmeUiProp.isNotBlank() -> "realme UI"
                else -> "ColorOS"
            }
            return OemRomInfo(OemRomFamily.COLOR_OS, label)
        }

        // 3. Xiaomi / Redmi / POCO -> HyperOS / MIUI
        val hyperProp = firstProp("ro.mi.os.version.name", "ro.mi.os.version.incremental")
        val miuiProp = firstProp("ro.miui.ui.version.name", "ro.miui.ui.version.code")
        if (hyperProp.isNotBlank() || miuiProp.isNotBlank() ||
            tokens.contains("xiaomi") || tokens.contains("redmi") || tokens.contains("poco")
        ) {
            val label = when {
                hyperProp.isNotBlank() -> "HyperOS"
                miuiProp.isNotBlank() -> "MIUI"
                else -> "HyperOS / MIUI"
            }
            return OemRomInfo(OemRomFamily.HYPER_OS, label)
        }

        // 4. HONOR -> MagicOS（优先于 EMUI 检查，避免新版 MagicOS 残留 ro.build.version.emui 兼容属性误判）
        val magicProp = firstProp(
            "ro.build.version.magic",
            "ro.honor.build.display.id",
            "msc.config.magic.version",
        )
        val harmonyProp = firstProp("hw_sc.build.platform.version")
        val emuiProp = firstProp("ro.build.version.emui", "ro.huawei.build.display.id")
        if (magicProp.isNotBlank() ||
            (normMfr.contains("honor")) ||
            (normBrand.contains("honor") && harmonyProp.isBlank() && emuiProp.isBlank())
        ) {
            return OemRomInfo(OemRomFamily.MAGIC_OS, "MagicOS")
        }

        // 5. HUAWEI -> EMUI / HarmonyOS
        if (harmonyProp.isNotBlank() || emuiProp.isNotBlank() || tokens.contains("huawei")) {
            val label = if (harmonyProp.isNotBlank() || normDisplay.contains("harmony", ignoreCase = true)) {
                "HarmonyOS"
            } else {
                "EMUI / HarmonyOS"
            }
            return OemRomInfo(OemRomFamily.EMUI_HARMONY, label)
        }

        // 6. MEIZU -> Flyme
        val flymeProp = firstProp("ro.flyme.version.id")
        val displayIdProp = firstProp("ro.build.display.id")
        if (flymeProp.isNotBlank() ||
            displayIdProp.contains("flyme", ignoreCase = true) ||
            normDisplay.contains("flyme", ignoreCase = true) ||
            tokens.contains("meizu")
        ) {
            return OemRomInfo(OemRomFamily.FLYME, "Flyme")
        }

        return OemRomInfo(OemRomFamily.GENERIC, "")
    }

    fun stepStringResources(family: OemRomFamily): List<Int> = when (family) {
        OemRomFamily.ORIGIN_OS -> listOf(
            R.string.oem_keepalive_origin_step_1,
            R.string.oem_keepalive_origin_step_2,
            R.string.oem_keepalive_origin_step_3,
        )
        OemRomFamily.COLOR_OS -> listOf(
            R.string.oem_keepalive_color_step_1,
            R.string.oem_keepalive_color_step_2,
            R.string.oem_keepalive_color_step_3,
        )
        OemRomFamily.HYPER_OS -> listOf(
            R.string.oem_keepalive_hyper_step_1,
            R.string.oem_keepalive_hyper_step_2,
            R.string.oem_keepalive_hyper_step_3,
        )
        OemRomFamily.EMUI_HARMONY -> listOf(
            R.string.oem_keepalive_emui_step_1,
            R.string.oem_keepalive_emui_step_2,
            R.string.oem_keepalive_emui_step_3,
        )
        OemRomFamily.MAGIC_OS -> listOf(
            R.string.oem_keepalive_magic_step_1,
            R.string.oem_keepalive_magic_step_2,
            R.string.oem_keepalive_magic_step_3,
        )
        OemRomFamily.FLYME -> listOf(
            R.string.oem_keepalive_flyme_step_1,
            R.string.oem_keepalive_flyme_step_2,
            R.string.oem_keepalive_flyme_step_3,
        )
        OemRomFamily.GENERIC -> listOf(
            R.string.oem_keepalive_generic_step_1,
            R.string.oem_keepalive_generic_step_2,
            R.string.oem_keepalive_generic_step_3,
        )
    }

    fun localizedSteps(context: Context, family: OemRomFamily): List<String> =
        stepStringResources(family).map { context.getString(it) }

    fun localizedOpenButtonLabel(context: Context, rom: OemRomInfo): String =
        if (rom.family == OemRomFamily.GENERIC) {
            context.getString(R.string.oem_keepalive_open_btn_generic)
        } else {
            context.getString(R.string.oem_keepalive_open_btn, rom.localizedDisplayName(context))
        }

    /**
     * 为指定 ROM 构造按优先级排序的跳转候选列表，并始终在末尾追加标准系统回退项。
     */
    fun buildCandidates(
        family: OemRomFamily,
        packageName: String,
        appLabel: String = "",
        batteryOptimizationIgnored: Boolean = false,
        addNewTaskFlag: Boolean = false,
    ): List<LaunchCandidate> {
        val out = mutableListOf<LaunchCandidate>()

        fun componentCandidate(
            label: String,
            pkg: String,
            cls: String,
            extras: (Intent) -> Unit = {},
        ) {
            val intent = Intent().apply {
                component = ComponentName(pkg, cls)
                extras(this)
                if (addNewTaskFlag) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            out += LaunchCandidate(LaunchTargetKind.OEM_SETTINGS, label, intent)
        }

        when (family) {
            OemRomFamily.ORIGIN_OS -> {
                componentCandidate(
                    "vivo_iqoo_bg_startup",
                    "com.iqoo.secure",
                    "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
                )
                componentCandidate(
                    "vivo_abe_excessive_power",
                    "com.vivo.abe",
                    "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity",
                )
                componentCandidate(
                    "vivo_iqoo_whitelist",
                    "com.iqoo.secure",
                    "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
                )
                componentCandidate(
                    "vivo_perm_bg_startup",
                    "com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
                )
                componentCandidate(
                    "vivo_perm_tab",
                    "com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.PurviewTabActivity",
                )
                componentCandidate(
                    "vivo_iqoo_main",
                    "com.iqoo.secure",
                    "com.iqoo.secure.MainActivity",
                )
            }

            OemRomFamily.COLOR_OS -> {
                componentCandidate(
                    "oplus_power_usage_model",
                    "com.oplus.battery",
                    "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity",
                )
                componentCandidate(
                    "oplus_power_control",
                    "com.oplus.battery",
                    "com.oplus.powermanager.fuelgaue.PowerControlActivity",
                ) { it.putExtra("packageName", packageName) }
                componentCandidate(
                    "coloros_guard_power_usage",
                    "com.coloros.oppoguardelf",
                    "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity",
                )
                componentCandidate(
                    "coloros_guard_power_consumption",
                    "com.coloros.oppoguardelf",
                    "com.coloros.powermanager.fuelgaue.PowerConsumptionActivity",
                )
                componentCandidate(
                    "oplus_safecenter_startup",
                    "com.oplus.safecenter",
                    "com.oplus.safecenter.permission.startup.StartupAppListActivity",
                )
                componentCandidate(
                    "coloros_safecenter_startup",
                    "com.coloros.safecenter",
                    "com.coloros.safecenter.permission.startup.StartupAppListActivity",
                )
                componentCandidate(
                    "coloros_safecenter_startup_legacy",
                    "com.coloros.safecenter",
                    "com.coloros.safecenter.startupapp.StartupAppListActivity",
                )
                componentCandidate(
                    "oppo_safe_startup",
                    "com.oppo.safe",
                    "com.oppo.safe.permission.startup.StartupAppListActivity",
                )
            }

            OemRomFamily.HYPER_OS -> {
                componentCandidate(
                    "miui_powerkeeper_hidden_app",
                    "com.miui.powerkeeper",
                    "com.miui.powerkeeper.ui.HiddenAppsConfigActivity",
                ) {
                    it.putExtra("package_name", packageName)
                    if (appLabel.isNotBlank()) it.putExtra("package_label", appLabel)
                }
                componentCandidate(
                    "miui_autostart",
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity",
                )
                componentCandidate(
                    "miui_powerkeeper_list",
                    "com.miui.powerkeeper",
                    "com.miui.powerkeeper.ui.HiddenAppsContainerManagementActivity",
                )
                componentCandidate(
                    "miui_security_main",
                    "com.miui.securitycenter",
                    "com.miui.securityscan.MainActivity",
                )
            }

            OemRomFamily.EMUI_HARMONY -> {
                componentCandidate(
                    "huawei_startup_normal",
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                )
                componentCandidate(
                    "huawei_startup_control",
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity",
                )
                componentCandidate(
                    "huawei_protect_apps",
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.optimize.process.ProtectActivity",
                )
                componentCandidate(
                    "huawei_power_manager",
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.power.ui.HwPowerManagerActivity",
                )
            }

            OemRomFamily.MAGIC_OS -> {
                componentCandidate(
                    "honor_startup_normal",
                    "com.hihonor.systemmanager",
                    "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                )
                componentCandidate(
                    "honor_startup_control",
                    "com.hihonor.systemmanager",
                    "com.hihonor.systemmanager.appcontrol.activity.StartupAppControlActivity",
                )
                componentCandidate(
                    "honor_power_manager",
                    "com.hihonor.systemmanager",
                    "com.hihonor.systemmanager.power.ui.HwPowerManagerActivity",
                )
                componentCandidate(
                    "huawei_compat_startup_normal",
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                )
                componentCandidate(
                    "huawei_compat_startup_control",
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity",
                )
            }

            OemRomFamily.FLYME -> {
                componentCandidate(
                    "meizu_power_permission",
                    "com.meizu.safe",
                    "com.meizu.safe.powerui.PowerAppPermissionActivity",
                )
                componentCandidate(
                    "meizu_smart_bg",
                    "com.meizu.safe",
                    "com.meizu.safe.permission.SmartBGActivity",
                )
                out += LaunchCandidate(
                    kind = LaunchTargetKind.OEM_SETTINGS,
                    label = "meizu_show_appsec",
                    intent = Intent("com.meizu.safe.security.SHOW_APPSEC").apply {
                        putExtra("packageName", packageName)
                        if (addNewTaskFlag) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                )
            }

            OemRomFamily.GENERIC -> Unit
        }

        val requestBatteryIntent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName"),
        ).apply {
            if (addNewTaskFlag) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val batteryListIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            if (addNewTaskFlag) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val appDetailsIntent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName"),
        ).apply {
            if (addNewTaskFlag) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        // 若已豁免标准电池优化，回退时优先跳应用信息页（便于直达电池→不受限制），避免弹出无效果的标准豁免请求
        if (batteryOptimizationIgnored) {
            out += LaunchCandidate(LaunchTargetKind.APP_DETAILS, "app_details", appDetailsIntent)
            out += LaunchCandidate(LaunchTargetKind.BATTERY_OPTIMIZATION, "battery_opt_list", batteryListIntent)
            out += LaunchCandidate(LaunchTargetKind.BATTERY_OPTIMIZATION, "battery_opt_request", requestBatteryIntent)
        } else {
            out += LaunchCandidate(LaunchTargetKind.BATTERY_OPTIMIZATION, "battery_opt_request", requestBatteryIntent)
            out += LaunchCandidate(LaunchTargetKind.BATTERY_OPTIMIZATION, "battery_opt_list", batteryListIntent)
            out += LaunchCandidate(LaunchTargetKind.APP_DETAILS, "app_details", appDetailsIntent)
        }

        return out
    }

    /**
     * 按候选顺序尝试解析并启动第一个可用界面；任何 `ActivityNotFoundException` / `SecurityException` /
     * `Throwable` 都会被吞并并平滑尝试下一个回退项，永不向外抛出异常。
     */
    fun launchFirstAvailable(
        candidates: List<LaunchCandidate>,
        canResolve: (Intent) -> Boolean,
        startIntent: (Intent) -> Unit,
    ): LaunchOutcome {
        for (candidate in candidates) {
            val resolvable = runCatching { canResolve(candidate.intent) }.getOrDefault(false)
            if (!resolvable) continue
            val started = runCatching { startIntent(candidate.intent) }.isSuccess
            if (started) {
                return LaunchOutcome(
                    launched = true,
                    targetKind = candidate.kind,
                    candidateLabel = candidate.label,
                )
            }
        }
        return LaunchOutcome(launched = false, targetKind = null, candidateLabel = null)
    }

    /**
     * 在真实 Android `Context` 上按当前 ROM 尝试一键直达厂商后台保活页（含完整多级回退）。
     */
    @Suppress("DEPRECATION")
    fun openKeepAliveSettings(
        context: Context,
        rom: OemRomInfo = detectCurrentRom(),
    ): LaunchOutcome {
        val pm = context.packageManager
        val batteryIgnored = runCatching {
            val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            power?.isIgnoringBatteryOptimizations(context.packageName) == true
        }.getOrDefault(false)
        val appLabel = runCatching {
            context.applicationInfo.loadLabel(pm).toString()
        }.getOrDefault("")
        val candidates = buildCandidates(
            family = rom.family,
            packageName = context.packageName,
            appLabel = appLabel,
            batteryOptimizationIgnored = batteryIgnored,
            addNewTaskFlag = context !is Activity,
        )
        return launchFirstAvailable(
            candidates = candidates,
            canResolve = { intent -> pm.resolveActivity(intent, 0) != null },
            startIntent = { intent -> context.startActivity(intent) },
        )
    }

    /**
     * 判断失败文案是否符合后台被杀、锁屏断网（如 `os error 103`）或连接意外中断特征。
     * 用于在主界面异常横幅上按需展示非侵入式「设置后台保活」快捷入口，不对无关错误制造噪音。
     */
    fun isBackgroundDisconnectError(message: String?): Boolean {
        val raw = message?.trim().orEmpty()
        if (raw.isEmpty()) return false
        val lower = raw.lowercase(Locale.ROOT)
        val keywords = listOf(
            "os error 103",
            "econnaborted",
            "connection abort",
            "os error 104",
            "econnreset",
            "connection reset",
            "os error 32",
            "broken pipe",
            "os error 110",
            "etimedout",
            "timed out",
            "not alive",
            "unexpected eof",
            "被系统终止",
            "授权已撤销",
            "projection_revoked",
            "terminated by the system",
            "capture permission revoked",
            "システムによって終了",
            "后台",
            "熄屏",
            "锁屏",
            "helper 已退出",
            "helper exited",
        )
        return keywords.any { lower.contains(it) }
    }

    /**
     * 从实时 `stats` JSON 检测是否处于后台/锁屏引发的连接中断或重连状态。
     * 所有已选音箱恢复 `streaming` 后返回 `null`，避免持续打扰用户。
     */
    fun detectBackgroundDisconnectInStats(stats: JSONObject?): DisconnectSignal? {
        if (stats == null) return null
        if (stats.optBoolean("external_takeover_paused", false) ||
            stats.optString("pause_reason", "").equals("external_takeover", ignoreCase = true)
        ) {
            return null
        }
        val receivers = stats.optJSONArray("receivers") ?: return null
        var reconnectingDetail: String? = null
        for (i in 0 until receivers.length()) {
            val rec = receivers.optJSONObject(i) ?: continue
            val externalTakeover = rec.optBoolean("external_takeover", false) ||
                rec.optString("phase", "").equals("taken_over", ignoreCase = true)
            if (externalTakeover) continue
            val uiState = rec.optString("ui_state", "").trim().lowercase(Locale.ROOT)
            val err = rec.optString("error", "").takeUnless { it == "null" }.orEmpty().trim()
            val reconnects = rec.optInt("reconnects", 0)
            if (uiState == "error") {
                return DisconnectSignal(isCircuitBroken = true, detail = err)
            }
            if (uiState == "reconnecting" && (reconnects >= 1 || isBackgroundDisconnectError(err))) {
                reconnectingDetail = err
            }
        }
        return reconnectingDetail?.let { DisconnectSignal(isCircuitBroken = false, detail = it) }
    }

    private fun readSystemProperty(key: String): String = runCatching {
        val clazz = Class.forName("android.os.SystemProperties")
        val get = clazz.getMethod("get", String::class.java, String::class.java)
        (get.invoke(null, key, "") as? String).orEmpty().trim()
    }.getOrDefault("")
}
