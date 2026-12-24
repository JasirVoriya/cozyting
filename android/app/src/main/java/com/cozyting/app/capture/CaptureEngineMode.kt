package com.cozyting.app.capture

import android.content.Context
import com.cozyting.app.R

/**
 * Android 音频采集引擎模式（仅 Android 端生效；iOS 端由 ReplayKit 承载）。
 */
enum class CaptureEngineMode(val id: String, val labelZh: String, val labelRes: Int) {
    /** 兼容旧机：MediaProjection + AudioPlaybackCapture（API 29+，零前置配置；面向不支持无感的旧系统）。 */
    STANDARD("standard", "兼容模式（旧机投屏）", R.string.engine_standard),

    /** 主流推荐：内置无线调试无感采集（App 内置无线 ADB 点火 uid=2000，API 30+，零外部 App 依赖）。 */
    WIRELESS_DEBUG("wireless_debug", "无感模式（推荐）", R.string.engine_wireless_debug),
    ;

    fun label(context: Context): String = context.getString(labelRes)

    companion object {
        fun fromId(raw: String?): CaptureEngineMode =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: STANDARD

        /**
         * 按 Android 系统版本自动决定默认采集引擎：
         * - Android 13+ (API 33+)：原生支持单 App 隔离无感采集与真单 App 本机静音 → 默认 [WIRELESS_DEBUG]；
         * - Android 10–12 (API 29–32)：API 29 不支持 shell 抓音，API 30–32 仅支持全局 REMOTE_SUBMIX
         *   （为守住 Fail-Closed 单 App 默认红线，不自动默认全局捕获）→ 默认 [STANDARD]，用户可在设置中显式切换。
         */
        fun defaultForSdkInt(sdkInt: Int): CaptureEngineMode =
            if (CaptureEngineCapabilities.forSdkInt(sdkInt).supportsShellSingleAppPolicy) {
                WIRELESS_DEBUG
            } else {
                STANDARD
            }
    }
}

/**
 * 无感采集作用域模式（遵守 Fail-Closed 红线：绝不将单 App 请求静默降级为全局媒体）。
 */
enum class CaptureScopeMode(val id: String, val labelZh: String, val labelRes: Int) {
    /** 严格单 App UID 隔离（Android 13+ AudioPolicy RULE_MATCH_UID）。 */
    SINGLE_APP("single_app", "单 App 隔离", R.string.scope_single_app),

    /** 显式全局媒体捕获（Android 13+ 媒体 USAGE 路由 / Android 11–12 REMOTE_SUBMIX）。 */
    GLOBAL_MEDIA("global_media", "全局媒体（显式）", R.string.scope_global_media),
    ;

    fun label(context: Context): String = context.getString(labelRes)

    companion object {
        fun fromId(raw: String?): CaptureScopeMode =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: SINGLE_APP
    }
}

/**
 * 无感采集引擎的授权点火方式（仅 Android 端无感模式生效）。
 * - [WIRELESS_DEBUG]：内置无线调试（默认，零外部 App 依赖）；
 * - [SHIZUKU]：Shizuku UserService（一次授权重启前保持可用，支持热点与切网场景，兼容 ADB/Root 模式与 Sui）；
 * - [ROOT]：直接经标准 `su` 提权（免开开发者选项与无线调试，兼容 Magisk / KernelSU / APatch）。
 */
enum class ShellAuthMethod(val id: String, val labelZh: String, val labelRes: Int) {
    WIRELESS_DEBUG("wireless_debug", "无线调试", R.string.shell_auth_wireless_debug),
    SHIZUKU("shizuku", "Shizuku", R.string.shell_auth_shizuku),
    ROOT("root", "Root", R.string.shell_auth_root),
    ;

    fun label(context: Context): String = context.getString(labelRes)

    companion object {
        fun fromId(raw: String?): ShellAuthMethod =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: WIRELESS_DEBUG
    }
}

/**
 * 按 Android API 级别严格分层的采集能力声明（与 docs/ANDROID_WIRELESS_DEBUG_CAPTURE_DESIGN.md 对齐）。
 */
