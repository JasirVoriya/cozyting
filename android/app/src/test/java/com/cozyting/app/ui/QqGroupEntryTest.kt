package com.cozyting.app.ui

import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.cozyting.app.AboutActivity
import com.cozyting.app.R
import com.cozyting.app.SettingsActivity
import com.cozyting.app.update.UpdateConfig
import org.junit.Assert.assertEquals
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
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h915dp-xxhdpi")
class QqGroupEntryTest {

    @Test
    fun settingsActivityDisplaysQqGroupEntryAndOpensStaticCommunityDialog() {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        val entryTitle = findTextViewByText(
            activity.window.decorView,
            activity.getString(R.string.about_qq_group_title),
        )
        assertNotNull("SettingsActivity 顶部应展示官方 QQ 用户群入口", entryTitle)

        // 点击父行弹出 Style B 官方 QQ 群弹窗
        val clickableRow = findClickableAncestor(entryTitle!!)
        assertNotNull("官方 QQ 用户群入口行应可点击", clickableRow)
        clickableRow!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("点击官方 QQ 用户群入口应弹出 Style B 弹窗", dialog)
        val dialogTexts = collectTexts(dialog!!.window!!.decorView)
        assertTrue(dialogTexts.contains(UpdateConfig.QQ_GROUP_NAME))
        assertTrue(dialogTexts.any { it.contains(UpdateConfig.QQ_GROUP_ID) })
        assertTrue(dialogTexts.any { it.contains(UpdateConfig.QQ_GROUP_VERIFY_ANSWER) })
        assertTrue(dialogTexts.contains(activity.getString(R.string.qq_group_btn_join)))
        assertTrue(
            dialogTexts.contains(
                activity.getString(R.string.qq_group_btn_copy_id, UpdateConfig.QQ_GROUP_ID),
            ),
        )

        // 点击复制群号按钮应写入剪贴板并弹 Toast
        val copyBtn = findTextViewByText(
            dialog.window!!.decorView,
            activity.getString(R.string.qq_group_btn_copy_id, UpdateConfig.QQ_GROUP_ID),
        )
        assertNotNull(copyBtn)
        copyBtn!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals(UpdateConfig.QQ_GROUP_ID, cm.primaryClip?.getItemAt(0)?.text?.toString())
        val toast = ShadowToast.getTextOfLatestToast()
        assertNotNull(toast)
        assertTrue(toast.contains(UpdateConfig.QQ_GROUP_ID))

        dialog.dismiss()
        controller.pause().stop().destroy()
    }

    @Test
    fun aboutActivityAndFeedbackDialogExposeQqGroupEntries() {
        val aboutController = Robolectric.buildActivity(AboutActivity::class.java).setup()
        val aboutActivity = aboutController.get()
        shadowOf(Looper.getMainLooper()).idle()

        val aboutRowTitle = findTextViewByText(
            aboutActivity.window.decorView,
            aboutActivity.getString(R.string.about_qq_group_title),
        )
        assertNotNull("AboutActivity 应展示官方 QQ 用户群入口", aboutRowTitle)
        findClickableAncestor(aboutRowTitle!!)!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val aboutDialog = ShadowDialog.getLatestDialog()
        assertNotNull(aboutDialog)
        assertTrue(collectTexts(aboutDialog!!.window!!.decorView).contains(UpdateConfig.QQ_GROUP_NAME))
        aboutDialog.dismiss()
        aboutController.pause().stop().destroy()

        // 验证 FeedbackDialogController 底部提供克制的 QQ 群互助入口
        val settingsController = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val settingsActivity = settingsController.get()
        shadowOf(Looper.getMainLooper()).idle()

        val feedbackTitle = findTextViewByText(
            settingsActivity.window.decorView,
            settingsActivity.getString(R.string.about_feedback_title),
        )
        assertNotNull(feedbackTitle)
        findClickableAncestor(feedbackTitle!!)!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val feedbackDialog = ShadowDialog.getLatestDialog()
        assertNotNull(feedbackDialog)
        val hintText = settingsActivity.getString(R.string.feedback_qq_group_hint)
        val hintView = findTextViewByText(feedbackDialog!!.window!!.decorView, hintText)
        assertNotNull("问题反馈弹窗底部应包含官方 QQ 群互助入口", hintView)
        feedbackDialog.dismiss()
        settingsController.pause().stop().destroy()
    }

    @Test
    fun openJoinLinkOrFallbackLaunchesOfficialUrlAndFallsBackToClipboardOnError() {
        val ctx = RuntimeEnvironment.getApplication()
        var captured: Intent? = null
        val ok = QqGroupDialogController.openJoinLinkOrFallback(ctx) { intent ->
            captured = intent
        }
        assertEquals(QqGroupDialogController.JoinActionResult.OPENED_LINK, ok)
        assertNotNull(captured)
        assertEquals(Intent.ACTION_VIEW, captured!!.action)
        assertEquals(UpdateConfig.QQ_GROUP_JOIN_URL, captured!!.data?.toString())
        assertTrue(UpdateConfig.isAllowedHttpsUrl(UpdateConfig.QQ_GROUP_JOIN_URL))

        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("clear", ""))

        val fallback = QqGroupDialogController.openJoinLinkOrFallback(ctx) {
            throw ActivityNotFoundException("No browser or QQ installed")
        }
        assertEquals(QqGroupDialogController.JoinActionResult.COPIED_FALLBACK, fallback)
        assertEquals(UpdateConfig.QQ_GROUP_ID, cm.primaryClip?.getItemAt(0)?.text?.toString())
        val fallbackToast = ShadowToast.getTextOfLatestToast()
        assertNotNull(fallbackToast)
        assertTrue(fallbackToast.contains(UpdateConfig.QQ_GROUP_ID))
    }

    @Test
    fun qqGroupStringsAreCompleteAndDistinctAcrossZhEnJa() {
        val app = RuntimeEnvironment.getApplication()
        val langs = listOf(AppLanguage.ZH_CN, AppLanguage.EN, AppLanguage.JA)
        val keys = listOf(
            R.string.about_qq_group_title,
            R.string.about_qq_group_sub,
            R.string.about_qq_group_about_sub,
            R.string.qq_group_dialog_title,
            R.string.qq_group_dialog_desc,
            R.string.qq_group_btn_join,
            R.string.qq_group_btn_save_qr,
            R.string.qq_group_saved_qr_toast,
            R.string.feedback_qq_group_hint,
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
                assertTrue(ctx.getString(R.string.about_qq_group_sub).contains(UpdateConfig.QQ_GROUP_ID))
                assertTrue(ctx.getString(R.string.about_qq_group_about_sub).contains(UpdateConfig.QQ_GROUP_ID))
                assertTrue(ctx.getString(R.string.feedback_qq_group_hint).contains(UpdateConfig.QQ_GROUP_ID))
                assertTrue(
                    ctx.getString(R.string.qq_group_verify_tip, UpdateConfig.QQ_GROUP_VERIFY_ANSWER)
                        .contains(UpdateConfig.QQ_GROUP_VERIFY_ANSWER),
                )
                assertTrue(
                    ctx.getString(R.string.qq_group_copied_toast, UpdateConfig.QQ_GROUP_ID, UpdateConfig.QQ_GROUP_VERIFY_ANSWER)
                        .contains(UpdateConfig.QQ_GROUP_ID),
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
