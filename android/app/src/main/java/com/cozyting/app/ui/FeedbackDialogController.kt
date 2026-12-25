package com.cozyting.app.ui

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.cozyting.app.R
import com.cozyting.app.diag.AppLog
import com.cozyting.app.diag.DeviceEnvInfo
import com.cozyting.app.update.FeedbackClient
import com.cozyting.app.update.FeedbackMediaEncoder
import com.cozyting.app.update.UpdateConfig
import java.util.concurrent.Executors

/**
 * 「问题反馈」弹窗：精致设备环境卡 + 类型胶囊 + 描述 + 可选截图/日志，经边缘网关代开 GitHub Issue。
 * 仅用户主动点提交时出网。
 */
object FeedbackDialogController {

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "cozyting-feedback").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var imageDelivery: ((List<Uri>) -> Unit)? = null

    @Volatile
    private var receiptSwitcherForTest: ((issueNumber: Int?, issueUrl: String?) -> Unit)? = null

    internal fun triggerSuccessReceiptForTest(issueNumber: Int?, issueUrl: String? = null) {
        receiptSwitcherForTest?.invoke(issueNumber, issueUrl)
    }

    private enum class Category(val id: String, val titleRes: Int) {
        BUG("bug", R.string.feedback_cat_bug),
        COMPAT("compatibility", R.string.feedback_cat_compat),
        FEATURE("feature", R.string.feedback_cat_feature),
        OTHER("other", R.string.feedback_cat_other),
    }

    private data class PickedImage(
        val uri: Uri,
        val thumb: android.graphics.Bitmap?,
    )

    /** 由宿主 Activity 的 onActivityResult 转发多选图片 URI。 */
    fun deliverPickedImages(uris: List<Uri>) {
        imageDelivery?.invoke(uris)
    }

    fun show(
        activity: Activity,
        palette: UiPalette,
        onRequestPickImages: (maxRemaining: Int) -> Unit,
        onOpenQqGroup: (() -> Unit)? = null,
        onDismissed: () -> Unit = {},
    ): Dialog {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val dp = { v: Int -> UiComponents.dp(activity, v) }
        val cardRadius = UiComponents.dpf(activity, 20f)
        var selected = Category.BUG
        val env = DeviceEnvInfo.capture()
        val pickedImages = mutableListOf<PickedImage>()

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

        val formBody = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        container.addView(formBody)

        val receiptBody = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(10), 0, 0)
        }
        container.addView(receiptBody)

        fun showSuccessReceipt(headline: String, issueUrl: String?) {
            formBody.visibility = View.GONE
            receiptBody.removeAllViews()
            receiptBody.visibility = View.VISIBLE

            val okCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = UiComponents.roundedDrawable(
                    fillColor = palette.controlSurface,
                    radiusPx = UiComponents.dpf(activity, 14f),
                    strokeColor = palette.panelBorder,
                    strokeWidthPx = dp(1).coerceAtLeast(1),
                )
                setPadding(dp(14), dp(14), dp(14), dp(14))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(12) }
            }
            val titleRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val checkBadge = FrameLayout(activity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(palette.statusSuccess)
                }
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(10) }
                addView(
                    ImageView(activity).apply {
                        setImageResource(R.drawable.ic_ui_check)
                        setColorFilter(Color.WHITE)
                        layoutParams = FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER)
                    },
                )
            }
            titleRow.addView(checkBadge)
            titleRow.addView(
                TextView(activity).apply {
                    text = headline
                    textSize = 14.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(palette.textPrimary)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                },
            )
            okCard.addView(titleRow)
            okCard.addView(
                TextView(activity).apply {
                    text = activity.getString(R.string.feedback_success_qq_receipt_note)
                    textSize = 12.5f
                    setTextColor(palette.textSecondary)
                    setLineSpacing(UiComponents.dpf(activity, 2.5f), 1f)
                    setPadding(0, dp(10), 0, 0)
                },
            )
            receiptBody.addView(okCard)

            receiptBody.addView(
                UiComponents.tonalButton(
                    context = activity,
                    palette = palette,
                    label = activity.getString(R.string.qq_group_home_nudge_cta),
                    primary = true,
                ) {
                    dialog.dismiss()
                    if (onOpenQqGroup != null) {
                        onOpenQqGroup()
                    } else {
                        QqGroupDialogController.show(activity, palette)
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(8) }
                },
            )

            val validUrl = issueUrl?.takeIf { UpdateConfig.isAllowedHttpsUrl(it) }
            if (validUrl != null) {
                receiptBody.addView(
                    UiComponents.tonalButton(
                        context = activity,
                        palette = palette,
                        label = activity.getString(R.string.feedback_success_view_issue),
                        primary = false,
                    ) {
                        runCatching {
                            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(validUrl)))
                        }
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = dp(8) }
                    },
                )
            }

            receiptBody.addView(
                UiComponents.tonalButton(
                    context = activity,
                    palette = palette,
                    label = activity.getString(R.string.common_close),
                    primary = false,
                ) {
                    dialog.dismiss()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                },
            )
        }

        formBody.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.feedback_dialog_desc)
                textSize = 12.5f
                setTextColor(palette.textSecondary)
                setLineSpacing(UiComponents.dpf(activity, 2f), 1f)
                setPadding(0, dp(8), 0, dp(12))
            },
        )

        formBody.addView(buildEnvCard(activity, palette, env, dp))

        formBody.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.feedback_category_label)
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(palette.textPrimary)
                setPadding(0, dp(14), 0, dp(6))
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
        formBody.addView(chipRow)

        formBody.addView(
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
        formBody.addView(input)

        formBody.addView(
            TextView(activity).apply {
                text = activity.getString(
                    R.string.feedback_screenshots_label,
                    UpdateConfig.MAX_FEEDBACK_MEDIA_ITEMS,
                )
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(palette.textPrimary)
                setPadding(0, dp(12), 0, dp(6))
            },
        )
        formBody.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.feedback_screenshots_hint)
                textSize = 11.5f
                setTextColor(palette.textTertiary)
                setPadding(0, 0, 0, dp(6))
            },
        )

        val mediaRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val mediaScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(mediaRow)
        }
        formBody.addView(mediaScroll)

        fun refreshMediaRow() {
            mediaRow.removeAllViews()
            val thumbSize = dp(64)
            pickedImages.forEachIndexed { index, item ->
                val wrap = FrameLayout(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(thumbSize, thumbSize).apply {
                        marginEnd = dp(8)
                    }
                    background = UiComponents.roundedDrawable(
                        fillColor = palette.controlSurface,
                        radiusPx = UiComponents.dpf(activity, 10f),
                        strokeColor = palette.panelBorder,
                        strokeWidthPx = dp(1).coerceAtLeast(1),
                    )
                }
                wrap.addView(
                    ImageView(activity).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        setImageBitmap(item.thumb)
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                    },
                )
                wrap.addView(
                    TextView(activity).apply {
                        text = "×"
                        textSize = 12f
                        setTextColor(Color.WHITE)
                        gravity = Gravity.CENTER
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(0xCC000000.toInt())
                        }
                        layoutParams = FrameLayout.LayoutParams(dp(20), dp(20)).apply {
                            gravity = Gravity.TOP or Gravity.END
                            setMargins(0, dp(4), dp(4), 0)
                        }
                        isClickable = true
                        setOnClickListener {
                            pickedImages.removeAt(index)
                            refreshMediaRow()
                        }
                    },
                )
                mediaRow.addView(wrap)
            }
            if (pickedImages.size < UpdateConfig.MAX_FEEDBACK_MEDIA_ITEMS) {
                val add = TextView(activity).apply {
                    text = "+"
                    textSize = 22f
                    gravity = Gravity.CENTER
                    setTextColor(palette.accent)
                    background = UiComponents.roundedDrawable(
                        fillColor = palette.controlSurface,
                        radiusPx = UiComponents.dpf(activity, 10f),
                        strokeColor = palette.panelBorder,
                        strokeWidthPx = dp(1).coerceAtLeast(1),
                    )
                    layoutParams = LinearLayout.LayoutParams(thumbSize, thumbSize)
                    isClickable = true
                    isFocusable = true
                    contentDescription = activity.getString(R.string.feedback_screenshots_add)
                    setOnClickListener {
                        val remain = UpdateConfig.MAX_FEEDBACK_MEDIA_ITEMS - pickedImages.size
                        if (remain > 0) onRequestPickImages(remain)
                    }
                }
                mediaRow.addView(add)
            }
        }
        refreshMediaRow()

        val localDelivery: (List<Uri>) -> Unit = delivery@{ uris ->
            if (activity.isFinishing || activity.isDestroyed || !dialog.isShowing) return@delivery
            val remain = UpdateConfig.MAX_FEEDBACK_MEDIA_ITEMS - pickedImages.size
            if (remain <= 0) return@delivery
            val accepted = uris.filter { uri ->
                pickedImages.none { it.uri == uri }
            }.take(remain)
            if (accepted.isEmpty()) return@delivery
            accepted.forEach { uri ->
                val thumb = runCatching {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    activity.contentResolver.openInputStream(uri)?.use {
                        BitmapFactory.decodeStream(it, null, bounds)
                    }
                    var sample = 1
                    while ((bounds.outWidth / sample) > 256 || (bounds.outHeight / sample) > 256) {
                        sample *= 2
                    }
                    activity.contentResolver.openInputStream(uri)?.use { again ->
                        BitmapFactory.decodeStream(
                            again,
                            null,
                            BitmapFactory.Options().apply { inSampleSize = sample },
                        )
                    }
                }.getOrNull()
                pickedImages.add(PickedImage(uri, thumb))
            }
            refreshMediaRow()
        }
        imageDelivery = localDelivery

        val includeLogs = CheckBox(activity).apply {
            text = activity.getString(R.string.feedback_include_logs)
            setTextColor(palette.textSecondary)
            textSize = 12.5f
            isChecked = true
            setPadding(0, dp(10), 0, dp(4))
            buttonTintList = android.content.res.ColorStateList.valueOf(palette.accent)
        }
        formBody.addView(includeLogs)

        val status = TextView(activity).apply {
            textSize = 12f
            setTextColor(palette.textTertiary)
            setPadding(0, dp(4), 0, dp(8))
            visibility = View.GONE
        }
        formBody.addView(status)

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

            val imageUris = pickedImages.map { it.uri }
            ioExecutor.execute {
                val logs = if (includeLogs.isChecked) {
                    runCatching {
                        AppLog.exportFile(activity.applicationContext, buildDiagHeader(env)).readText()
                    }.getOrNull()
                } else {
                    null
                }
                val media = ArrayList<FeedbackClient.MediaItem>(imageUris.size)
                var encodeFailed = 0
                imageUris.forEach { uri ->
                    val item = FeedbackMediaEncoder.encode(activity.applicationContext, uri)
                    if (item != null) media.add(item) else encodeFailed += 1
                }
                if (imageUris.isNotEmpty() && media.isEmpty()) {
                    main.post {
                        if (activity.isFinishing || activity.isDestroyed) return@post
                        submitting = false
                        submit.alpha = 1f
                        status.visibility = View.VISIBLE
                        status.setTextColor(palette.statusWarning)
                        status.text = activity.getString(R.string.feedback_screenshots_encode_all_failed)
                        Toast.makeText(activity, status.text, Toast.LENGTH_LONG).show()
                    }
                    return@execute
                }
                val result = FeedbackClient.submit(
                    FeedbackClient.Payload(
                        category = selected.id,
                        description = desc,
                        env = env,
                        logs = logs,
                        media = media,
                    ),
                )
                main.post {
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    submitting = false
                    submit.alpha = 1f
                    when (result) {
                        is FeedbackClient.Result.Ok -> {
                            val num = result.issueNumber
                            val base = if (num != null) {
                                activity.getString(R.string.feedback_success_numbered, num)
                            } else {
                                activity.getString(R.string.feedback_success)
                            }
                            val headline = if (encodeFailed > 0) {
                                "$base · " + activity.getString(
                                    R.string.feedback_screenshots_encode_partial,
                                    encodeFailed,
                                )
                            } else {
                                base
                            }
                            showSuccessReceipt(headline, result.htmlUrl)
                        }
                        is FeedbackClient.Result.Err -> {
                            status.setTextColor(palette.statusWarning)
                            status.text = activity.getString(R.string.feedback_failed, result.message)
                        }
                    }
                }
            }
        }
        formBody.addView(submit)

        // 底部克制的官方 QQ 群互助入口（日常使用咨询可快速加群）
        val qqHintRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiComponents.rippleSurface(
                fillColor = palette.controlSurface,
                radiusPx = UiComponents.dpf(activity, 12f),
                rippleColor = palette.ripple,
                strokeColor = palette.panelBorder,
                strokeWidthPx = dp(1).coerceAtLeast(1),
            )
            setPadding(dp(12), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (onOpenQqGroup != null) {
                    onOpenQqGroup()
                } else {
                    QqGroupDialogController.show(activity, palette)
                }
            }
        }
        qqHintRow.addView(
            ImageView(activity).apply {
                setImageResource(R.drawable.ic_ui_community)
                setColorFilter(palette.accent)
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                    marginEnd = dp(8)
                }
            },
        )
        qqHintRow.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.feedback_qq_group_hint)
                textSize = 12f
                setTextColor(palette.textSecondary)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                }
            },
        )
        qqHintRow.addView(
            ImageView(activity).apply {
                setImageResource(R.drawable.ic_ui_chevron_right)
                setColorFilter(palette.textTertiary)
                layoutParams = LinearLayout.LayoutParams(dp(14), dp(14))
            },
        )
        formBody.addView(qqHintRow)

        receiptSwitcherForTest = { num, url ->
            val headline = if (num != null) {
                activity.getString(R.string.feedback_success_numbered, num)
            } else {
                activity.getString(R.string.feedback_success)
            }
            showSuccessReceipt(headline, url)
        }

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
        dialog.setOnDismissListener {
            if (imageDelivery === localDelivery) {
                imageDelivery = null
            }
            receiptSwitcherForTest = null
            pickedImages.forEach { it.thumb?.recycle() }
            pickedImages.clear()
            onDismissed()
        }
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

    private fun buildEnvCard(
        activity: Activity,
        palette: UiPalette,
        env: DeviceEnvInfo,
        dp: (Int) -> Int,
    ): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiComponents.roundedDrawable(
                fillColor = palette.controlSurface,
                radiusPx = UiComponents.dpf(activity, 14f),
                strokeColor = palette.panelBorder,
                strokeWidthPx = dp(1).coerceAtLeast(1),
            )
            setPadding(dp(12), dp(12), dp(12), dp(10))
        }

        card.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.feedback_env_card_title)
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(palette.textTertiary)
                letterSpacing = 0.04f
                setPadding(0, 0, 0, dp(10))
            },
        )

        val hero = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val iconWrap = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(palette.accentSoftBg)
            }
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                marginEnd = dp(10)
            }
        }
        iconWrap.addView(
            ImageView(activity).apply {
                setImageResource(R.drawable.ic_ui_phone)
                setColorFilter(palette.accent)
                layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
            },
        )
        hero.addView(iconWrap)

        val heroText = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        heroText.addView(
            TextView(activity).apply {
                text = env.displayDeviceName
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setTextColor(palette.textPrimary)
                maxLines = 2
            },
        )
        val modelLine = listOf(env.brand, env.modelCode)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" · ")
        if (modelLine.isNotBlank() && !modelLine.equals(env.displayDeviceName, ignoreCase = true)) {
            heroText.addView(
                TextView(activity).apply {
                    text = modelLine
                    textSize = 11.5f
                    setTextColor(palette.textSecondary)
                    setPadding(0, dp(2), 0, 0)
                },
            )
        }
        hero.addView(heroText)
        card.addView(hero)

        card.addView(
            View(activity).apply {
                setBackgroundColor(palette.panelBorder)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(1).coerceAtLeast(1),
                ).apply {
                    topMargin = dp(12)
                    bottomMargin = dp(8)
                }
            },
        )

        val rows = listOf(
            activity.getString(R.string.feedback_env_label_rom) to env.oemRomLabel,
            activity.getString(R.string.feedback_env_label_android) to
                "Android ${env.androidRelease} · API ${env.androidSdk}",
            activity.getString(R.string.feedback_env_label_app) to
                "${env.appVersion} (${env.appVersionCode})",
        )
        rows.forEachIndexed { index, (label, value) ->
            card.addView(envFactRow(activity, palette, label, value, dp, index < rows.lastIndex))
        }
        return card
    }

    private fun envFactRow(
        activity: Activity,
        palette: UiPalette,
        label: String,
        value: String,
        dp: (Int) -> Int,
        withBottomPad: Boolean,
    ): View {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(0, dp(4), 0, if (withBottomPad) dp(4) else 0)
            addView(
                TextView(activity).apply {
                    text = label
                    textSize = 11.5f
                    setTextColor(palette.textTertiary)
                    layoutParams = LinearLayout.LayoutParams(dp(72), ViewGroup.LayoutParams.WRAP_CONTENT)
                },
            )
            addView(
                TextView(activity).apply {
                    text = value
                    textSize = 12.5f
                    setTextColor(palette.textPrimary)
                    setTypeface(null, Typeface.NORMAL)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                },
            )
        }
    }

    private fun buildDiagHeader(env: DeviceEnvInfo): String {
        return buildString {
            appendLine("=== CozyTing Feedback Attachment ===")
            appendLine("app_version: ${env.appVersion} (${env.appVersionCode})")
            appendLine("device_name: ${env.displayDeviceName}")
            appendLine("market_name: ${env.marketName.ifBlank { "-" }}")
            appendLine("brand/model: ${env.brand} / ${env.modelCode}")
            appendLine("oem_rom: ${env.oemRomLabel}")
            appendLine("android: ${env.androidRelease} (API ${env.androidSdk})")
            appendLine("build_display: ${env.buildDisplay}")
        }
    }
}
