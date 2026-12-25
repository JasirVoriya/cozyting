package com.cozyting.app.capture.shell

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import com.cozyting.app.BuildConfig
import com.cozyting.app.R
import com.cozyting.app.capture.ShellAuthMethod
import com.cozyting.app.diag.AppLog
import com.cozyting.app.ui.AppLocaleManager
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 无感采集 Helper 点火器抽象：将「如何拉起特权 Helper 进程」与「127.0.0.1 环回音频采集与传输」彻底解耦。
 */
interface ShellHelperLauncher {
    val authMethod: ShellAuthMethod

    /** 伴生会话句柄（例如 Shizuku UserService 绑定），在采集停止或重建时释放。 */
    interface ActiveHandle {
        fun release()
    }

    sealed class LaunchOutcome {
        data class Launched(val handle: ActiveHandle? = null) : LaunchOutcome()
        data class Failed(val message: String) : LaunchOutcome()
    }

    /** 开环回监听端口前的快速前置检查；返回非 null 错误文案时立即中止，避免白开监听口。 */
    fun precheck(context: Context): String? = null

    /**
     * 在独立后台点火线程中执行，负责拉起 Helper 连回 `(127.0.0.1, ctlPort/pcmPort)` 并出示 `tokenHex`。
     */
    fun launch(
        context: Context,
        ctlPort: Int,
        pcmPort: Int,
        tokenHex: String,
        isRespawn: Boolean,
        handshakeDone: () -> Boolean,
        onEvent: (String) -> Unit,
    ): LaunchOutcome
}

object ShellHelperLaunchers {
    fun forMethod(method: ShellAuthMethod): ShellHelperLauncher = when (method) {
        ShellAuthMethod.WIRELESS_DEBUG -> WirelessAdbHelperLauncher
        ShellAuthMethod.SHIZUKU -> ShizukuHelperLauncher
        ShellAuthMethod.ROOT -> RootHelperLauncher
    }

    internal fun localizedString(context: Context, resId: Int, vararg args: Any): String = runCatching {
        val locCtx = AppLocaleManager.localizedContext(context)
        if (args.isEmpty()) locCtx.getString(resId) else locCtx.getString(resId, *args)
    }.getOrElse {
        if (args.isEmpty()) context.getString(resId) else context.getString(resId, *args)
    }
}

/** 内置无线调试点火器（默认，零外部 App 依赖）。 */
object WirelessAdbHelperLauncher : ShellHelperLauncher {
    private const val TAG = "WirelessAdbLauncher"
    override val authMethod: ShellAuthMethod = ShellAuthMethod.WIRELESS_DEBUG

    override fun precheck(context: Context): String? {
        val keyStore = PairingNotificationGuide.keyStore(context)
        if (!keyStore.isPaired()) {
            return ShellHelperLaunchers.localizedString(context, R.string.shell_err_not_paired)
        }
        return null
    }

