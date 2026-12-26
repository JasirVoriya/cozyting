package com.cozyting.app.compat

import android.content.ComponentName
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 34])
class Media3ServiceCompatTest {

    private fun registerService(
        packageName: String,
        serviceClassName: String,
        action: String,
        exported: Boolean,
    ) {
        val pm = RuntimeEnvironment.getApplication().packageManager
        val shadowPm = shadowOf(pm)
        val serviceInfo = ServiceInfo().apply {
            this.packageName = packageName
            this.name = serviceClassName
            this.exported = exported
        }
        shadowPm.addOrUpdateService(serviceInfo)
        shadowPm.addIntentFilterForService(
            ComponentName(packageName, serviceClassName),
            IntentFilter(action),
        )
    }

    @Test
    fun exportedMediaSessionService_returnsTrue() {
        val pm = RuntimeEnvironment.getApplication().packageManager
        val pkg = "com.example.media3player"
        registerService(
            packageName = pkg,
            serviceClassName = "$pkg.PlaybackService",
            action = "androidx.media3.session.MediaSessionService",
            exported = true,
        )

        assertEquals(true, Media3ServiceCompat.queryExportedMedia3Service(pm, pkg))
    }

    @Test
    fun exportedMediaLibraryService_returnsTrue() {
        val pm = RuntimeEnvironment.getApplication().packageManager
        val pkg = "com.example.media3library"
        registerService(
            packageName = pkg,
            serviceClassName = "$pkg.LibraryPlaybackService",
            action = "androidx.media3.session.MediaLibraryService",
            exported = true,
        )

        assertEquals(true, Media3ServiceCompat.queryExportedMedia3Service(pm, pkg))
    }

    @Test
    fun nonExportedMedia3Service_returnsFalse() {
        val pm = RuntimeEnvironment.getApplication().packageManager
        val pkg = "com.example.internalmedia3"
        registerService(
            packageName = pkg,
            serviceClassName = "$pkg.PrivatePlaybackService",
            action = "androidx.media3.session.MediaSessionService",
            exported = false,
        )

        assertEquals(false, Media3ServiceCompat.queryExportedMedia3Service(pm, pkg))
    }

    @Test
    fun regularPlayerWithoutMedia3Service_returnsFalse() {
        val pm = RuntimeEnvironment.getApplication().packageManager
        assertEquals(false, Media3ServiceCompat.queryExportedMedia3Service(pm, "com.example.regularmusic"))
        assertEquals(false, Media3ServiceCompat.queryExportedMedia3Service(pm, ""))
        assertEquals(false, Media3ServiceCompat.queryExportedMedia3Service(pm, "   "))
    }

    @Test
    fun queryFailure_returnsNullSafelyWithoutCrashing() {
        val securityResult = Media3ServiceCompat.queryExportedMedia3Service("com.example.blocked") {
            throw SecurityException("simulated visibility error")
        }
        assertNull(securityResult)

        val notFoundResult = Media3ServiceCompat.queryExportedMedia3Service("com.example.missing") {
            throw PackageManager.NameNotFoundException("com.example.missing")
        }
        assertNull(notFoundResult)
    }
}
