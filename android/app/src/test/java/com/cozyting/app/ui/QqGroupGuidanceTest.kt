package com.cozyting.app.ui

import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.cozyting.app.MainActivity
import com.cozyting.app.R
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.shell.WirelessDebugGuideActivity
import com.cozyting.app.cast.CastProtocol
import com.cozyting.app.cast.CastRouteSelection
import com.cozyting.app.cast.NowPlayingInfo
import com.cozyting.app.update.ChangelogEntry
import com.cozyting.app.update.UpdateConfig
import com.cozyting.app.update.UpdateDecision
import com.cozyting.app.update.UpdateDecisionStatus
import com.cozyting.app.update.UpdateDialogController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h915dp-xxhdpi")
class QqGroupGuidanceTest {

    @Test
    fun policyEnforcesDelightMomentThresholdIdleStateRelayAndDismissal() {
        // Count < 2 -> always hidden
        assertFalse(
            QqGroupNudgePolicy.shouldShowHomeNudge(
                castSuccessCount = 0,
                qqGroupNudgeDismissed = false,
                isCasting = false,
                qsTileAdded = false,
                qsTileTipDismissed = true,
            ),
        )
        assertFalse(
            QqGroupNudgePolicy.shouldShowHomeNudge(
                castSuccessCount = 1,
                qqGroupNudgeDismissed = false,
                isCasting = false,
                qsTileAdded = true,
                qsTileTipDismissed = false,
            ),
        )

        // Count >= 2, idle, QS tip dismissed -> shown
        assertTrue(
            QqGroupNudgePolicy.shouldShowHomeNudge(
                castSuccessCount = 2,
                qqGroupNudgeDismissed = false,
                isCasting = false,
                qsTileAdded = false,
                qsTileTipDismissed = true,
            ),
        )

        // Count >= 2, idle, QS tile added -> shown
        assertTrue(
            QqGroupNudgePolicy.shouldShowHomeNudge(
                castSuccessCount = 5,
                qqGroupNudgeDismissed = false,
                isCasting = false,
                qsTileAdded = true,
                qsTileTipDismissed = false,
            ),
        )

        // Actively casting -> hidden (never interrupt casting)
        assertFalse(
            QqGroupNudgePolicy.shouldShowHomeNudge(
                castSuccessCount = 3,
                qqGroupNudgeDismissed = false,
                isCasting = true,
                qsTileAdded = true,
                qsTileTipDismissed = true,
            ),
        )

        // QS tile tip still visible -> hidden (never stack two bottom banners)
        assertFalse(
            QqGroupNudgePolicy.shouldShowHomeNudge(
                castSuccessCount = 3,
                qqGroupNudgeDismissed = false,
                isCasting = false,
                qsTileAdded = false,
                qsTileTipDismissed = false,
            ),
        )

        // Dismissed -> permanently hidden
        assertFalse(
            QqGroupNudgePolicy.shouldShowHomeNudge(
                castSuccessCount = 10,
                qqGroupNudgeDismissed = true,
                isCasting = false,
                qsTileAdded = true,
                qsTileTipDismissed = true,
            ),
        )
    }

    @Test
    fun prefsPersistenceAndAutoDismissOnQqGroupActions() {
        val app = RuntimeEnvironment.getApplication()
        val store = PrefsCastSettingsStore(app)
        store.castSuccessCount = 0
        store.qqGroupNudgeDismissed = false

        assertEquals(0, store.castSuccessCount)
        assertFalse(store.qqGroupNudgeDismissed)

        assertEquals(1, store.incrementCastSuccessCount())
        assertEquals(2, store.incrementCastSuccessCount())
        assertEquals(2, PrefsCastSettingsStore(app).castSuccessCount)

        // Copy group ID marks home nudge dismissed permanently
        QqGroupDialogController.copyGroupId(app)
        assertTrue(PrefsCastSettingsStore(app).qqGroupNudgeDismissed)

        // Open join link also marks home nudge dismissed permanently
        store.qqGroupNudgeDismissed = false
        QqGroupDialogController.openJoinLinkOrFallback(app) { _ -> }
        assertTrue(PrefsCastSettingsStore(app).qqGroupNudgeDismissed)
    }

    @Test
    fun mainActivityHomeRelayNudgeNeverStacksWithQsTipAndDismissesOnInteraction() {
        val app = RuntimeEnvironment.getApplication()
        val store = PrefsCastSettingsStore(app)
        store.castSuccessCount = 2
        store.qqGroupNudgeDismissed = false
        store.qsTileAdded = false
        store.qsTileTipDismissed = false

        val controller = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent().putExtra("ui_preview", true),
        ).setup()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        // QS tip visible -> QQ group nudge must stay hidden
        assertTrue(activity.isQsTileTipVisibleForTest())
        assertFalse(activity.isQqGroupNudgeVisibleForTest())

        // Once QS tip is dismissed -> QQ group nudge relays in cleanly
        store.qsTileTipDismissed = true
        activity.refreshBottomNudgeForTest()
        assertFalse(activity.isQsTileTipVisibleForTest())
        assertTrue(activity.isQqGroupNudgeVisibleForTest())

