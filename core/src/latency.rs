//! 发送端延迟估计（诊断用，非音箱协议 RTT）。
//!
//! # 测量定义
//!
//! - **kind = estimate**：用本机墙钟 + 共享 `TIME_OFFSET` + AU 捕获时间戳推算，
//!   **不是**音箱回传的协议实测往返，也不是扬声器内部缓冲实测。
//! - **capture_to_play_est_ms** = `(TIME_OFFSET_us + pts_us − capture_us) / 1000`
//!   其中 `capture_us` 为该 AU 进入发送端队列的时刻（App 路径 = `pushAac` 时刻；
//!   静音源 = 静音帧生成时刻）。包含：捕获后排队、编码后入队、发送调度、
//!   配置的 `playback_delay`（写入 TIME_OFFSET 的那段），以及起播 runway 造成的内容龄。
//! - **schedule_ahead_ms** = `(TIME_OFFSET_us + pts_us − now_us) / 1000`：
//!   相对「现在」，该 AU 按协议还应多久才到播放点（主要为剩余 play-ahead）。
//! - **未包含 / 未知**：单向网络传播时延、音箱内部 playout 缓冲、本机 AudioRecord
//!   硬件环缓在 stamp 之前的部分（未单独探针时不伪造成 0）。
//! - 缺失字段时 JSON 用 `null`，UI 显示「—」/「未知」，**禁止**用 0 或固定预算冒充实测。

use crate::timeline::{SAMPLES_PER_AU, SAMPLE_RATE};

/// 人类可读的测量说明（嵌入 stats JSON，供 App / 日志对照）。
pub const LATENCY_DEFINITION: &str = "estimate: capture_to_play_est_ms=(TIME_OFFSET+PTS-capture_stamp)/1000; \
includes capture_queue+encode_to_au+sender_schedule+configured_playback_delay(+startup_runway age); \
excludes speaker_playout_buffer+network_one_way (unknown). Not protocol RTT.";

/// 一帧 AAC-LC 48k 立体声时长（毫秒，约 21.333）。
pub const AU_DURATION_MS: f64 = (SAMPLES_PER_AU as f64) * 1000.0 / (SAMPLE_RATE as f64);

/// 起播 runway 折合毫秒（诊断预算用）。
pub fn startup_runway_ms(aus: usize) -> i64 {
    (aus as f64 * AU_DURATION_MS).round() as i64
}

/// 根据目标 `playback_delay_us` 自动缩放冷启动预热帧数（AU）：
/// - `>= 700ms`（标准 800/1000ms）：保持官方基线 14 AU（≈299ms）；
/// - `350–699ms`（均衡 400ms）：8 AU（≈171ms）；
/// - `200–349ms`（低延迟 250ms）：5 AU（≈107ms）；
/// - `< 200ms`（极速 150ms 等）：3 AU（≈64ms）。
/// 使冷启动手感与运行期热重锚保持连贯。
pub fn startup_runway_aus_for_delay_us(delay_us: i64) -> usize {
    match delay_us {
        d if d >= 700_000 => 14,
        d if d >= 350_000 => 8,
        d if d >= 200_000 => 5,
        _ => 3,
    }
}

/// 毫秒入口（供跨端展示与 C ABI 共用；`delay_ms <= 0` 视为标准自动档 14 AU）。
pub fn startup_runway_aus_for_delay_ms(delay_ms: i32) -> usize {
    if delay_ms <= 0 {
        14
    } else {
        startup_runway_aus_for_delay_us(delay_ms as i64 * 1000)
    }
}

/// 端到端估计（捕获戳 → 协议播放点）。任一前置条件不满足则 `None`（UI 显示 —）。
///
/// `time_offset_us` 为有符号微秒偏移（运行期重锚 `now - send_pos + delay_us` 合法可为 `0` 或负数），
/// 因此用 `Option<i64>` 显式区分「未初始化」与「有效符号值」。
pub fn capture_to_play_est_ms(
    time_offset_us: Option<i64>,
    pts_us: i64,
    capture_us: i64,
) -> Option<i64> {
    let offset = time_offset_us?;
    if capture_us <= 0 {
        return None;
    }
    let delta_us = i128::from(offset) + i128::from(pts_us) - i128::from(capture_us);
    i64::try_from(delta_us / 1000).ok()
}

