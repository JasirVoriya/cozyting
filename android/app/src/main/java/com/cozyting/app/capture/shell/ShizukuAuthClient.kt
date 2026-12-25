package com.cozyting.app.capture.shell

import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import com.cozyting.app.compat.ShellCaptureCompat
import rikka.shizuku.Shizuku

/**
 * Shizuku 授权状态检测与权限申请封装。
 *
 * 所有对 `rikka.shizuku.Shizuku` 的调用均通过 `runCatching` 保护，
 * 确保未安装 Shizuku、Shizuku 未运行或 JVM/Robolectric 测试环境下永不抛异常。
 */
object ShizukuAuthClient {
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    const val REQ_SHIZUKU_PERMISSION = 4601

    enum class Status {
        NOT_INSTALLED,
        SERVICE_NOT_RUNNING,
        PERMISSION_REQUIRED,
        GRANTED,
    }

    data class StatusSnapshot(
        val status: Status,
        val uid: Int = -1,
        val serverVersion: Int = -1,
    ) {
        val binderReady: Boolean
            get() = status == Status.PERMISSION_REQUIRED || status == Status.GRANTED

        val permissionGranted: Boolean
            get() = status == Status.GRANTED

        val isRootMode: Boolean
            get() = uid == Process.ROOT_UID
    }

    internal fun evaluateSnapshot(
        binderReady: Boolean,
        isPreV11: Boolean,
        permissionGranted: Boolean,
        shizukuInstalled: Boolean,
        uid: Int,
        serverVersion: Int,
    ): StatusSnapshot {
        if (!binderReady || isPreV11) {
            return StatusSnapshot(
                status = if (shizukuInstalled) Status.SERVICE_NOT_RUNNING else Status.NOT_INSTALLED,
                uid = -1,
                serverVersion = -1,
            )
        }
        return StatusSnapshot(
            status = if (permissionGranted) Status.GRANTED else Status.PERMISSION_REQUIRED,
            uid = uid,
            serverVersion = serverVersion,
        )
    }

    fun queryStatus(context: Context): StatusSnapshot {
        val binderReady = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderReady) {
            return evaluateSnapshot(
                binderReady = false,
                isPreV11 = false,
                permissionGranted = false,
                shizukuInstalled = isShizukuInstalled(context),
                uid = -1,
                serverVersion = -1,
            )
        }
        val isPreV11 = runCatching { Shizuku.isPreV11() }.getOrDefault(false)
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
        val ver = runCatching { Shizuku.getVersion() }.getOrDefault(-1)
        return evaluateSnapshot(
            binderReady = true,
            isPreV11 = isPreV11,
            permissionGranted = granted,
            shizukuInstalled = true,
            uid = uid,
            serverVersion = ver,
        )
    }

    fun isShizukuInstalled(context: Context): Boolean =
        ShellCaptureCompat.isPackageInstalled(context, SHIZUKU_PACKAGE)

    fun requestPermission(requestCode: Int = REQ_SHIZUKU_PERMISSION): Boolean = runCatching {
        if (!Shizuku.pingBinder() || Shizuku.isPreV11()) return false
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return true
        Shizuku.requestPermission(requestCode)
        true
    }.getOrDefault(false)

    fun openShizukuApp(context: Context): Boolean = runCatching {
        val launch = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE) ?: return false
        launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launch)
        true
    }.getOrDefault(false)

    fun addPermissionResultListener(listener: Shizuku.OnRequestPermissionResultListener) {
        runCatching { Shizuku.addRequestPermissionResultListener(listener) }
    }

    fun removePermissionResultListener(listener: Shizuku.OnRequestPermissionResultListener) {
        runCatching { Shizuku.removeRequestPermissionResultListener(listener) }
    }

    fun addBinderListeners(
        onReceived: Shizuku.OnBinderReceivedListener,
        onDead: Shizuku.OnBinderDeadListener,
    ) {
        // 使用 Sticky 订阅，既覆盖冷启动后 Binder 异步到达，也避免注册晚于到达时错过刷新
        runCatching { Shizuku.addBinderReceivedListenerSticky(onReceived) }
        runCatching { Shizuku.addBinderDeadListener(onDead) }
    }

    fun removeBinderListeners(
        onReceived: Shizuku.OnBinderReceivedListener,
        onDead: Shizuku.OnBinderDeadListener,
    ) {
        runCatching { Shizuku.removeBinderReceivedListener(onReceived) }
        runCatching { Shizuku.removeBinderDeadListener(onDead) }
    }
}
