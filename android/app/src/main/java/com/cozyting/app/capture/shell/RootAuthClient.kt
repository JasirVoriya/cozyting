package com.cozyting.app.capture.shell

import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * 轻量标准 `su` 提权工具（零第三方 Root SDK、零 `.so`；兼容 Magisk / KernelSU / APatch）。
 *
 * 安全与体验约定：
 * - 绝不在应用冷启动或进入设置页时静默调用 `su`（避免反复弹出 Root 授权框或触发环境隐藏告警）；
 * - 仅在用户主动点击「测试 Root 授权」或实际以 Root 模式发起投送时执行 `su -c`。
 */
object RootAuthClient {
    enum class ResultKind {
        GRANTED,
        DENIED,
        NOT_FOUND,
        TIMEOUT,
        ERROR,
    }

    data class Outcome(
        val kind: ResultKind,
        val detail: String = "",
        val exitCode: Int = -1,
    )

    internal fun classifyProbeOutcome(
        exitCode: Int,
        stdout: String,
        stderr: String,
        ioErrorMessage: String?,
        timedOut: Boolean = false,
    ): Outcome {
        if (timedOut) {
            return Outcome(ResultKind.TIMEOUT, detail = "timeout")
        }
        if (!ioErrorMessage.isNullOrBlank()) {
            return classifyIoError(ioErrorMessage)
        }
        val combined = "$stdout\n$stderr".trim()
        if (exitCode == 0 && containsRootUid(stdout)) {
            return Outcome(ResultKind.GRANTED, detail = stdout.trim().take(120), exitCode = 0)
        }
        if (looksLikeNotFound(combined)) {
            return Outcome(ResultKind.NOT_FOUND, detail = combined.take(160), exitCode = exitCode)
        }
        if (looksLikeDenied(combined) || exitCode == 1 || exitCode == 13 || exitCode == 255) {
            return Outcome(ResultKind.DENIED, detail = combined.take(160), exitCode = exitCode)
        }
        return Outcome(ResultKind.ERROR, detail = combined.ifBlank { "exit=$exitCode" }.take(160), exitCode = exitCode)
    }

    internal fun classifyLaunchOutcome(
        exitCode: Int,
        stdout: String,
        stderr: String,
        ioErrorMessage: String?,
        timedOut: Boolean = false,
    ): Outcome {
        if (timedOut) {
            return Outcome(ResultKind.TIMEOUT, detail = "timeout")
        }
        if (!ioErrorMessage.isNullOrBlank()) {
            return classifyIoError(ioErrorMessage)
        }
        if (exitCode == 0) {
            return Outcome(ResultKind.GRANTED, detail = stdout.trim().take(120), exitCode = 0)
        }
        val combined = "$stderr\n$stdout".trim()
        if (looksLikeNotFound(combined)) {
            return Outcome(ResultKind.NOT_FOUND, detail = combined.take(160), exitCode = exitCode)
        }
        if (looksLikeDenied(combined) || exitCode == 1 || exitCode == 13 || exitCode == 255) {
            return Outcome(ResultKind.DENIED, detail = combined.take(160), exitCode = exitCode)
        }
        return Outcome(ResultKind.ERROR, detail = combined.ifBlank { "exit=$exitCode" }.take(160), exitCode = exitCode)
    }

    /** 主动探测 Root 授权（执行 `su -c id`）；必须在后台线程调用。 */
    fun testRootAccess(timeoutMs: Long = 5_000L): Outcome =
        execSuCommand("id", timeoutMs, isProbe = true)

    /** 经 `su -c` 执行点火命令（例如启动 `ShellAudioHelperMain`）；必须在后台线程调用。 */
    fun runSuCommand(command: String, timeoutMs: Long = 6_000L): Outcome =
        execSuCommand(command, timeoutMs, isProbe = false)

    private fun execSuCommand(command: String, timeoutMs: Long, isProbe: Boolean): Outcome {
        val process = try {
            ProcessBuilder("su", "-c", command).start()
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            return if (isProbe) {
                classifyProbeOutcome(-1, "", "", msg)
            } else {
                classifyLaunchOutcome(-1, "", "", msg)
            }
        }
        val stdoutBuf = StringBuilder()
        val stderrBuf = StringBuilder()
        val outReader = Thread({
            runCatching {
                BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { br ->
                    val chunk = CharArray(512)
                    while (stdoutBuf.length < 2048) {
                        val n = br.read(chunk)
                        if (n <= 0) break
                        stdoutBuf.append(chunk, 0, n)
                    }
                }
            }
        }, "root-su-stdout").apply { isDaemon = true; start() }
        val errReader = Thread({
            runCatching {
                BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8)).use { br ->
                    val chunk = CharArray(512)
                    while (stderrBuf.length < 2048) {
                        val n = br.read(chunk)
                        if (n <= 0) break
                        stderrBuf.append(chunk, 0, n)
                    }
                }
            }
        }, "root-su-stderr").apply { isDaemon = true; start() }

        val finished = runCatching { process.waitFor(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!finished) {
            runCatching { process.destroyForcibly() }
            return if (isProbe) {
                classifyProbeOutcome(-1, "", "", null, timedOut = true)
            } else {
                classifyLaunchOutcome(-1, "", "", null, timedOut = true)
            }
        }
        runCatching { outReader.join(300L) }
        runCatching { errReader.join(300L) }
        val code = runCatching { process.exitValue() }.getOrDefault(-1)
        return if (isProbe) {
            classifyProbeOutcome(code, stdoutBuf.toString(), stderrBuf.toString(), null)
        } else {
            classifyLaunchOutcome(code, stdoutBuf.toString(), stderrBuf.toString(), null)
        }
    }

    private fun classifyIoError(msg: String): Outcome = when {
        looksLikeNotFound(msg) -> Outcome(ResultKind.NOT_FOUND, detail = msg.take(160))
        looksLikeDenied(msg) -> Outcome(ResultKind.DENIED, detail = msg.take(160))
        else -> Outcome(ResultKind.ERROR, detail = msg.take(160))
    }

    private fun containsRootUid(stdout: String): Boolean =
        Regex("""\buid=0\b""").containsMatchIn(stdout)

    private fun looksLikeNotFound(text: String): Boolean {
        val lower = text.lowercase()
        return lower.contains("no such file") ||
            lower.contains("not found") ||
            lower.contains("error=2") ||
            lower.contains("enoent") ||
            lower.contains("cannot run program \"su\"")
    }

    private fun looksLikeDenied(text: String): Boolean {
        val lower = text.lowercase()
        return lower.contains("denied") ||
            lower.contains("permission") ||
            lower.contains("not allowed") ||
            lower.contains("rejected") ||
            lower.contains("error=13") ||
            lower.contains("eacces") ||
            lower.contains("unauthorized")
    }
}
