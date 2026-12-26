package com.cozyting.app.diag

import com.cozyting.app.update.FeedbackClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AppLogStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun appendRotatesRuntimeLogAndMergesWithCoreLogChronologically() {
        val dir = tempFolder.newFolder("files")
        val store = AppLogStore(dir, maxRuntimeBytes = 80L)

        store.append('I', "CozyTing", "first kotlin message with padding 012345678901234567890123456789", nowMs = 1_700_000_001_000L)
        store.append('W', "CozyTing", "second kotlin warn", nowMs = 1_700_000_003_000L)
        store.flush()

        assertTrue(store.runtimeLogFile.exists())
        assertTrue(store.runtimeBackupFile.exists())

        // 模拟 Rust 核心层按相同本地时间戳格式写入 core.log（时间位于两条 Kotlin 日志之间）
        val tsMid = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
            .format(java.util.Date(1_700_000_002_000L))
        store.coreLogFile.writeText("$tsMid I/CozyTingCore: middle core event\n", Charsets.UTF_8)

        val merged = store.readMergedRuntimeLines()
        assertEquals(3, merged.size)
        assertTrue(merged[0].contains("first kotlin message"))
        assertTrue(merged[1].contains("I/CozyTingCore: middle core event"))
        assertTrue(merged[2].contains("W/CozyTing: second kotlin warn"))

        val warnOnly = store.readFilteredLines(AppLogStore.Filter.WARN_ERROR)
        assertEquals(1, warnOnly.size)
        assertTrue(warnOnly[0].contains("second kotlin warn"))

        val coreOnly = store.readFilteredLines(AppLogStore.Filter.CORE)
        assertEquals(1, coreOnly.size)
        assertTrue(coreOnly[0].contains("CozyTingCore"))
    }

    @Test
    fun exportIncludesHeaderRuntimeAndOpsAndClearRemovesAll() {
        val filesDir = tempFolder.newFolder("files2")
        val cacheDir = tempFolder.newFolder("cache2")
        val store = AppLogStore(filesDir)

        store.append('I', "CozyTing", "startup ok", nowMs = 1_700_000_010_000L)
        store.flush()
        store.opsLogFile.writeText("12:00:00.000 开始投送\n", Charsets.UTF_8)

        assertTrue(store.totalSizeBytes() > 0L)
        assertEquals(1, store.readFilteredLines(AppLogStore.Filter.OPS).size)

        val exported = store.writeExportFile(cacheDir, "=== Header ===\napp_version: 0.9.9-rc.1", nowMs = 1_700_000_020_000L)
        assertTrue(exported.exists())
        val content = exported.readText(Charsets.UTF_8)
        assertTrue(content.contains("app_version: 0.9.9-rc.1"))
        assertTrue(content.contains("startup ok"))
        assertTrue(content.contains("开始投送"))

        // 再次导出应清理旧的临时快照，避免缓存堆积
        val exported2 = store.writeExportFile(cacheDir, "=== Header 2 ===", nowMs = 1_700_000_025_000L)
        val remaining = File(cacheDir, "logs").listFiles()?.map { it.name }.orEmpty()
        assertEquals(listOf(exported2.name), remaining)

        var coreCleared = false
        store.clearAll(onClearCore = { coreCleared = true })
        assertTrue(coreCleared)
        assertEquals(0L, store.totalSizeBytes())
        assertFalse(store.runtimeLogFile.exists())
        assertFalse(store.opsLogFile.exists())
    }

    @Test
    fun formatSizeFormatsBytesKbAndMb() {
        assertEquals("0 B", AppLogStore.formatSize(0L))
        assertEquals("512 B", AppLogStore.formatSize(512L))
        assertEquals("1.5 KB", AppLogStore.formatSize(1536L))
        assertEquals("1.00 MB", AppLogStore.formatSize(1024L * 1024L))
    }

    @Test
    fun buildBoundedExportText_returnsFullExportWhenUnderLimit() {
        val dir = tempFolder.newFolder("files_under")
        val store = AppLogStore(dir)

        store.append('I', "CozyTing", "runtime oldest line", nowMs = 1_700_000_001_000L)
        store.append('I', "CozyTing", "runtime newest line", nowMs = 1_700_000_002_000L)
        store.flush()
        store.opsLogFile.writeText("12:00:01.000 ops oldest\n12:00:02.000 ops newest\n", Charsets.UTF_8)

        val header = "=== Header ===\n=== App Settings & Runtime Snapshot ===\ncapture_engine: seamless"
        val result = store.buildBoundedExportText(header, maxChars = 10_000)

        assertTrue(result.startsWith(header))
        assertTrue(result.contains("runtime oldest line"))
        assertTrue(result.contains("runtime newest line"))
        assertTrue(result.contains("ops oldest"))
        assertTrue(result.contains("ops newest"))
        assertFalse(result.contains("[... truncated"))
    }

    @Test
    fun buildBoundedExportText_preservesHeaderAndNewestTailsWhenBothSectionsExceedBudget() {
        val dir = tempFolder.newFolder("files_both_over")
        val store = AppLogStore(dir, maxRuntimeBytes = 512 * 1024L)

        for (i in 1..80) {
            store.append('I', "CozyTing", "runtime_line_%03d %s".format(i, "R".repeat(40)), nowMs = 1_700_000_000_000L + i * 1000L)
        }
        store.flush()
        val opsContent = buildString {
            for (i in 1..60) {
                append("12:00:%02d.000 ops_line_%03d %s\n".format(i % 60, i, "O".repeat(35)))
            }
        }
        store.opsLogFile.writeText(opsContent, Charsets.UTF_8)

        val header = buildString {
            appendLine("=== CozyTing Feedback Attachment ===")
            appendLine("app_version: 0.9.15 (41)")
            appendLine()
            appendLine("=== App Settings & Runtime Snapshot ===")
            appendLine("capture_engine: seamless")
            appendLine("vpn_active: false")
        }.trimEnd()

        val maxChars = 1_400
        val bounded = store.buildBoundedExportText(header, maxChars)

        assertTrue("Output length ${bounded.length} must be <= $maxChars", bounded.length <= maxChars)
        assertTrue("Complete header must be preserved verbatim", bounded.startsWith(header))
        assertTrue(bounded.contains("=== Runtime & Core Logs (80 lines) ==="))
        assertTrue(bounded.contains("=== Cast Operations (cast_ops.log, 60 lines) ==="))

        // Newest tails must survive while earliest lines are trimmed with marker
        assertTrue("Newest runtime line must be preserved", bounded.contains("runtime_line_080"))
        assertFalse("Oldest runtime line should be truncated", bounded.contains("runtime_line_001"))
        assertTrue("Newest ops line must be preserved", bounded.contains("ops_line_060"))
        assertFalse("Oldest ops line should be truncated", bounded.contains("ops_line_001"))
        val markerCount = Regex("""\[\.\.\. truncated \d+ earlier chars \.\.\.]""").findAll(bounded).count()
        assertEquals("Both runtime and ops sections should show truncation markers", 2, markerCount)
    }

    @Test
    fun buildBoundedExportText_transfersUnusedOpsBudgetToRuntime() {
        val dir = tempFolder.newFolder("files_ops_small")
        val store = AppLogStore(dir, maxRuntimeBytes = 512 * 1024L)

        for (i in 1..60) {
            store.append('I', "CozyTing", "rt_%03d %s".format(i, "X".repeat(30)), nowMs = 1_700_000_000_000L + i * 1000L)
        }
        store.flush()
        store.opsLogFile.writeText("12:00:01.000 single_short_op\n", Charsets.UTF_8)

        val header = "=== Header ===\ncapture_engine: compatibility"
        val maxChars = 1_200
        val bounded = store.buildBoundedExportText(header, maxChars)

        assertTrue(bounded.length <= maxChars)
        assertTrue(bounded.startsWith(header))
        assertTrue("Small ops section must remain completely untruncated", bounded.contains("12:00:01.000 single_short_op"))
        assertTrue("Newest runtime line must be preserved", bounded.contains("rt_060"))
        assertFalse(bounded.contains("rt_001"))
        // Only runtime should have a truncation marker, and runtime should utilize >80% of body budget
        val markerCount = Regex("""\[\.\.\. truncated \d+ earlier chars \.\.\.]""").findAll(bounded).count()
        assertEquals(1, markerCount)
        assertTrue("Runtime should receive unused ops budget", bounded.length > maxChars - 120)
    }

    @Test
    fun buildBoundedExportText_transfersUnusedRuntimeBudgetToOps() {
        val dir = tempFolder.newFolder("files_rt_small")
        val store = AppLogStore(dir)

        store.append('I', "CozyTing", "short_runtime_event", nowMs = 1_700_000_001_000L)
        store.flush()
        val opsContent = buildString {
            for (i in 1..80) {
                append("12:01:%02d.000 op_%03d %s\n".format(i % 60, i, "Y".repeat(30)))
            }
        }
        store.opsLogFile.writeText(opsContent, Charsets.UTF_8)

        val header = "=== Header ===\ncapture_engine: seamless"
        val maxChars = 1_200
        val bounded = store.buildBoundedExportText(header, maxChars)

        assertTrue(bounded.length <= maxChars)
        assertTrue(bounded.contains("short_runtime_event"))
        assertTrue("Newest ops line must be preserved", bounded.contains("op_080"))
        assertFalse(bounded.contains("op_001"))
        val markerCount = Regex("""\[\.\.\. truncated \d+ earlier chars \.\.\.]""").findAll(bounded).count()
        assertEquals(1, markerCount)
        assertTrue("Ops should receive unused runtime budget", bounded.length > maxChars - 120)
    }

    @Test
    fun feedbackClientBoundLogsFallback_preservesHeaderAndNewestTailWithinLimit() {
        val header = "=== CozyTing Feedback Attachment ===\n=== App Settings & Runtime Snapshot ===\ncapture_engine: seamless"
        val hugeBody = buildString {
            append("=== Runtime & Core Logs (100 lines) ===\n")
            for (i in 1..100) {
                append("2026-12-26 10:00:%02d.000 I/CozyTing: line_%03d %s\n".format(i % 60, i, "Z".repeat(30)))
            }
        }
        val raw = "$header\n\n$hugeBody"
        val maxChars = 600
        val guarded = FeedbackClient.boundLogsForPayload(raw, maxChars)

        assertNotNull(guarded)
        assertTrue("Guarded payload length ${guarded!!.length} must be <= $maxChars", guarded.length <= maxChars)
        assertTrue("Fallback guard must preserve header", guarded.startsWith(header))
        assertTrue("Fallback guard must keep newest tail", guarded.contains("line_100"))
        assertFalse("Fallback guard must drop oldest lines instead of head-truncating tail", guarded.contains("line_001"))
        assertTrue(guarded.contains("[... truncated "))
    }
}
