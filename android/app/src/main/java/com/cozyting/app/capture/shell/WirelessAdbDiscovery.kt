package com.cozyting.app.capture.shell

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.cozyting.app.diag.AppLog
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 通过 Android 原生 `NsdManager` 发现本机无线调试的配对端口（`_adb-tls-pairing._tcp.`）
 * 与连接端口（`_adb-tls-connect._tcp.`），并优先过滤为本机 IP 地址，防止误连同局域网其他手机。
 */
class WirelessAdbDiscovery(context: Context) {
    companion object {
        private const val TAG = "MiPlayWirelessAdb"
        const val SERVICE_PAIRING = "_adb-tls-pairing._tcp."
        const val SERVICE_CONNECT = "_adb-tls-connect._tcp."
        internal const val DEFAULT_FALLBACK_WAIT_MS = 1_200L
        internal const val DEFAULT_MAX_CANDIDATES = 8
        private const val MAX_RESOLVE_RETRIES = 2
        private const val MAX_PENDING_RESOLVES = 16

        fun collectLocalIpv4Addresses(): Set<String> {
            val result = linkedSetOf("127.0.0.1")
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
                while (ifaces.hasMoreElements()) {
                    val nif = ifaces.nextElement()
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address) {
                            addr.hostAddress?.let { result.add(it) }
                        }
                    }
                }
            }
            return result
        }

        internal fun toLocalEndpointOrNull(
            host: String?,
            port: Int,
            serviceName: String?,
            localIps: Set<String>,
        ): Endpoint? {
            if (host.isNullOrBlank() || port !in 1..65535) return null
            if (host !in localIps) return null
            return Endpoint("127.0.0.1", port, serviceName.orEmpty())
        }

        internal fun shouldStopFallback(error: WirelessAdbShellClient.ShellResult.Error): Boolean =
            error.kind == WirelessAdbShellClient.ErrorKind.CERT_UNTRUSTED

        internal fun selectPreferredError(
            current: Pair<Endpoint, WirelessAdbShellClient.ShellResult.Error>?,
            candidateEndpoint: Endpoint,
            candidateError: WirelessAdbShellClient.ShellResult.Error,
        ): Pair<Endpoint, WirelessAdbShellClient.ShellResult.Error> {
            if (current == null) return candidateEndpoint to candidateError
            val curRank = errorPriority(current.second.kind)
            val newRank = errorPriority(candidateError.kind)
            return if (newRank >= curRank) candidateEndpoint to candidateError else current
        }

        private fun errorPriority(kind: WirelessAdbShellClient.ErrorKind): Int = when (kind) {
            WirelessAdbShellClient.ErrorKind.CERT_UNTRUSTED -> 3
            WirelessAdbShellClient.ErrorKind.HANDSHAKE_INCOMPLETE -> 2
            WirelessAdbShellClient.ErrorKind.CONNECTION_FAILED -> 1
        }

        /**
         * 流式发现并依次尝试所有本机候选端口：
         * - 首个候选若为存活端口，立即直连成功（零额外等待延迟）；
         * - 若 `NsdManager` 先吐出缓存的已失效旧端口（如 `ECONNREFUSED`），继续消费同批或随后解析到的
         *   其余本机存活端口，避免单次拒绝连接直接中止；
         * - 若命中 `CERT_UNTRUSTED`（说明本机 `adbd` 已响应并明确拒绝证书），立即中止回退并保留证书错误分类。
         */
        internal fun discoverAndRunShellWithSource(
            timeoutMs: Long = 3_500L,
            fallbackWaitAfterFailureMs: Long = DEFAULT_FALLBACK_WAIT_MS,
            maxCandidates: Int = DEFAULT_MAX_CANDIDATES,
            startSource: (onFound: (Endpoint) -> Unit) -> AutoCloseable,
            onAttempting: (Endpoint) -> Unit = {},
            attempt: (Endpoint) -> WirelessAdbShellClient.ShellResult,
        ): ShellDiscoveryResult {
            val safeTimeoutMs = timeoutMs.coerceAtLeast(0L)
            val safeFallbackWaitMs = fallbackWaitAfterFailureMs.coerceAtLeast(0L)
            val safeMaxCandidates = maxCandidates.coerceAtLeast(1)

            val queue = LinkedBlockingQueue<Endpoint>()
            val seenEndpoints = ConcurrentHashMap.newKeySet<Pair<String, Int>>()
            val closed = AtomicBoolean(false)

            val sourceHandle = startSource { ep ->
                if (closed.get()) return@startSource
                if (ep.host.isBlank() || ep.port !in 1..65535) return@startSource
                if (seenEndpoints.add(ep.host to ep.port)) {
                    queue.offer(ep)
                }
            }

            val discoveryDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(safeTimeoutMs)
            var fallbackDeadlineNs = discoveryDeadlineNs
            var attemptedCount = 0
            var bestFailure: Pair<Endpoint, WirelessAdbShellClient.ShellResult.Error>? = null

            return try {
                while (attemptedCount < safeMaxCandidates) {
                    val endpoint = queue.poll() ?: run {
                        val activeDeadlineNs = if (attemptedCount == 0) discoveryDeadlineNs else fallbackDeadlineNs
                        val remainingNs = activeDeadlineNs - System.nanoTime()
                        if (remainingNs <= 0L) {
                            null
                        } else {
                            queue.poll(remainingNs, TimeUnit.NANOSECONDS)
                        }
                    } ?: break

                    attemptedCount++
                    onAttempting(endpoint)
                    when (val res = attempt(endpoint)) {
                        is WirelessAdbShellClient.ShellResult.Ok -> {
                            return ShellDiscoveryResult.Connected(
                                endpoint = endpoint,
                                result = res,
                                failedAttempts = attemptedCount - 1,
                            )
                        }
                        is WirelessAdbShellClient.ShellResult.Error -> {
                            bestFailure = selectPreferredError(bestFailure, endpoint, res)
                            if (shouldStopFallback(res)) {
                                return ShellDiscoveryResult.Failed(
                                    endpoint = endpoint,
                                    error = res,
                                    attemptedCount = attemptedCount,
                                )
                            }
                            if (attemptedCount == 1) {
                                val nowNs = System.nanoTime()
                                val remainingDiscoveryNs = (discoveryDeadlineNs - nowNs).coerceAtLeast(0L)
                                val waitNs = minOf(
                                    remainingDiscoveryNs,
                                    TimeUnit.MILLISECONDS.toNanos(safeFallbackWaitMs),
                                )
                                fallbackDeadlineNs = nowNs + waitNs
                            }
                            AppLog.w(
                                TAG,
                                "wireless ADB candidate ${endpoint.host}:${endpoint.port} failed " +
                                    "(attempt=$attemptedCount, kind=${res.kind}): ${res.detail ?: res.messageZh}",
                            )
                        }
                    }
                }

                val failure = bestFailure
                if (failure == null) {
                    ShellDiscoveryResult.NoServiceFound
                } else {
                    ShellDiscoveryResult.Failed(
                        endpoint = failure.first,
                        error = failure.second,
                        attemptedCount = attemptedCount,
                    )
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                val failure = bestFailure
                if (failure == null) {
                    ShellDiscoveryResult.NoServiceFound
                } else {
                    ShellDiscoveryResult.Failed(
                        endpoint = failure.first,
                        error = failure.second,
                        attemptedCount = attemptedCount,
                    )
                }
            } finally {
                closed.set(true)
                runCatching { sourceHandle.close() }
            }
        }
    }

    data class Endpoint(val host: String, val port: Int, val serviceName: String)

    sealed class ShellDiscoveryResult {
        data object NoServiceFound : ShellDiscoveryResult()
        data class Connected(
            val endpoint: Endpoint,
            val result: WirelessAdbShellClient.ShellResult.Ok,
            val failedAttempts: Int = 0,
        ) : ShellDiscoveryResult()
        data class Failed(
            val endpoint: Endpoint,
            val error: WirelessAdbShellClient.ShellResult.Error,
            val attemptedCount: Int = 1,
        ) : ShellDiscoveryResult()
    }

    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val active = AtomicBoolean(false)
    private val activeListener = AtomicReference<NsdManager.DiscoveryListener?>(null)
    private val activeWatchToken = AtomicReference<AtomicBoolean?>(null)
    private val latestEndpoint = AtomicReference<Endpoint?>(null)

    fun currentEndpoint(): Endpoint? = latestEndpoint.get()

    fun startWatching(serviceType: String, onFound: (Endpoint) -> Unit) {
        stopWatching()
        val mgr = nsd ?: return
        val localIps = collectLocalIpv4Addresses()
        val watchCancelled = AtomicBoolean(false)
        activeWatchToken.set(watchCancelled)

        val resolveLock = Any()
        val pendingResolves = ArrayDeque<Pair<NsdServiceInfo, Int>>()
        var inFlightResolves = 0

        fun resolveServiceInfo(serviceInfo: NsdServiceInfo, retryAttempt: Int) {
            if (watchCancelled.get()) return
            synchronized(resolveLock) {
                if (watchCancelled.get()) return
                inFlightResolves++
            }

            fun onResolveDone(retryInfo: NsdServiceInfo? = null, nextRetryAttempt: Int = 0) {
                val nextToRun: Pair<NsdServiceInfo, Int>? = synchronized(resolveLock) {
                    inFlightResolves = (inFlightResolves - 1).coerceAtLeast(0)
                    if (watchCancelled.get()) {
                        pendingResolves.clear()
                        null
                    } else {
                        if (retryInfo != null && pendingResolves.size < MAX_PENDING_RESOLVES) {
                            pendingResolves.addLast(retryInfo to nextRetryAttempt)
                        }
                        if (pendingResolves.isNotEmpty() && (retryInfo == null || inFlightResolves == 0)) {
                            pendingResolves.removeFirst()
                        } else {
                            null
                        }
                    }
                }
                if (nextToRun != null) {
                    resolveServiceInfo(nextToRun.first, nextToRun.second)
                }
            }

            @Suppress("DEPRECATION")
            val started = runCatching {
                mgr.resolveService(
                    serviceInfo,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                            AppLog.w(TAG, "NSD resolve failed ($serviceType): code=$errorCode")
                            val shouldRetry = errorCode == NsdManager.FAILURE_ALREADY_ACTIVE &&
                                retryAttempt < MAX_RESOLVE_RETRIES
                            if (shouldRetry) {
                                onResolveDone(info, retryAttempt + 1)
                            } else {
                                onResolveDone()
                            }
                        }

                        override fun onServiceResolved(info: NsdServiceInfo) {
                            try {
                                if (watchCancelled.get()) return
                                val host = info.host?.hostAddress ?: return
                                val port = info.port
                                if (port !in 1..65535) return
                                // 仅接受本机地址，避免同 Wi-Fi 下其他开启无线调试的设备干扰
                                val ep = toLocalEndpointOrNull(host, port, info.serviceName, localIps)
                                if (ep == null) {
                                    AppLog.i(TAG, "NSD skip non-local $serviceType at $host:$port")
                                    return
                                }
                                latestEndpoint.set(ep)
                                AppLog.i(TAG, "NSD resolved local $serviceType -> 127.0.0.1:$port")
                                onFound(ep)
                            } finally {
                                onResolveDone()
                            }
                        }
                    },
                )
            }.isSuccess
            if (!started) {
                onResolveDone()
            }
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                AppLog.i(TAG, "NSD startWatching: $regType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                resolveServiceInfo(serviceInfo, retryAttempt = 0)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val cur = latestEndpoint.get()
                if (cur != null && cur.serviceName == serviceInfo.serviceName) {
                    latestEndpoint.set(null)
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                watchCancelled.set(true)
                active.set(false)
                activeListener.compareAndSet(this, null)
                AppLog.w(TAG, "NSD start failed ($serviceType): code=$errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                active.set(false)
            }
        }
        activeListener.set(listener)
        active.set(true)
        runCatching {
            mgr.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            watchCancelled.set(true)
            active.set(false)
            activeListener.compareAndSet(listener, null)
        }
    }

    fun stopWatching() {
        activeWatchToken.getAndSet(null)?.set(true)
        val listener = activeListener.getAndSet(null)
        if (active.getAndSet(false) && listener != null) {
            runCatching { nsd?.stopServiceDiscovery(listener) }
        }
    }

    /** 一次性阻塞等待本机指定服务端口就绪（用于配对端口单次探测）。 */
    fun discoverOnce(serviceType: String, timeoutMs: Long = 3_500L): Endpoint? {
        val latch = CountDownLatch(1)
        val found = AtomicReference<Endpoint?>(null)
        startWatching(serviceType) { ep ->
            if (found.compareAndSet(null, ep)) {
                latch.countDown()
            }
        }
        return try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            found.get() ?: latestEndpoint.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } finally {
            stopWatching()
        }
    }

    /**
     * 流式发现本机无线调试连接端口并执行 Shell 命令；
     * 当 `NsdManager` 先解析出失效旧端口（`ECONNREFUSED` 等）时自动回退至同批次其余存活端口。
     */
    fun discoverAndRunShell(
        serviceType: String = SERVICE_CONNECT,
        timeoutMs: Long = 3_500L,
        fallbackWaitAfterFailureMs: Long = DEFAULT_FALLBACK_WAIT_MS,
        maxCandidates: Int = DEFAULT_MAX_CANDIDATES,
        onAttempting: (Endpoint) -> Unit = {},
        attempt: (Endpoint) -> WirelessAdbShellClient.ShellResult,
    ): ShellDiscoveryResult = discoverAndRunShellWithSource(
        timeoutMs = timeoutMs,
        fallbackWaitAfterFailureMs = fallbackWaitAfterFailureMs,
        maxCandidates = maxCandidates,
        startSource = { onFound ->
            startWatching(serviceType, onFound)
            AutoCloseable { stopWatching() }
        },
        onAttempting = onAttempting,
        attempt = attempt,
    )
}
