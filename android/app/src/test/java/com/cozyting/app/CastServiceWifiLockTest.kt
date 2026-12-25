package com.cozyting.app

import android.net.wifi.WifiManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowWifiManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 34], shadows = [CastServiceWifiLockTest.RecordingShadowWifiManager::class])
class CastServiceWifiLockTest {

    @Implements(WifiManager::class)
    class RecordingShadowWifiManager : ShadowWifiManager() {
        @Implementation
        override fun createWifiLock(lockType: Int, tag: String?): WifiManager.WifiLock {
            recordedLockTypes += lockType
            recordedTags += tag
            return super.createWifiLock(lockType, tag)
        }

        companion object {
            val recordedLockTypes = mutableListOf<Int>()
            val recordedTags = mutableListOf<String?>()

            fun reset() {
                recordedLockTypes.clear()
                recordedTags.clear()
            }
        }
    }

    @Test
    fun acquireLocks_usesWifiModeFullLowLatency_andReleaseLocksReleasesIt() {
        RecordingShadowWifiManager.reset()
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()

        service.acquireLocks()

        assertEquals(listOf(WifiManager.WIFI_MODE_FULL_LOW_LATENCY), RecordingShadowWifiManager.recordedLockTypes)
        assertEquals(listOf("miplay"), RecordingShadowWifiManager.recordedTags)

        val wifiLockField = CastService::class.java.getDeclaredField("wifiLock").apply { isAccessible = true }
        val lock = wifiLockField.get(service) as? WifiManager.WifiLock
        assertNotNull("wifiLock should be acquired", lock)
        assertTrue("wifiLock should be held after acquireLocks()", lock!!.isHeld)

        service.releaseLocks()
        assertFalse("wifiLock should be released after releaseLocks()", lock.isHeld)

        controller.destroy()
    }
}
