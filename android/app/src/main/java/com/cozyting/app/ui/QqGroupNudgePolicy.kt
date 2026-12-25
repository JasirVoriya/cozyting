package com.cozyting.app.ui

/**
 * 本地「官方 QQ 用户群」首页接力轻引导展示裁决（纯本地状态，零网络、零遥测）。
 *
 * 规则：
 * 1. 至少完成 2 次独立成功投送（Delight Moment）；
 * 2. 未被用户关闭，且未在任意入口点击过加群 / 复制群号 / 保存二维码；
 * 3. 当前处于待机非投送状态（绝不在投送中打扰）；
 * 4. 仅在首页底部「添加到控制中心」轻引导条已退场后接力出现，确保底部永不堆叠双横幅。
 */
object QqGroupNudgePolicy {
    const val MIN_SUCCESSFUL_CASTS = 2

    fun shouldShowHomeNudge(
        castSuccessCount: Int,
        qqGroupNudgeDismissed: Boolean,
        isCasting: Boolean,
        qsTileAdded: Boolean,
        qsTileTipDismissed: Boolean,
    ): Boolean {
        if (castSuccessCount < MIN_SUCCESSFUL_CASTS) return false
        if (qqGroupNudgeDismissed) return false
        if (isCasting) return false
        return qsTileAdded || qsTileTipDismissed
    }
}
