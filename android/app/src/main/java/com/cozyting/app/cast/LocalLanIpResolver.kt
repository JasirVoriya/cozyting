package com.cozyting.app.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 解析用于局域网 mDNS 绑定的本机 Wi-Fi / LAN IPv4 地址（API 29+ 兼容，零新增权限）。
 *
 * 优先级：
 * 1. 通过已有 `ACCESS_NETWORK_STATE` 权限的 `ConnectivityManager` 查找带 `TRANSPORT_WIFI` 且非 `TRANSPORT_VPN`
 *    网络的 `LinkProperties` IPv4（避免依赖 API 31 起废弃且在无定位权限高版本 Android 上可能返回 0 的
 *    `WifiManager.connectionInfo.ipAddress`）；
 * 2. 回退遍历 `NetworkInterface.getNetworkInterfaces()`，优先 `wlan*` / `eth*` / 热点接口并排除 VPN / 蜂窝口；
 * 3. 兜底回退旧版 `WifiManager.connectionInfo.ipAddress`；
 * 4. 均不可用时返回 `0.0.0.0`。
 */
object LocalLanIpResolver {
    data class ResolvedIp(val ip: String, val source: String)

    data class InterfaceCandidate(val name: String, val ip: String)

    private val EXCLUDED_IFACE_PREFIXES = listOf(
        "lo",
        "tun",
        "tap",
        "utun",
        "wg",
        "ppp",
        "rmnet",
        "v4-rmnet",
        "ccmni",
        "pdp",
        "clat",
        "dummy",
        "ipsec",
    )

    fun resolve(context: Context): ResolvedIp {
        val appCtx = context.applicationContext
        resolveFromConnectivityManager(appCtx)?.let { return it }
        resolveFromNetworkInterfaces()?.let { return it }
        resolveFromLegacyWifiManager(appCtx)?.let { return it }
        return ResolvedIp("0.0.0.0", "unspecified")
    }

    private fun resolveFromConnectivityManager(context: Context): ResolvedIp? {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
            val active = cm.activeNetwork
            if (active != null && isPlainWifiNetwork(cm, active)) {
                extractWifiIpv4(cm, active)?.let {
                    return ResolvedIp(it, "connectivity_active_wifi")
                }
            }
            @Suppress("DEPRECATION")
            val allNetworks = cm.allNetworks
            for (net in allNetworks) {
                if (net == active) continue
                if (isPlainWifiNetwork(cm, net)) {
                    extractWifiIpv4(cm, net)?.let {
                        return ResolvedIp(it, "connectivity_wifi")
                    }
                }
            }
            null
        }.getOrNull()
    }

    private fun isPlainWifiNetwork(cm: ConnectivityManager, network: Network): Boolean {
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    private fun extractWifiIpv4(cm: ConnectivityManager, network: Network): String? {
        val lp = cm.getLinkProperties(network) ?: return null
        val ips = lp.linkAddresses
            .mapNotNull { it.address as? Inet4Address }
            .mapNotNull { it.hostAddress }
            .filter { isUsableLanIpv4(it) }
        return selectPreferredIp(ips)
    }

    private fun resolveFromNetworkInterfaces(): ResolvedIp? {
        val candidates = mutableListOf<InterfaceCandidate>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!runCatching { nif.isUp && !nif.isLoopback }.getOrDefault(false)) continue
                val name = nif.name.orEmpty()
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address) {
                        val host = addr.hostAddress ?: continue
                        candidates += InterfaceCandidate(name = name, ip = host)
                    }
                }
            }
        }
        return selectPreferredInterfaceIp(candidates)
    }

    private fun resolveFromLegacyWifiManager(context: Context): ResolvedIp? {
        return runCatching {
            val wm = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
            @Suppress("DEPRECATION")
            val raw = wm.connectionInfo?.ipAddress ?: 0
            formatLittleEndianIpv4(raw)?.let { ResolvedIp(it, "wifi_manager_legacy") }
        }.getOrNull()
    }

    fun selectPreferredInterfaceIp(candidates: List<InterfaceCandidate>): ResolvedIp? {
        val best = candidates
            .filter { !isExcludedInterfaceName(it.name) && isUsableLanIpv4(it.ip) }
            .minByOrNull { interfacePriority(it.name, it.ip) }
            ?: return null
        val label = best.name.ifBlank { "unknown" }
        return ResolvedIp(best.ip, "network_interface:$label")
    }

    fun selectPreferredIp(ips: List<String>): String? =
        ips.filter { isUsableLanIpv4(it) }
            .minByOrNull { if (isRfc1918Private(it)) 0 else 1 }

    fun formatLittleEndianIpv4(rawIp: Int): String? {
        if (rawIp == 0) return null
        val ip = "${rawIp and 0xff}.${rawIp ushr 8 and 0xff}.${rawIp ushr 16 and 0xff}.${rawIp ushr 24 and 0xff}"
        return if (isUsableLanIpv4(ip)) ip else null
    }

    fun isUsableLanIpv4(ip: String): Boolean {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val a = octets[0]
        val b = octets[1]
        if (a == 0 || a == 127 || (a == 169 && b == 254)) return false
        if (a in 224..255) return false
        return true
    }

    internal fun isExcludedInterfaceName(name: String): Boolean {
        val lower = name.trim().lowercase()
        if (lower.isEmpty()) return false
        return EXCLUDED_IFACE_PREFIXES.any { prefix ->
            lower == prefix || lower.startsWith(prefix)
        }
    }

    internal fun interfacePriority(name: String, ip: String): Int {
        val lower = name.trim().lowercase()
        val ifaceRank = when {
            lower.startsWith("wlan") -> 0
            lower.startsWith("eth") || lower.startsWith("en") -> 1
            lower.startsWith("ap") || lower.startsWith("swlan") || lower.startsWith("softap") -> 2
            else -> 4
        }
        return ifaceRank * 10 + if (isRfc1918Private(ip)) 0 else 5
    }

    internal fun isRfc1918Private(ip: String): Boolean {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        return a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31)
    }
}