/// 相对墙钟的播放超前量。无 TIME_OFFSET 时 `None`。
///
/// `time_offset_us` 为有符号微秒偏移，用 `Option<i64>` 显式区分未初始化与合法的 `<= 0` 值。
pub fn schedule_ahead_ms(
    time_offset_us: Option<i64>,
    pts_us: i64,
    now_us: i64,
) -> Option<i64> {
    let offset = time_offset_us?;
    if now_us <= 0 {
        return None;
    }
    let delta_us = i128::from(offset) + i128::from(pts_us) - i128::from(now_us);
    i64::try_from(delta_us / 1000).ok()
}

/// 将可选毫秒格式化为诊断字符串；缺失为 "—"。
pub fn format_ms_or_dash(v: Option<i64>) -> String {
    match v {
        Some(ms) if ms >= 0 => format!("{ms}"),
        Some(ms) => format!("{ms}"), // 负值也如实显示（时钟回拨/异常），不改成 0
        None => "—".into(),
    }
}

/// 面向跨端 UI（Android / iOS）的单设备归一化展示状态。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum UiReceiverState {
    Connecting,
    Streaming,
    Reconnecting,
    Error,
}

impl UiReceiverState {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Connecting => "connecting",
            Self::Streaming => "streaming",
            Self::Reconnecting => "reconnecting",
            Self::Error => "error",
        }
    }
}

