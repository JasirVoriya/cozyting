package com.cozyting.app.ui

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.cozyting.app.R
import com.cozyting.app.update.UpdateConfig

/**
 * 纯本地静态「官方 QQ 用户群」弹窗（Style B，支持明暗主题与三语本地化）：
 * - 零自动网络请求、零遥测埋点；仅在用户主动点击时打开外部链接、复制群号或保存二维码；
 * - 二维码外层固定圆角纯白底板（#FFFFFF），确保深色与浅色主题下均可清晰扫码；
 * - 若系统无可用应用打开加群链接，自动降级复制群号并 Toast 提示。
 */
object QqGroupDialogController {

    enum class JoinActionResult {
        OPENED_LINK,
        COPIED_FALLBACK,
    }

    fun markUserInteracted(context: Context) {
        PrefsCastSettingsStore(context).qqGroupNudgeDismissed = true
    }

    fun copyGroupId(context: Context): Boolean = runCatching {
        markUserInteracted(context)
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        cm.setPrimaryClip(ClipData.newPlainText("CozyTing QQ Group ID", UpdateConfig.QQ_GROUP_ID))
        true
    }.getOrDefault(false)

    fun openJoinLinkOrFallback(
        context: Context,
        launcher: (Intent) -> Unit = { intent -> context.startActivity(intent) },
    ): JoinActionResult {
        markUserInteracted(context)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(UpdateConfig.QQ_GROUP_JOIN_URL))
        val opened = runCatching {
            launcher(intent)
        }.isSuccess
        if (opened) {
            return JoinActionResult.OPENED_LINK
        }
        copyGroupId(context)
        Toast.makeText(
            context,
            context.getString(R.string.qq_group_join_fallback_toast, UpdateConfig.QQ_GROUP_ID),
            Toast.LENGTH_LONG,
        ).show()
        return JoinActionResult.COPIED_FALLBACK
    }

    fun show(
        activity: Activity,
        palette: UiPalette,
        onUserInteracted: () -> Unit = {},
        onDismissed: () -> Unit = {},
    ): Dialog {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val dp = { v: Int -> UiComponents.dp(activity, v) }
        val cardRadius = UiComponents.dpf(activity, 20f)
        val btnRadius = UiComponents.dpf(activity, 12f)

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

        // 顶栏：标题 + 圆形关闭按钮
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.qq_group_dialog_title)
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

        // 简介文案
        container.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.qq_group_dialog_desc)
                textSize = 12.5f
                setLineSpacing(UiComponents.dpf(activity, 2f), 1.0f)
                setTextColor(palette.textSecondary)
                setPadding(0, dp(8), 0, dp(12))
            },
        )

        // 群名 + 群号 + 圆角白底二维码卡片
        val qrCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiComponents.roundedDrawable(
                fillColor = palette.rowIdleBg,
                radiusPx = UiComponents.dpf(activity, 14f),
                strokeColor = palette.panelBorder,
                strokeWidthPx = dp(1).coerceAtLeast(1),
            )
            setPadding(dp(14), dp(14), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }

        val qrWhiteBox = FrameLayout(activity).apply {
            background = UiComponents.roundedDrawable(
                fillColor = Color.WHITE,
                radiusPx = UiComponents.dpf(activity, 12f),
            )
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        val qrSize = dp(168)
        qrWhiteBox.addView(
            ImageView(activity).apply {
                setImageResource(R.drawable.qq_group_qr)
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = activity.getString(R.string.qq_group_qr_content_desc)
                layoutParams = FrameLayout.LayoutParams(qrSize, qrSize)
            },
        )
        qrCard.addView(qrWhiteBox)

        qrCard.addView(
            TextView(activity).apply {
                text = UpdateConfig.QQ_GROUP_NAME
                textSize = 14.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(palette.textPrimary)
                gravity = Gravity.CENTER
            },
        )
        qrCard.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.qq_group_id_line, UpdateConfig.QQ_GROUP_ID)
                textSize = 12.5f
                typeface = Typeface.MONOSPACE
                setTextColor(palette.textSecondary)
                gravity = Gravity.CENTER
                setPadding(0, dp(3), 0, dp(8))
            },
        )
        qrCard.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.qq_group_btn_save_qr)
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setTextColor(palette.accentBright)
                background = UiComponents.rippleSurface(
                    fillColor = palette.accentSoftBg,
                    radiusPx = UiComponents.dpf(activity, 999f),
                    rippleColor = palette.ripple,
                )
                setPadding(dp(14), dp(6), dp(14), dp(6))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    markUserInteracted(activity)
                    onUserInteracted()
                    val ok = saveQrToGallery(activity)
                    val msg = if (ok) {
                        activity.getString(R.string.qq_group_saved_qr_toast)
                    } else {
                        activity.getString(R.string.sponsor_save_failed)
                    }
                    Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                }
            },
        )
        container.addView(qrCard)

        // 自动通过验证提示卡
        container.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.qq_group_verify_tip, UpdateConfig.QQ_GROUP_VERIFY_ANSWER)
                textSize = 12f
                setLineSpacing(UiComponents.dpf(activity, 2f), 1.0f)
                setTextColor(palette.textPrimary)
                background = UiComponents.roundedDrawable(
                    fillColor = palette.accentSoftBg,
                    radiusPx = btnRadius,
                    strokeColor = palette.panelBorder,
                    strokeWidthPx = dp(1).coerceAtLeast(1),
                )
                setPadding(dp(12), dp(9), dp(12), dp(9))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(12) }
            },
        )

        // 主按钮：一键加群
        container.addView(
            UiComponents.tonalButton(
                context = activity,
                palette = palette,
                label = activity.getString(R.string.qq_group_btn_join),
                primary = true,
            ) {
                openJoinLinkOrFallback(activity)
                onUserInteracted()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) }
            },
        )

        // 次按钮：复制群号
        container.addView(
            UiComponents.tonalButton(
                context = activity,
                palette = palette,
                label = activity.getString(R.string.qq_group_btn_copy_id, UpdateConfig.QQ_GROUP_ID),
                primary = false,
            ) {
                copyGroupId(activity)
                onUserInteracted()
                Toast.makeText(
                    activity,
                    activity.getString(
                        R.string.qq_group_copied_toast,
                        UpdateConfig.QQ_GROUP_ID,
                        UpdateConfig.QQ_GROUP_VERIFY_ANSWER,
                    ),
                    Toast.LENGTH_SHORT,
                ).show()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            },
        )

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(container)
        }

        dialog.setContentView(scroll)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val widthPx = (activity.resources.displayMetrics.widthPixels * 0.90f).toInt()
                .coerceAtMost(dp(380))
            setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.setOnDismissListener { onDismissed() }
        dialog.show()
        return dialog
    }

    private fun saveQrToGallery(context: Context): Boolean = runCatching {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "CozyTing_QQ_Group_QR.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/CozyTing")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        try {
            resolver.openOutputStream(uri)?.use { out ->
                context.resources.openRawResource(R.drawable.qq_group_qr).use { input ->
                    input.copyTo(out)
                }
            } ?: return false
            val ready = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            resolver.update(uri, ready, null, null)
            true
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }.getOrDefault(false)
}
