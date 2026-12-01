package com.cozyting.app.ui

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.cozyting.app.BuildConfig
import com.cozyting.app.R
import com.cozyting.app.diag.AppLog
import com.cozyting.app.update.FeedbackClient
import com.cozyting.app.update.UpdateConfig
import java.util.concurrent.Executors

/**
 * 关于页「问题反馈」弹窗：收集机型/系统/描述/可选日志，经边缘网关代开 GitHub Issue。
 * 仅用户主动点提交时出网；可预览将发送的环境信息。
 */
object FeedbackDialogController {

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "cozyting-feedback").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    private enum class Category(val id: String, val titleRes: Int) {
        BUG("bug", R.string.feedback_cat_bug),
        COMPAT("compatibility", R.string.feedback_cat_compat),
        FEATURE("feature", R.string.feedback_cat_feature),
        OTHER("other", R.string.feedback_cat_other),
    }

    fun show(
        activity: Activity,
        palette: UiPalette,
        onDismissed: () -> Unit = {},
    ): Dialog {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val dp = { v: Int -> UiComponents.dp(activity, v) }
        val cardRadius = UiComponents.dpf(activity, 20f)
        var selected = Category.BUG

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiComponents.roundedDrawable(
                fillColor = palette.panelBg,
                radiusPx = cardRadius,
                strokeColor = palette.panelBorder,
                strokeWidthPx = dp(1).coerceAtLeast(1),
            )
            setPadding(dp(18), dp(16), dp(18), dp(14))
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.feedback_dialog_title)
                textSize = 17f
                setTypeface(null, Typeface.BOLD)
                setTextColor(palette.textPrimary)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        header.addView(
            UiComponents.iconCircleButton(
                context = activity,
                palette = palette,
                iconRes = R.drawable.ic_ui_close,
                contentDesc = activity.getString(R.string.common_close),
                sizeDp = 30,
                iconDp = 15,
            ) { dialog.dismiss() },
        )
        container.addView(header)

        container.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.feedback_dialog_desc)
                textSize = 12.5f
                setTextColor(palette.textSecondary)
                setLineSpacing(UiComponents.dpf(activity, 2f), 1f)
                setPadding(0, dp(8), 0, dp(10))
            },
        )

        val envBlock = TextView(activity).apply {
            text = buildEnvPreview(activity)
            textSize = 11.5f
            setTextColor(palette.textSecondary)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = UiComponents.roundedDrawable(
                fillColor = palette.controlSurface,
                radiusPx = UiComponents.dpf(activity, 10f),
            )
        }
        container.addView(envBlock)

        container.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.feedback_category_label)
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(palette.textPrimary)
                setPadding(0, dp(12), 0, dp(6))
            },
        )

        val chipRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val chipViews = mutableMapOf<Category, TextView>()
        fun paintChips() {
            chipViews.forEach { (cat, tv) ->
                val on = cat == selected
                tv.background = UiComponents.roundedDrawable(
                    fillColor = if (on) palette.accent else palette.controlSurface,
                    radiusPx = UiComponents.dpf(activity, 999f),
                )
                tv.setTextColor(if (on) Color.WHITE else palette.textSecondary)
            }
        }
        Category.entries.forEachIndexed { index, cat ->
            val chip = TextView(activity).apply {
                text = activity.getString(cat.titleRes)
                textSize = 11.5f
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(6), dp(10), dp(6))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    selected = cat
                    paintChips()
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (index > 0) marginStart = dp(6)
                }
            }
            chipViews[cat] = chip
            chipRow.addView(chip)
        }
        paintChips()
        container.addView(chipRow)

        container.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.feedback_desc_label)
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(palette.textPrimary)
                setPadding(0, dp(12), 0, dp(6))
            },
        )

        val input = UiComponents.styledEditText(
            activity,
            palette,
            activity.getString(R.string.feedback_desc_hint),
        ).apply {
            minLines = 4
            maxLines = 8
            gravity = Gravity.TOP or Gravity.START
        }
        container.addView(input)

        val includeLogs = CheckBox(activity).apply {
            text = activity.getString(R.string.feedback_include_logs)
            setTextColor(palette.textSecondary)
            textSize = 12.5f
            isChecked = true
            setPadding(0, dp(10), 0, dp(4))
            buttonTintList = android.content.res.ColorStateList.valueOf(palette.accent)
        }
        container.addView(includeLogs)

        val status = TextView(activity).apply {
            textSize = 12f
            setTextColor(palette.textTertiary)
            setPadding(0, dp(4), 0, dp(8))
            visibility = View.GONE
        }
        container.addView(status)

        val submit = UiComponents.tonalButton(
            activity,
            palette,
            activity.getString(R.string.feedback_submit),
            primary = true,
        ) {}
        var submitting = false
        submit.setOnClickListener {
            if (submitting) return@setOnClickListener
            val desc = input.text?.toString()?.trim().orEmpty()
            if (desc.length < 8) {
                Toast.makeText(activity, activity.getString(R.string.feedback_desc_too_short), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            submitting = true
            status.visibility = View.VISIBLE
            status.setTextColor(palette.textSecondary)
            status.text = activity.getString(R.string.feedback_submitting)
            submit.alpha = 0.55f

            ioExecutor.execute {
                val logs = if (includeLogs.isChecked) {
                    runCatching {
                        AppLog.exportFile(activity.applicationContext, buildDiagHeader(activity)).readText()
                    }.getOrNull()
                } else {
                    null
                }
                val result = FeedbackClient.submit(
                    FeedbackClient.Payload(
                        category = selected.id,
                        description = desc,
                        appVersion = BuildConfig.VERSION_NAME,
                        deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
                        androidRelease = Build.VERSION.RELEASE.orEmpty(),
                        androidSdk = Build.VERSION.SDK_INT,
                        logs = logs,
                    ),
                )
                main.post {
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    submitting = false
                    submit.alpha = 1f
                    when (result) {
                        is FeedbackClient.Result.Ok -> {
                            val num = result.issueNumber
                            status.setTextColor(palette.statusSuccess)
                            status.text = if (num != null) {
                                activity.getString(R.string.feedback_success_numbered, num)
                            } else {
                                activity.getString(R.string.feedback_success)
                            }
                            Toast.makeText(activity, status.text, Toast.LENGTH_SHORT).show()
                            result.htmlUrl?.takeIf { UpdateConfig.isAllowedHttpsUrl(it) }?.let { url ->
                                runCatching {
                                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                }
                            }
                            main.postDelayed({ if (dialog.isShowing) dialog.dismiss() }, 900L)
                        }
                        is FeedbackClient.Result.Err -> {
                            status.setTextColor(palette.statusWarning)
                            status.text = activity.getString(R.string.feedback_failed, result.message)
                        }
                    }
                }
            }
        }
        container.addView(submit)

        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            addView(
                container,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        dialog.setContentView(scroll)
        dialog.setOnDismissListener { onDismissed() }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.CENTER)
            val pad = dp(22)
            decorView.setPadding(pad, pad, pad, pad)
        }
        dialog.show()
        return dialog
    }

    private fun buildEnvPreview(activity: Activity): String {
        return activity.getString(
            R.string.feedback_env_preview,
            BuildConfig.VERSION_NAME,
            "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
        )
    }

    private fun buildDiagHeader(activity: Activity): String {
        return buildString {
            appendLine("=== CozyTing Feedback Attachment ===")
            appendLine("app_version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("package: ${BuildConfig.APPLICATION_ID}")
            appendLine("android_sdk: ${Build.VERSION.SDK_INT} (Android ${Build.VERSION.RELEASE})")
            appendLine("device: ${Build.MANUFACTURER} ${Build.MODEL}")
        }
    }
}
