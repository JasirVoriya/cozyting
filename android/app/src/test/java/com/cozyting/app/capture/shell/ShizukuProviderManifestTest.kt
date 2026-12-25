package com.cozyting.app.capture.shell

import android.content.pm.PackageManager
import com.cozyting.app.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import rikka.shizuku.ShizukuProvider
import java.io.File

/**
 * 回归契约：确保合并后的 AndroidManifest 显式注册了 ShizukuProvider，
 * 以便 `shizuku_server` 能通过 `<applicationId>.shizuku` 投递 Binder，
 * 且 Release R8 不会裁剪/混淆 Shizuku 通道类。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShizukuProviderManifestTest {

    @Test
    fun mergedManifestRegistersShizukuProviderWithRequiredAttributes() {
        val app = RuntimeEnvironment.getApplication()
        val pm = app.packageManager
        val pkgInfo = pm.getPackageInfo(
            app.packageName,
            PackageManager.GET_PROVIDERS or PackageManager.GET_PERMISSIONS or PackageManager.GET_META_DATA,
        )

        val expectedAuthority = "${BuildConfig.APPLICATION_ID}.shizuku"
        if (!BuildConfig.IS_ACCEPTANCE) {
            assertEquals("com.cozyting.app.shizuku", expectedAuthority)
        }

        val provider = pkgInfo.providers?.firstOrNull {
            it.name == ShizukuProvider::class.java.name
        }
        assertNotNull(
            "ShizukuProvider must be declared in AndroidManifest.xml so shizuku_server can deliver the binder",
            provider,
        )
        provider!!
        assertEquals(expectedAuthority, provider.authority)
        assertTrue("ShizukuProvider must be exported for shizuku_server", provider.exported)
        assertTrue("ShizukuProvider must be enabled", provider.enabled)
        assertFalse("ShizukuProvider must have android:multiprocess=\"false\"", provider.multiprocess)
        assertEquals(
            "android.permission.INTERACT_ACROSS_USERS_FULL",
            provider.readPermission,
        )
        assertEquals(
            "android.permission.INTERACT_ACROSS_USERS_FULL",
            provider.writePermission,
        )

        // 验证 dev.rikka.shizuku:provider AAR 合并进来的权限与 V3 支持元数据也完整存在
        val requestedPerms = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertTrue(
            "Merged manifest should request moe.shizuku.manager.permission.API_V23",
            requestedPerms.contains("moe.shizuku.manager.permission.API_V23"),
        )
        assertTrue(
            "Merged manifest should include moe.shizuku.client.V3_SUPPORT=true metadata",
            pkgInfo.applicationInfo?.metaData?.getBoolean("moe.shizuku.client.V3_SUPPORT", false) == true,
        )

        // 验证 ShizukuProvider.attachInfo 接受当前 ProviderInfo（不会因 multiprocess/exported 配置错误抛异常）
        val instance = ShizukuProvider()
        instance.attachInfo(app, provider)
    }

    @Test
    fun proguardRulesProtectShizukuProviderAndBinderClasses() {
        val candidates = listOf(
            File("proguard-rules.pro"),
            File("app/proguard-rules.pro"),
            File("android/app/proguard-rules.pro"),
        )
        val proguard = candidates.firstOrNull { it.isFile }
        assertNotNull("proguard-rules.pro should exist", proguard)
        val rules = proguard!!.readText()
        assertTrue(rules.contains("-keep class rikka.shizuku.ShizukuProvider"))
        assertTrue(rules.contains("-keep class rikka.shizuku.**"))
        assertTrue(rules.contains("-keep class moe.shizuku.**"))
    }
}