        // When casting -> QQ group nudge hides
        activity.applyUiPreviewStateForTest(
            isDark = true,
            previewNowPlaying = NowPlayingInfo.unavailable("idle"),
            previewDevices = listOf(
                CastRouteSelection.Device("this", "本机播放", CastRouteSelection.Kind.THIS_DEVICE, true),
                CastRouteSelection.Device(
                    "192.0.2.10",
                    "小爱音箱-0001",
                    CastRouteSelection.Kind.SPEAKER,
                    true,
                    protocol = CastProtocol.MIPLAY,
                ),
            ),
            previewSelectedSpeakerIds = setOf("192.0.2.10"),
            previewCasting = true,
        )
        assertFalse(activity.isQqGroupNudgeVisibleForTest())

        // Back to idle -> nudge reappears
        activity.applyUiPreviewStateForTest(
            isDark = true,
            previewNowPlaying = NowPlayingInfo.unavailable("idle"),
            previewDevices = listOf(
                CastRouteSelection.Device("this", "本机播放", CastRouteSelection.Kind.THIS_DEVICE, true),
            ),
            previewCasting = false,
        )
        assertTrue(activity.isQqGroupNudgeVisibleForTest())

        // Tapping CTA opens unified QQ group dialog; tapping Copy ID auto-dismisses home nudge
        val cta = findTextViewByText(
            activity.window.decorView,
            activity.getString(R.string.qq_group_home_nudge_cta),
        )
        assertNotNull(cta)
        cta!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull(dialog)
        val copyBtn = findTextViewByText(
            dialog!!.window!!.decorView,
            activity.getString(R.string.qq_group_btn_copy_id, UpdateConfig.QQ_GROUP_ID),
        )
        assertNotNull(copyBtn)
        copyBtn!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(store.qqGroupNudgeDismissed)
        assertFalse(activity.isQqGroupNudgeVisibleForTest())