    override fun launch(
        context: Context,
        ctlPort: Int,
        pcmPort: Int,
        tokenHex: String,
        isRespawn: Boolean,
        handshakeDone: () -> Boolean,
        onEvent: (String) -> Unit,
    ): ShellHelperLauncher.LaunchOutcome {
        val keyStore = PairingNotificationGuide.keyStore(context)
        if (!keyStore.isPaired()) {
            return ShellHelperLauncher.LaunchOutcome.Failed(
                ShellHelperLaunchers.localizedString(context, R.string.shell_err_not_paired),
            )
        }
        val apkPath = context.applicationInfo.sourceDir
        val cmd = ShellCaptureProtocol.buildAppProcessLaunchCommand(apkPath, ctlPort, pcmPort, tokenHex)
        val identity by lazy(LazyThreadSafetyMode.NONE) { keyStore.getOrCreateIdentity() }
        return when (
            val outcome = WirelessAdbDiscovery(context).discoverAndRunShell(
                serviceType = WirelessAdbDiscovery.SERVICE_CONNECT,
                timeoutMs = 3_500L,
                onAttempting = { endpoint ->
                    if (!isRespawn) {
                        onEvent(
                            ShellHelperLaunchers.localizedString(
                                context,
                                R.string.shell_event_launching_wireless,
                                endpoint.port,
                            ),
                        )
                    }
                },
                attempt = { endpoint ->
                    WirelessAdbShellClient.runShellCommand(endpoint.host, endpoint.port, identity, cmd)
                },
            )
        ) {
            is WirelessAdbDiscovery.ShellDiscoveryResult.NoServiceFound ->
                ShellHelperLauncher.LaunchOutcome.Failed(
                    ShellHelperLaunchers.localizedString(context, R.string.shell_err_no_wireless_service),
                )
            is WirelessAdbDiscovery.ShellDiscoveryResult.Failed -> {
                val launch = outcome.error
                AppLog.w(
                    TAG,
                    "wireless ADB ignite failed after ${outcome.attemptedCount} candidate(s) " +
                        "(endpoint=${outcome.endpoint.host}:${outcome.endpoint.port}, kind=${launch.kind}): " +
                        "${launch.detail ?: launch.messageZh}",
                )
                ShellHelperLauncher.LaunchOutcome.Failed(ShellCaptureBackend.formatShellError(context, launch))
            }
            is WirelessAdbDiscovery.ShellDiscoveryResult.Connected -> {
                if (outcome.failedAttempts > 0) {
                    AppLog.i(
                        TAG,
                        "wireless ADB ignite recovered via fallback endpoint " +
                            "${outcome.endpoint.host}:${outcome.endpoint.port} " +
                            "after ${outcome.failedAttempts} failed candidate(s)",
                    )
                }
                val out = outcome.result.output.trim()
                if (out.isNotEmpty() && !handshakeDone()) {
                    onEvent("无线调试点火输出：${out.take(120)}")
                }
                ShellHelperLauncher.LaunchOutcome.Launched()
            }
        }
    }
}

/** Shizuku `UserService` 点火器（一次授权重启前保持可用，兼容 ADB/Root 模式与 Sui）。 */
object ShizukuHelperLauncher : ShellHelperLauncher {
    private const val TAG = "ShizukuHelperLauncher"
    private const val BIND_TIMEOUT_MS = 4_500L
    override val authMethod: ShellAuthMethod = ShellAuthMethod.SHIZUKU

    override fun precheck(context: Context): String? {
        val snap = ShizukuAuthClient.queryStatus(context)
        return when (snap.status) {
            ShizukuAuthClient.Status.NOT_INSTALLED ->
                ShellHelperLaunchers.localizedString(context, R.string.shell_err_shizuku_not_installed)
            ShizukuAuthClient.Status.SERVICE_NOT_RUNNING ->
                ShellHelperLaunchers.localizedString(context, R.string.shell_err_shizuku_not_running)
            ShizukuAuthClient.Status.PERMISSION_REQUIRED ->
                ShellHelperLaunchers.localizedString(context, R.string.shell_err_shizuku_no_permission)
            ShizukuAuthClient.Status.GRANTED -> null
        }
    }

