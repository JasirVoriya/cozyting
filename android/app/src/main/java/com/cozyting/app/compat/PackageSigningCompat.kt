package com.cozyting.app.compat

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build

/**
 * 签名读取：使用 API28+ 的 GET_SIGNING_CERTIFICATES + 旧版 getPackageInfo(String,int) 重载。
 * 禁止仅调用 API33+ PackageInfoFlags 重载（在 API29 上方法不存在）。
 *
 * 未安装 APK（getPackageArchiveInfo）在 Android 9–12（API 28–32）AOSP 实现中仅在传入
 * GET_SIGNATURES 时才触发证书解析，因此通过 [ARCHIVE_SIGNING_FLAGS] 联合请求并在必要时回退单标志。
 */
object PackageSigningCompat {
    const val SIGNING_CERTS_SINCE = 28
    const val usesLegacyGetPackageInfoFlags = true

    @Suppress("DEPRECATION")
    const val ARCHIVE_SIGNING_FLAGS: Int =
        PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES

    fun packageInfoForSigning(pm: PackageManager, packageName: String): PackageInfo {
        @Suppress("DEPRECATION")
        return pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
    }

    /**
     * 读取未安装 APK 归档的签名信息（兼容 API 29+）。
     *
     * 1. 优先联合传入 `GET_SIGNING_CERTIFICATES or GET_SIGNATURES`，兼容 AOSP API 28–32
     *    仅在含 `GET_SIGNATURES` 时触发证书解析的实现，同时在支持 `signingInfo` 的系统上优先产出 `signingInfo`；
     * 2. 若部分 ROM 在联合标志下返回 null、抛出异常或未填充证书，则回退单标志 `GET_SIGNATURES` 再试一次。
     */
    fun packageArchiveInfoForSigning(pm: PackageManager, archiveFilePath: String): PackageInfo? =
        packageArchiveInfoForSigning(archiveFilePath) { path, flags ->
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(path, flags)
        }

    internal fun packageArchiveInfoForSigning(
        archiveFilePath: String,
        lookup: (archiveFilePath: String, flags: Int) -> PackageInfo?,
    ): PackageInfo? {
        val combined = runCatching { lookup(archiveFilePath, ARCHIVE_SIGNING_FLAGS) }.getOrNull()
        if (combined != null && !apkContentsSigners(combined).isNullOrEmpty()) {
            return combined
        }
        @Suppress("DEPRECATION")
        val legacy = runCatching { lookup(archiveFilePath, PackageManager.GET_SIGNATURES) }.getOrNull()
        if (legacy != null && !apkContentsSigners(legacy).isNullOrEmpty()) {
            return legacy
        }
        return combined ?: legacy
    }

    fun apkContentsSigners(pi: PackageInfo): Array<Signature>? {
        val modern = pi.signingInfo?.apkContentsSigners?.filterNotNull()?.toTypedArray()
        if (!modern.isNullOrEmpty()) {
            return modern
        }
        @Suppress("DEPRECATION")
        val legacy = pi.signatures?.filterNotNull()?.toTypedArray()
        if (!legacy.isNullOrEmpty()) {
            return legacy
        }
        return null
    }

    /** 文档/测试用：当前运行时是否具备签名证书 API。 */
    fun signingApisAvailable(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= SIGNING_CERTS_SINCE
}