        dialog.dismiss()
        controller.pause().stop().destroy()
    }

    @Test
    fun mainActivityStatusBannerAndWirelessRecoveryExposeCommunityHelpLink() {
        val app = RuntimeEnvironment.getApplication()
        val store = PrefsCastSettingsStore(app)
        val prevEngine = store.captureEngineMode
        store.captureEngineMode = CaptureEngineMode.WIRELESS_DEBUG

        val controller = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent().putExtra("ui_preview", true),
        ).setup()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()
        try {
            activity.showDiscoveryEmptyAlertForTest()
            assertTrue(activity.isStatusHelpLinkVisibleForTest())
            val statusLink = findTextViewByText(
                activity.window.decorView,
                activity.getString(R.string.qq_group_help_compat_link),
            )
            assertNotNull(statusLink)
            statusLink!!.performClick()
            shadowOf(Looper.getMainLooper()).idle()

            val qqDialog = ShadowDialog.getLatestDialog()
            assertNotNull(qqDialog)
            assertTrue(collectTexts(qqDialog!!.window!!.decorView).contains(UpdateConfig.QQ_GROUP_NAME))
            qqDialog.dismiss()

            val recoveryDialog = activity.openWirelessRecoveryDialogForTest("无线调试未开启或连接失败")
            assertNotNull(recoveryDialog)
            val recoveryTexts = collectTexts(recoveryDialog!!.window!!.decorView)
            assertTrue(recoveryTexts.contains(activity.getString(R.string.qq_group_help_compat_link)))
            recoveryDialog.dismiss()
        } finally {
            store.captureEngineMode = prevEngine
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun feedbackSuccessReceiptWirelessGuideAndUpdateDialogExposeUnifiedQqGroupEntry() {
        val mainController = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent().putExtra("ui_preview", true),
        ).setup()
        val activity = mainController.get()
        shadowOf(Looper.getMainLooper()).idle()

        // 2a. Feedback submission success receipt
        var openedFromReceipt = false
        val feedbackDialog = FeedbackDialogController.show(
            activity = activity,
            palette = UiPalette.forMode(isDark = true),
            onRequestPickImages = {},
            onOpenQqGroup = { openedFromReceipt = true },
        )
        FeedbackDialogController.triggerSuccessReceiptForTest(
            issueNumber = 142,
            issueUrl = "https://github.com/JasirVoriya/cozyting/issues/142",
        )
        shadowOf(Looper.getMainLooper()).idle()
        val receiptTexts = collectTexts(feedbackDialog.window!!.decorView)
        assertTrue(receiptTexts.any { it.contains("#142") })
        assertTrue(receiptTexts.any { it.contains(UpdateConfig.QQ_GROUP_ID) })
        assertTrue(receiptTexts.contains(activity.getString(R.string.feedback_success_qq_receipt_note)))
        assertTrue(receiptTexts.contains(activity.getString(R.string.feedback_success_view_issue)))
        val receiptJoinBtn = findTextViewByText(
            feedbackDialog.window!!.decorView,
            activity.getString(R.string.qq_group_home_nudge_cta),
        )
        assertNotNull(receiptJoinBtn)
        receiptJoinBtn!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(openedFromReceipt)

        // 3. Update dialog community link
        var openedFromUpdate = false
        val decision = UpdateDecision(
            status = UpdateDecisionStatus.UPDATE_AVAILABLE,
            currentVersion = "0.9.13",
            latestTag = "v0.9.14",
            latestVersion = "0.9.14",
            isPrerelease = false,
            publishedAt = "2026-12-25T00:00:00Z",
            releaseNotes = "### Added\n- Official QQ user group guidance.",
            changelogEntries = listOf(
                ChangelogEntry(
                    tag = "v0.9.14",
                    version = "0.9.14",
                    publishedAt = "2026-12-25T00:00:00Z",
                    prerelease = false,
                    notes = "### Added\n- Official QQ user group guidance.",
                ),
            ),
            versionsBehind = 1,
            changelogTruncated = false,
            releaseUrl = "https://github.com/JasirVoriya/cozyting/releases/tag/v0.9.14",
            assetName = "cozyting-v0.9.14-arm64-v8a.apk",
            downloadUrl = "https://github.com/JasirVoriya/cozyting/releases/download/v0.9.14/cozyting-v0.9.14-arm64-v8a.apk",
            assetSizeBytes = 2_500_000L,
            sha256 = "0".repeat(64),
            sha256SumsUrl = "https://github.com/JasirVoriya/cozyting/releases/download/v0.9.14/SHA256SUMS.txt",
            installable = true,
            error = "",
        )
        val updateDialog = UpdateDialogController.show(
            activity = activity,
            palette = UiPalette.forMode(isDark = false),
            decision = decision,
            onOpenQqGroup = { openedFromUpdate = true },
        )
        val updateLink = findTextViewByText(
            updateDialog.window!!.decorView,
            activity.getString(R.string.update_dialog_qq_group_link),
        )
        assertNotNull(updateLink)
        findClickableAncestor(updateLink!!)!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(openedFromUpdate)
        updateDialog.dismiss()
        mainController.pause().stop().destroy()

        // 2c. Wireless Debug 5-step guide bottom link
        val guideController = Robolectric.buildActivity(WirelessDebugGuideActivity::class.java).setup()
        val guideActivity = guideController.get()
        shadowOf(Looper.getMainLooper()).idle()
        val stuckLink = findTextViewByText(
            guideActivity.window.decorView,
            guideActivity.getString(R.string.guide_qq_group_stuck_link),
        )
        assertNotNull("Expected stuck pairing QQ group link at bottom of ROM tips card", stuckLink)
        findClickableAncestor(stuckLink!!)!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val guideQqDialog = ShadowDialog.getLatestDialog()
        assertNotNull(guideQqDialog)
        assertTrue(collectTexts(guideQqDialog!!.window!!.decorView).contains(UpdateConfig.QQ_GROUP_NAME))
        guideQqDialog.dismiss()
        guideController.pause().stop().destroy()
    }

    @Test
    fun planAGuidanceStringsAreCompleteAndDistinctAcrossZhEnJa() {
        val app = RuntimeEnvironment.getApplication()
        val langs = listOf(AppLanguage.ZH_CN, AppLanguage.EN, AppLanguage.JA)
        val keys = listOf(
            R.string.qq_group_home_nudge_text,
            R.string.qq_group_home_nudge_cta,
            R.string.qq_group_home_nudge_dismiss_cd,
            R.string.qq_group_help_compat_link,
            R.string.guide_qq_group_stuck_link,
            R.string.update_dialog_qq_group_link,
            R.string.feedback_success_qq_receipt_note,
            R.string.feedback_success_view_issue,
        )
        try {
            for (key in keys) {
                val values = langs.map { lang ->
                    AppLocaleManager.saveSelectedLanguage(app, lang)
                    AppLocaleManager.localizedContext(app).getString(key)
                }
                assertTrue("All translations must be non-blank for key=$key", values.all { it.isNotBlank() })
                assertEquals("Expected 3 distinct translations for key=$key", 3, values.toSet().size)
            }
            for (lang in langs) {
                AppLocaleManager.saveSelectedLanguage(app, lang)
                val ctx = AppLocaleManager.localizedContext(app)
                assertTrue(
                    ctx.getString(R.string.feedback_success_qq_receipt_note).contains(UpdateConfig.QQ_GROUP_ID),
                )
            }
        } finally {
            AppLocaleManager.saveSelectedLanguage(app, AppLanguage.SYSTEM)
        }
    }

    private fun collectTexts(root: View): List<String> {
        val out = mutableListOf<String>()
        fun walk(v: View) {
            if (v is TextView) {
                val t = v.text?.toString().orEmpty()
                if (t.isNotBlank()) out.add(t)
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
        return out
    }

    private fun findTextViewByText(root: View, text: String): TextView? {
        if (root is TextView && root.text?.toString() == text) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findTextViewByText(root.getChildAt(i), text)
                if (found != null) return found
            }
        }
        return null
    }

    private fun findClickableAncestor(view: View): View? {
        var cur: View? = view
        while (cur != null) {
            if (cur.isClickable) return cur
            cur = cur.parent as? View
        }
        return null
    }
}
