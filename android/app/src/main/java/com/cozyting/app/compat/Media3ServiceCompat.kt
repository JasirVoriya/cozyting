package com.cozyting.app.compat

import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import androidx.annotation.RequiresApi
import com.cozyting.app.cast.MediaControlDispatchPolicy

/**
 * 复用既有 `MAIN`/`LAUNCHER` 包可见性声明，通过 [PackageManager] 探测目标音源包是否导出了
 * AndroidX Media3 的 `MediaSessionService` / `MediaLibraryService`。
 *
 * 按 API 33 隔离 `PackageManager.ResolveInfoFlags`，保证 `minSdk = 29` 下 Lint `NewApi`（fatal）零告警。
 */
object Media3ServiceCompat {
    /**
     * 查询 [packageName] 是否导出了 Media3 会话服务。
     * 返回 `null` 表示系统查询发生异常（调用方应按 `false` 降级，且不写入缓存）。
     */
    fun queryExportedMedia3Service(pm: PackageManager, packageName: String): Boolean? =
        queryExportedMedia3Service(packageName) { intent -> queryIntentServices(pm, intent) }

    internal fun queryExportedMedia3Service(
        packageName: String,
        queryServices: (Intent) -> List<ResolveInfo>,
    ): Boolean? {
        if (packageName.isBlank()) return false
        var anySucceeded = false
        for (action in MediaControlDispatchPolicy.MEDIA3_SERVICE_ACTIONS) {
            val intent = Intent(action).setPackage(packageName)
            val resolved = runCatching { queryServices(intent) }.getOrNull() ?: continue
            anySucceeded = true
            if (resolved.any { it.serviceInfo?.exported == true }) {
                return true
            }
        }
        return if (anySucceeded) false else null
    }

    private fun queryIntentServices(pm: PackageManager, intent: Intent): List<ResolveInfo> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            queryIntentServicesApi33(pm, intent)
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentServices(intent, 0)
        }.orEmpty()

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun queryIntentServicesApi33(pm: PackageManager, intent: Intent): List<ResolveInfo> =
        pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0L))
}
