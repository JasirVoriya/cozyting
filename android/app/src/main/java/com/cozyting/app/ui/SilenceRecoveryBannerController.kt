package com.cozyting.app.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.cozyting.app.R
import com.cozyting.app.capture.SilenceRecoveryAction
import com.cozyting.app.capture.SilenceRecoverySnapshot

/**
 * 主界面与悬浮快捷控制卡共享的静音恢复诊断横幅组件：
 * - 无感模式持续 `peak=0`：醒目呈现「一键切换兼容模式」按钮；
 * - 兼容模式自动重建中：展示重建进度（不打断音箱连接）；
 * - 兼容模式自动重建耗尽后仍静音：呈现「关闭本机静音并重试」或「重新连接」一键操作。
 */
class SilenceRecoveryBannerController(
    private val context: Context,
    private val palette: UiPalette,
    private val compact: Boolean = false,
    private val onSwitchToCompatibility: () -> Unit,
    private val onDisableLocalMute: () -> Unit,
    private val onReconnect: () -> Unit,
) {
    companion object {
        const val TAG_BANNER = "silence_recovery_banner"
        const val TAG_TITLE = "silence_recovery_title"
        const val TAG_BODY = "silence_recovery_body"
        const val TAG_ACTION_BUTTON = "silence_recovery_action_button"
        const val TAG_DISMISS_BUTTON = "silence_recovery_dismiss_button"

        data class BannerCopy(
            val title: String,
            val body: String,
            val actionLabel: String?,
            val showProgress: Boolean,
        )

        fun resolveCopy(context: Context, state: SilenceRecoverySnapshot): BannerCopy? {
            if (!state.active || state.action == SilenceRecoveryAction.NONE) return null
            val attempts = state.autoRebuildAttempts.coerceAtLeast(1)
            val maxAttempts = state.maxAutoRebuildAttempts.coerceAtLeast(attempts)
            return when (state.action) {
                SilenceRecoveryAction.NONE -> null
                SilenceRecoveryAction.SWITCH_TO_COMPATIBILITY_MODE -> BannerCopy(
                    title = context.getString(R.string.silence_recovery_seamless_title),
                    body = context.getString(R.string.silence_recovery_seamless_body),
                    actionLabel = context.getString(R.string.silence_recovery_action_switch_compat),
                    showProgress = false,
                )
                SilenceRecoveryAction.AUTO_REBUILDING -> BannerCopy(
                    title = context.getString(R.string.silence_recovery_compat_rebuilding_title),
                    body = context.getString(R.string.silence_recovery_compat_rebuilding_body, attempts, maxAttempts),
                    actionLabel = null,
                    showProgress = true,
                )
                SilenceRecoveryAction.DISABLE_LOCAL_MUTE -> BannerCopy(
                    title = context.getString(R.string.silence_recovery_compat_disable_mute_title),
                    body = context.getString(R.string.silence_recovery_compat_disable_mute_body, attempts),
                    actionLabel = context.getString(R.string.silence_recovery_action_disable_local_mute),
                    showProgress = false,
                )
                SilenceRecoveryAction.RECONNECT_CAST -> BannerCopy(
                    title = context.getString(R.string.silence_recovery_compat_reconnect_title),
                    body = context.getString(R.string.silence_recovery_compat_reconnect_body, attempts),
                    actionLabel = context.getString(R.string.silence_recovery_action_reconnect),
                    showProgress = false,
                )
            }
        }
    }

    private fun dp(v: Int): Int = UiComponents.dp(context, v)
    private fun dpf(v: Float): Float = UiComponents.dpf(context, v)

    private var currentState: SilenceRecoverySnapshot = SilenceRecoverySnapshot()
    private var dismissedEpisodeNonce: Long = -1L

    private val warningDot: View
    private val progressSpinner: ProgressBar
    private val titleView: TextView
    private val bodyView: TextView
    private val actionRow: LinearLayout
    private val actionButton: TextView

    val rootView: LinearLayout

    init {
        val fgColor = palette.statusWarning
        val bgColor = Color.argb(
            if (palette.isDark) 36 else 24,
            Color.red(fgColor),
            Color.green(fgColor),
            Color.blue(fgColor),
        )
        val borderColor = Color.argb(
            if (palette.isDark) 86 else 64,
            Color.red(fgColor),
            Color.green(fgColor),
            Color.blue(fgColor),
        )

        rootView = LinearLayout(context).apply {
            tag = TAG_BANNER
            orientation = LinearLayout.VERTICAL
            background = UiComponents.roundedDrawable(
                fillColor = bgColor,
                radiusPx = dpf(if (compact) 12f else 14f),
                strokeColor = borderColor,
                strokeWidthPx = dp(1).coerceAtLeast(1),
            )
            setPadding(dp(if (compact) 10 else 12), dp(if (compact) 9 else 10), dp(if (compact) 8 else 10), dp(if (compact) 9 else 10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(if (compact) 8 else 10)
            }
            visibility = View.GONE
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dotSize = dp(7)
        warningDot = View(context).apply {
            background = UiComponents.roundedDrawable(fgColor, dotSize / 2f)
            layoutParams = LinearLayout.LayoutParams(dotSize, dotSize).apply {
                marginEnd = dp(8)
            }
        }
        progressSpinner = ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply {
                marginEnd = dp(8)
            }
            visibility = View.GONE
        }
        titleView = TextView(context).apply {
            tag = TAG_TITLE
            textSize = if (compact) 12f else 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(fgColor)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        val dismissBtn = FrameLayout(context).apply {
            tag = TAG_DISMISS_BUTTON
            val size = dp(24)
            layoutParams = LinearLayout.LayoutParams(size, size)
            background = UiComponents.rippleSurface(Color.TRANSPARENT, size / 2f, palette.ripple)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.silence_recovery_dismiss_cd)
            setOnClickListener {
                dismissedEpisodeNonce = currentState.episodeNonce
                rootView.visibility = View.GONE
            }
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_ui_close)
                    setColorFilter(palette.textTertiary)
                    layoutParams = FrameLayout.LayoutParams(dp(12), dp(12), Gravity.CENTER)
                },
            )
        }
        headerRow.addView(warningDot)
        headerRow.addView(progressSpinner)
        headerRow.addView(titleView)
        headerRow.addView(dismissBtn)
        rootView.addView(headerRow)

        bodyView = TextView(context).apply {
            tag = TAG_BODY
            textSize = if (compact) 11f else 11.5f
            setLineSpacing(dpf(2f), 1f)
            setTextColor(palette.textSecondary)
            setPadding(dp(15), dp(4), dp(4), 0)
        }
        rootView.addView(bodyView)

        actionButton = TextView(context).apply {
            tag = TAG_ACTION_BUTTON
            textSize = if (compact) 11.5f else 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = UiComponents.rippleSurface(
                fillColor = palette.accent,
                radiusPx = dpf(999f),
                rippleColor = Color.argb(56, 255, 255, 255),
            )
            setPadding(dp(12), dp(6), dp(12), dp(6))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                when (currentState.action) {
                    SilenceRecoveryAction.SWITCH_TO_COMPATIBILITY_MODE -> onSwitchToCompatibility()
                    SilenceRecoveryAction.DISABLE_LOCAL_MUTE -> onDisableLocalMute()
                    SilenceRecoveryAction.RECONNECT_CAST -> onReconnect()
                    SilenceRecoveryAction.NONE, SilenceRecoveryAction.AUTO_REBUILDING -> Unit
                }
            }
        }
        actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(dp(15), dp(8), 0, 0)
            visibility = View.GONE
            addView(actionButton)
        }
        rootView.addView(actionRow)
    }

    fun render(isCasting: Boolean, state: SilenceRecoverySnapshot) {
        currentState = state
        if (!isCasting || !state.active || state.action == SilenceRecoveryAction.NONE) {
            dismissedEpisodeNonce = -1L
            rootView.visibility = View.GONE
            return
        }
        if (dismissedEpisodeNonce == state.episodeNonce) {
            rootView.visibility = View.GONE
            return
        }
        val copy = resolveCopy(context, state)
        if (copy == null) {
            rootView.visibility = View.GONE
            return
        }
        titleView.text = copy.title
        bodyView.text = copy.body
        warningDot.visibility = if (copy.showProgress) View.GONE else View.VISIBLE
        progressSpinner.visibility = if (copy.showProgress) View.VISIBLE else View.GONE
        if (copy.actionLabel != null) {
            actionButton.text = copy.actionLabel
            actionRow.visibility = View.VISIBLE
        } else {
            actionRow.visibility = View.GONE
        }
        rootView.visibility = View.VISIBLE
    }
}