/// 统一把单台接收端的底层 `phase` / `latency_e2e_est_ms` / `error` 归一化为跨端 UI 状态与可显示延迟值。
///
/// 规则（与客户端展示契约对齐）：
/// - `phase == "reconnecting"` → `Reconnecting` + `None`（重连等待不展示旧延迟）
/// - `phase == "taken_over"` → `Error` + `None`（音箱被外部接管退出，不展示旧延迟或加载转圈；由 `external_takeover` 字段与上层暂停态区分）
/// - 其他非空 `error` → `Error` + `None`
/// - `latency_e2e_est_ms` 为非负整数 → `Streaming` + `Some(ms)`
/// - 其余情况（连接中/预热尚未出值/负值异常）→ `Connecting` + `None`（UI 显示加载转圈）
pub fn resolve_receiver_ui_state(
    phase: &str,
    latency_e2e_est_ms: Option<i64>,
    error: Option<&str>,
) -> (UiReceiverState, Option<i64>) {
    if phase.eq_ignore_ascii_case("reconnecting") {
        return (UiReceiverState::Reconnecting, None);
    }
    if phase.eq_ignore_ascii_case("taken_over") {
        return (UiReceiverState::Error, None);
    }
    if error.map(|e| !e.trim().is_empty()).unwrap_or(false) {
        return (UiReceiverState::Error, None);
    }
    match latency_e2e_est_ms {
        Some(ms) if ms >= 0 => (UiReceiverState::Streaming, Some(ms)),
        _ => (UiReceiverState::Connecting, None),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session::STARTUP_RUNWAY_AUS;

    #[test]
    fn e2e_uses_offset_pts_and_capture() {
        // TIME_OFFSET=2_000_000, pts=0, capture=1_000_000 → 1000ms
        assert_eq!(capture_to_play_est_ms(Some(2_000_000), 0, 1_000_000), Some(1000));
        // 含内容龄：capture 更早 → 更大
        assert_eq!(capture_to_play_est_ms(Some(2_000_000), 0, 500_000), Some(1500));
        // 含 PTS 推进
        assert_eq!(capture_to_play_est_ms(Some(2_000_000), 21333, 1_000_000), Some(1021));
    }

    #[test]
    fn e2e_unknown_when_missing_offset_or_capture() {
        assert_eq!(capture_to_play_est_ms(None, 0, 1_000_000), None);
        assert_eq!(capture_to_play_est_ms(Some(2_000_000), 0, 0), None);
        assert_eq!(capture_to_play_est_ms(Some(-587_009), 3_837_009, 0), None);
        assert_eq!(capture_to_play_est_ms(Some(-587_009), 3_837_009, -1), None);
    }

    #[test]
    fn e2e_and_schedule_ahead_accept_zero_and_negative_time_offset() {
        // 合法的 TIME_OFFSET == 0（如 now=3_000_000, send_pos=3_250_000, delay=250_000）
        assert_eq!(capture_to_play_est_ms(Some(0), 3_250_000, 2_980_000), Some(270));
        assert_eq!(schedule_ahead_ms(Some(0), 3_250_000, 3_000_000), Some(250));

        // 复现 #107：运行期 set_delay 重锚后出现合法负值 TIME_OFFSET = -587_009
        // now=3_000_000, send_pos=3_837_009, delay=250_000 → offset=-587_009
        let e2e = capture_to_play_est_ms(Some(-587_009), 3_837_009, 2_980_000);
        let ahead = schedule_ahead_ms(Some(-587_009), 3_837_009, 3_000_000);
        assert_eq!(e2e, Some(270));
        assert_eq!(ahead, Some(250));
        assert_eq!(
            resolve_receiver_ui_state("streaming", e2e, None),
            (UiReceiverState::Streaming, Some(270))
        );

        // 真正未初始化（None）仍返回 None 并回退到 Connecting
        assert_eq!(schedule_ahead_ms(None, 3_837_009, 3_000_000), None);
        assert_eq!(
            resolve_receiver_ui_state("streaming", capture_to_play_est_ms(None, 3_837_009, 2_980_000), None),
            (UiReceiverState::Connecting, None)
        );
    }

    #[test]
    fn schedule_ahead_and_dash() {
        assert_eq!(schedule_ahead_ms(Some(2_000_000), 0, 1_200_000), Some(800));
        assert_eq!(schedule_ahead_ms(None, 0, 1_000_000), None);
        assert_eq!(schedule_ahead_ms(Some(2_000_000), 0, 0), None);
        assert_eq!(format_ms_or_dash(Some(850)), "850");
        assert_eq!(format_ms_or_dash(None), "—");
        // 禁止把未知显示成 0
        assert_ne!(format_ms_or_dash(None), "0");
    }

    #[test]
    fn runway_budget_matches_14_aus() {
        let ms = startup_runway_ms(STARTUP_RUNWAY_AUS);
        assert!((298..=300).contains(&ms), "got {ms}");
    }

    #[test]
    fn startup_runway_scales_with_latency_tier() {
        assert_eq!(startup_runway_aus_for_delay_ms(0), 14);
        assert_eq!(startup_runway_aus_for_delay_ms(800), 14);
        assert_eq!(startup_runway_aus_for_delay_ms(400), 8);
        assert_eq!(startup_runway_aus_for_delay_ms(250), 5);
        assert_eq!(startup_runway_aus_for_delay_ms(150), 3);
    }

    #[test]
    fn definition_states_estimate_not_rtt() {
        assert!(LATENCY_DEFINITION.contains("estimate"));
        assert!(LATENCY_DEFINITION.contains("Not protocol RTT"));
        assert!(LATENCY_DEFINITION.contains("playback_delay"));
    }

    #[test]
    fn ui_receiver_state_normalizes_streaming_connecting_reconnecting_and_error() {
        assert_eq!(
            resolve_receiver_ui_state("streaming", Some(925), None),
            (UiReceiverState::Streaming, Some(925))
        );
        assert_eq!(
            resolve_receiver_ui_state("streaming", Some(0), None),
            (UiReceiverState::Streaming, Some(0))
        );
        assert_eq!(
            resolve_receiver_ui_state("connecting", None, None),
            (UiReceiverState::Connecting, None)
        );
        // 负值异常不展示假数字，回退为加载态
        assert_eq!(
            resolve_receiver_ui_state("streaming", Some(-5), None),
            (UiReceiverState::Connecting, None)
        );
        assert_eq!(
            resolve_receiver_ui_state("reconnecting", Some(880), Some("timeout")),
            (UiReceiverState::Reconnecting, None)
        );
        assert_eq!(
            resolve_receiver_ui_state("failed", Some(880), Some("handshake failed")),
            (UiReceiverState::Error, None)
        );
        assert_eq!(
            resolve_receiver_ui_state("taken_over", Some(880), None),
            (UiReceiverState::Error, None)
        );
    }
}