    override fun launch(
        context: Context,
        ctlPort: Int,
        pcmPort: Int,
        tokenHex: String,
        isRespawn: Boolean,
        handshakeDone: () -> Boolean,
        onEvent: (String) -> Unit,
    ): ShellHelperLauncher.LaunchOutcome {
        precheck(context)?.let { return ShellHelperLauncher.LaunchOutcome.Failed(it) }
        if (!isRespawn) {
            onEvent(ShellHelperLaunchers.localizedString(context, R.string.shell_event_launching_shizuku))
        }

        val args = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuShellHelperService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix("shell_audio_helper")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

        val latch = CountDownLatch(1)
        val serviceRef = AtomicReference<IShellHelperService?>(null)
        val connErrorRef = AtomicReference<String?>(null)
        val released = AtomicBoolean(false)

        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder != null && binder.pingBinder()) {
                    val svc = IShellHelperService.Stub.asInterface(binder)
                    serviceRef.set(svc)
                    if (released.get()) {
                        val stale = serviceRef.getAndSet(null)
                        runCatching { stale?.destroy() }
                        runCatching { Shizuku.unbindUserService(args, this, true) }
                    }
                } else {
                    connErrorRef.compareAndSet(null, "invalid binder")
                }
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                serviceRef.set(null)
            }
        }

        val handle = object : ShellHelperLauncher.ActiveHandle {
            override fun release() {
                if (!released.compareAndSet(false, true)) return
                val svc = serviceRef.getAndSet(null)
                runCatching { svc?.destroy() }
                runCatching { Shizuku.unbindUserService(args, connection, true) }
            }
        }

        return try {
            Shizuku.bindUserService(args, connection)
            val bound = latch.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val service = serviceRef.get()
            if (!bound || service == null) {
                handle.release()
                val detail = connErrorRef.get() ?: "bind timeout"
                AppLog.w(TAG, "Shizuku bindUserService failed: $detail")
                return ShellHelperLauncher.LaunchOutcome.Failed(
                    ShellHelperLaunchers.localizedString(context, R.string.shell_err_shizuku_bind_failed, detail),
                )
            }
            val uid = runCatching { service.uid }.getOrDefault(-1)
            AppLog.i(TAG, "Shizuku UserService connected (uid=$uid), starting helper")
            service.startHelper(ctlPort, pcmPort, tokenHex)
            ShellHelperLauncher.LaunchOutcome.Launched(handle)
        } catch (t: Throwable) {
            handle.release()
            val detail = t.message ?: t.javaClass.simpleName
            AppLog.w(TAG, "Shizuku ignite failed: $detail")
            ShellHelperLauncher.LaunchOutcome.Failed(
                ShellHelperLaunchers.localizedString(context, R.string.shell_err_shizuku_bind_failed, detail),
            )
        }
    }
}

/** Root (`su`) 点火器（零第三方 Root SDK；免开开发者选项与无线调试，兼容 Magisk / KernelSU / APatch）。 */
object RootHelperLauncher : ShellHelperLauncher {
    private const val TAG = "RootHelperLauncher"
    override val authMethod: ShellAuthMethod = ShellAuthMethod.ROOT

    internal fun formatRootError(context: Context, outcome: RootAuthClient.Outcome): String = when (outcome.kind) {
        RootAuthClient.ResultKind.NOT_FOUND ->
            ShellHelperLaunchers.localizedString(context, R.string.shell_err_root_not_found)
        RootAuthClient.ResultKind.DENIED ->
            ShellHelperLaunchers.localizedString(context, R.string.shell_err_root_denied)
        RootAuthClient.ResultKind.TIMEOUT ->
            ShellHelperLaunchers.localizedString(context, R.string.shell_err_root_timeout)
        else -> {
            val detail = outcome.detail.ifBlank { "exit=${outcome.exitCode}" }
            ShellHelperLaunchers.localizedString(context, R.string.shell_err_root_failed, detail)
        }
    }

    override fun launch(
        context: Context,
        ctlPort: Int,
        pcmPort: Int,
        tokenHex: String,
        isRespawn: Boolean,
        handshakeDone: () -> Boolean,
        onEvent: (String) -> Unit,
    ): ShellHelperLauncher.LaunchOutcome {
        val apkPath = context.applicationInfo.sourceDir
        val cmd = ShellCaptureProtocol.buildAppProcessLaunchCommand(apkPath, ctlPort, pcmPort, tokenHex)
        if (!isRespawn) {
            onEvent(ShellHelperLaunchers.localizedString(context, R.string.shell_event_launching_root))
        }
        val outcome = RootAuthClient.runSuCommand(cmd)
        return when (outcome.kind) {
            RootAuthClient.ResultKind.GRANTED -> {
                if (outcome.detail.isNotBlank() && !handshakeDone()) {
                    AppLog.i(TAG, "Root su launch output: ${outcome.detail.take(120)}")
                }
                ShellHelperLauncher.LaunchOutcome.Launched()
            }
            else -> {
                AppLog.w(TAG, "Root ignite failed (kind=${outcome.kind}, exit=${outcome.exitCode}): ${outcome.detail}")
                ShellHelperLauncher.LaunchOutcome.Failed(formatRootError(context, outcome))
            }
        }
    }
}