data class CaptureEngineCapabilities(
    val sdkInt: Int,
    val supportsWirelessDebugEngine: Boolean,
    val supportsShellSingleAppPolicy: Boolean,
    val supportsShellGlobalSubmix: Boolean,
    val supportsTrueSingleAppLocalMute: Boolean,
) {
    enum class RejectionCode {
        API29_UNSUPPORTED,
        UNPAIRED,
        SHIZUKU_UNAVAILABLE,
        SHIZUKU_PERMISSION_REQUIRED,
        SINGLE_APP_API30_UNSUPPORTED,
    }

    val tierSummaryZh: String
        get() = when {
            supportsShellSingleAppPolicy ->
                "Android 13+：免投屏弹窗 · 支持单 App 隔离与独立静音"
            supportsShellGlobalSubmix ->
                "Android 11–12：免投屏弹窗 · 仅支持显式全局媒体（不支持单 App 隔离）"
            else ->
                "Android 10：不支持无感采集，请使用兼容模式（旧机投屏）"
        }

    fun tierSummary(context: Context): String = when {
        supportsShellSingleAppPolicy -> context.getString(R.string.engine_tier_api33)
        supportsShellGlobalSubmix -> context.getString(R.string.engine_tier_api30)
        else -> context.getString(R.string.engine_tier_api29)
    }

    sealed class ValidationResult {
        data class Allowed(
            val effectiveEngine: CaptureEngineMode,
            val effectiveScope: CaptureScopeMode,
            val usesTrueSingleAppMute: Boolean,
            val effectiveAuthMethod: ShellAuthMethod = ShellAuthMethod.WIRELESS_DEBUG,
        ) : ValidationResult()

        data class Rejected(
            val messageZh: String,
            val code: RejectionCode = RejectionCode.UNPAIRED,
            val sdkInt: Int = 0,
        ) : ValidationResult() {
            fun message(context: Context): String = when (code) {
                RejectionCode.API29_UNSUPPORTED -> context.getString(R.string.engine_reject_api29, sdkInt)
                RejectionCode.UNPAIRED -> context.getString(R.string.engine_reject_unpaired)
                RejectionCode.SHIZUKU_UNAVAILABLE -> context.getString(R.string.engine_reject_shizuku_unavailable)
                RejectionCode.SHIZUKU_PERMISSION_REQUIRED -> context.getString(R.string.engine_reject_shizuku_permission)
                RejectionCode.SINGLE_APP_API30_UNSUPPORTED ->
                    context.getString(R.string.engine_reject_single_app_api30, sdkInt)
            }
        }
    }

    /**
     * 严格 Fail-Closed 校验：任何能力不满足一律显式拒绝并给出可执行提示，绝不静默退化为全局捕获。
     */
    fun validate(
        requestedEngine: CaptureEngineMode,
        requestedScope: CaptureScopeMode,
        hasPairedCertificate: Boolean,
        keepLocalOutput: Boolean,
        shellAuthMethod: ShellAuthMethod = ShellAuthMethod.WIRELESS_DEBUG,
        shizukuBinderReady: Boolean = false,
        shizukuPermissionGranted: Boolean = false,
    ): ValidationResult {
        if (requestedEngine == CaptureEngineMode.STANDARD) {
            return ValidationResult.Allowed(
                effectiveEngine = CaptureEngineMode.STANDARD,
                effectiveScope = CaptureScopeMode.SINGLE_APP,
                usesTrueSingleAppMute = false,
                effectiveAuthMethod = shellAuthMethod,
            )
        }
        if (!supportsWirelessDebugEngine) {
            return ValidationResult.Rejected(
                messageZh = "当前系统为 Android 10（API $sdkInt），不支持无感采集，请在设置中使用「兼容模式（旧机投屏）」",
                code = RejectionCode.API29_UNSUPPORTED,
                sdkInt = sdkInt,
            )
        }
        when (shellAuthMethod) {
            ShellAuthMethod.WIRELESS_DEBUG -> {
                if (!hasPairedCertificate) {
                    return ValidationResult.Rejected(
                        messageZh = "内置无线调试尚未完成首次配对，请按 5 步向导开启悬浮窗与无线调试，并在顶部浮动数字键盘输入 6 位配对码",
                        code = RejectionCode.UNPAIRED,
                        sdkInt = sdkInt,
                    )
                }
            }
            ShellAuthMethod.SHIZUKU -> {
                if (!shizukuBinderReady) {
                    return ValidationResult.Rejected(
                        messageZh = "Shizuku 服务未运行或尚未安装，请先启动 Shizuku 后重试，或在设置中切换授权方式",
                        code = RejectionCode.SHIZUKU_UNAVAILABLE,
                        sdkInt = sdkInt,
                    )
                }
                if (!shizukuPermissionGranted) {
                    return ValidationResult.Rejected(
                        messageZh = "尚未授予 Shizuku 权限，请授权后重试",
                        code = RejectionCode.SHIZUKU_PERMISSION_REQUIRED,
                        sdkInt = sdkInt,
                    )
                }
            }
            ShellAuthMethod.ROOT -> {
                // Root 授权不在预检期静默调用 su（兼容 KernelSU 隐藏 su 并避免启动期频繁弹窗），
                // 实际点火时由 RootHelperLauncher 执行 su 并 Fail-Closed 反馈结果。
            }
        }
        if (requestedScope == CaptureScopeMode.SINGLE_APP && !supportsShellSingleAppPolicy) {
            return ValidationResult.Rejected(
                messageZh = "Android 11–12（API $sdkInt）不支持 shell 单 App 隔离（Fail-Closed 已拒绝静默退化）；请在设置中显式切换为「全局媒体」或改用「兼容模式（旧机投屏）」",
                code = RejectionCode.SINGLE_APP_API30_UNSUPPORTED,
                sdkInt = sdkInt,
            )
        }
        val trueSingleAppMute = requestedScope == CaptureScopeMode.SINGLE_APP &&
            supportsTrueSingleAppLocalMute &&
            !keepLocalOutput
        return ValidationResult.Allowed(
            effectiveEngine = CaptureEngineMode.WIRELESS_DEBUG,
            effectiveScope = requestedScope,
            usesTrueSingleAppMute = trueSingleAppMute,
            effectiveAuthMethod = shellAuthMethod,
        )
    }

    companion object {
        fun forSdkInt(sdkInt: Int): CaptureEngineCapabilities = CaptureEngineCapabilities(
            sdkInt = sdkInt,
            supportsWirelessDebugEngine = sdkInt >= 30,
            supportsShellSingleAppPolicy = sdkInt >= 33,
            supportsShellGlobalSubmix = sdkInt >= 30,
            supportsTrueSingleAppLocalMute = sdkInt >= 33,
        )
    }
}
