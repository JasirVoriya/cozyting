package com.cozyting.app.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalLanIpResolverTest {
    @Test
    fun isUsableLanIpv4_filtersLoopbackLinkLocalZeroAndMulticast() {
        assertTrue(LocalLanIpResolver.isUsableLanIpv4("192.0.2.10"))
        assertTrue(LocalLanIpResolver.isUsableLanIpv4("192.168.1.100"))
        assertTrue(LocalLanIpResolver.isUsableLanIpv4("10.0.0.5"))
        assertTrue(LocalLanIpResolver.isUsableLanIpv4("172.16.0.9"))

        assertFalse(LocalLanIpResolver.isUsableLanIpv4("0.0.0.0"))
        assertFalse(LocalLanIpResolver.isUsableLanIpv4("127.0.0.1"))
        assertFalse(LocalLanIpResolver.isUsableLanIpv4("169.254.12.34"))
        assertFalse(LocalLanIpResolver.isUsableLanIpv4("224.0.0.251"))
        assertFalse(LocalLanIpResolver.isUsableLanIpv4("999.0.0.1"))
        assertFalse(LocalLanIpResolver.isUsableLanIpv4(""))
    }

    @Test
    fun selectPreferredInterfaceIp_prefersWlanOverOthersAndExcludesVpnAndCellular() {
        val candidates = listOf(
            LocalLanIpResolver.InterfaceCandidate("lo", "127.0.0.1"),
            LocalLanIpResolver.InterfaceCandidate("tun0", "10.0.0.2"),
            LocalLanIpResolver.InterfaceCandidate("rmnet_data0", "10.10.1.5"),
            LocalLanIpResolver.InterfaceCandidate("v4-rmnet_data1", "192.0.2.40"),
            LocalLanIpResolver.InterfaceCandidate("ap0", "192.168.43.1"),
            LocalLanIpResolver.InterfaceCandidate("wlan0", "192.168.1.10"),
        )
        val resolved = LocalLanIpResolver.selectPreferredInterfaceIp(candidates)
        assertEquals(LocalLanIpResolver.ResolvedIp("192.168.1.10", "network_interface:wlan0"), resolved)
    }

    @Test
    fun selectPreferredInterfaceIp_returnsNullWhenOnlyVpnOrCellularPresent() {
        val candidates = listOf(
            LocalLanIpResolver.InterfaceCandidate("tun0", "10.0.0.2"),
            LocalLanIpResolver.InterfaceCandidate("wg0", "10.20.0.2"),
            LocalLanIpResolver.InterfaceCandidate("rmnet0", "100.64.0.5"),
            LocalLanIpResolver.InterfaceCandidate("ccmni0", "10.0.1.5"),
            LocalLanIpResolver.InterfaceCandidate("wlan0", "169.254.1.2"),
        )
        assertNull(LocalLanIpResolver.selectPreferredInterfaceIp(candidates))
    }

    @Test
    fun selectPreferredIp_prefersRfc1918OverPublicOrTestNet() {
        val chosen = LocalLanIpResolver.selectPreferredIp(listOf("192.0.2.10", "192.168.1.25"))
        assertEquals("192.168.1.25", chosen)
    }

    @Test
    fun formatLittleEndianIpv4_convertsValidIntAndRejectsZero() {
        assertNull(LocalLanIpResolver.formatLittleEndianIpv4(0))
        // 192.0.2.10 in Android WifiInfo little-endian int format
        val raw = 192 or (0 shl 8) or (2 shl 16) or (10 shl 24)
        assertEquals("192.0.2.10", LocalLanIpResolver.formatLittleEndianIpv4(raw))
    }
}
