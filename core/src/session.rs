//! 可运行的投送会话：N 台音箱、一条共享 AAC 时间线、一个共享 TIME_OFFSET。
//!
//! 会话流程：
//! - 每台音箱：8899 引导 → `preparePlayback` → 绑定 UDP 计时 + 反向 TCP 监听 → `Open` → 接受 RTSP/辅助/音频三条回连
//!   → RTSP 握手到 `PLAY` → `TIME_OFFSET`（组共享）→ 运行期控制（心跳/音量/通知）→ 媒体写线程；
//! - 组同步：最后一台到达 `PLAY` 时预读 14 个 AU，然后取 `offset = now + delay`；
//! - 媒体时钟：单线程按起播预热节奏 + 21.333ms 推进共享 PTS，每台音箱独立维护打包器与发送队列。

use crate::clock::now_us;
use crate::clock_sync::TimerServer;
use crate::commands as c;
use crate::control::{ControlSession, RuntimeWriter, SourceIdentity};
use crate::frame::{
    decode_notify_detail, decode_volume_ack, encode_volume, format_compact_hex,
    is_volume_notify_label, Frame, NotifyValue,
};
use crate::latency::{self, LATENCY_DEFINITION};
use crate::media::{Packetizer, PacketizerState};
use crate::rtsp::{read_message, SourceRtsp};
use crate::timeline::{OutputTimestamp, SharedTimeline};
use crate::{Error, Result};
use std::collections::VecDeque;
use std::io::{BufReader, Write};
use std::net::{Ipv4Addr, Shutdown, TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU32, AtomicU64, Ordering};
use std::sync::mpsc::{sync_channel, Receiver as ChanRx, SyncSender, TrySendError};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

pub const STARTUP_RUNWAY_AUS: usize = 14;
pub const MAX_RECEIVERS: usize = 63;
pub const MIN_PLAYBACK_DELAY_US: i64 = 50_000;
pub const MAX_PLAYBACK_DELAY_US: i64 = 5_000_000;
/// 单台音箱连续自动重连失败熔断上限，避免反复 Open/CLOSE 拍打嵌入式音箱固件导致其离线死机。
pub const MAX_RECONNECT_ATTEMPTS: u32 = 3;
/// 首次晚加入失败后重试前的冷却时长，给音箱留出 CLOSE 状态回收窗口。
const LATE_JOIN_RETRY_COOLDOWN: Duration = Duration::from_millis(1500);

/// 判断单台音箱在已连续失败 `attempts_so_far` 次后，是否仍允许继续自动重连。
pub fn should_attempt_reconnect(attempts_so_far: u32, max_attempts: u32) -> bool {
    attempts_so_far < max_attempts
}

/// 判断 8899 `NOTIFY` 帧是否表示音箱侧显式接管/主动退出（如小爱同学语音接管 `seize=2`）。
/// 注意：单次唤醒小爱问话仅发 `key-pause=null` / `key-resume=null`（无 `seize` / `TEARDOWN`），
/// 绝不可将单纯的 `key-pause` 误判为接管或永久断连。
pub fn is_takeover_notify(label: &str, value: Option<u8>) -> bool {
    label.eq_ignore_ascii_case("seize") && value != Some(0)
}

/// 判断 RTSP 运行期请求方法是否表示音箱侧主动终止投送会话。
pub fn is_takeover_rtsp_method(method: &str) -> bool {
    method.eq_ignore_ascii_case("TEARDOWN")
}

/// 会话暂停原因（区分用户主动暂停与全员音箱被外部接管退出触发的自动暂停）。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PauseReason {
    User,
    ExternalTakeover,
}

impl PauseReason {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::User => "user",
            Self::ExternalTakeover => "external_takeover",
        }
    }
}

/// 仅强制静音保护（`Some(0)`）需要独立的 `premute` 8899 短连接预先把音箱压到 0 并校验；
/// 普通目标音量（`> 0`）直接复用单条 8899 长连接在 `PLAY` 就绪后设音量，与官方单连接行为一致，
/// 避免每次建连/重连都对音箱执行「建连 → SetVolume → CLOSE → 300ms → 再建连」。
pub fn needs_separate_premute_session(premute: Option<u8>) -> bool {
    premute == Some(0)
}

pub fn clamp_playback_delay_us(delay_us: i64) -> i64 {
    delay_us.clamp(MIN_PLAYBACK_DELAY_US, MAX_PLAYBACK_DELAY_US)
}

/// 起播突发预热节奏（毫秒），之后按 1024/48000 s 推进。
const STARTUP_DUE_MS: [f64; 19] = [
    0.000, 0.000, 0.812, 0.812, 3.463, 4.230, 20.360, 22.199, 23.864, 40.903, 42.905, 62.727, 84.784,
    111.306, 128.829, 148.735, 170.391, 202.805, 211.654,
];
const AU_MS: f64 = 1024.0 / 48_000.0 * 1000.0;
/// 触发发送节拍器重锚的最小停顿阈值（600ms）：
/// 显著高于日常切应用/回桌面/锁屏引发的 10–250ms 线程调度与采集回调抖动，
/// 短时抖动期间保持节拍锚点不前移，让发送线程平滑追赶消化队列，避免节拍落后于 48kHz 采集速率而连环丢帧；
/// 仅在真实长停顿（单次修正或累计节拍滞后达到阈值）时同步前移节拍锚点，防止停顿恢复把延迟锁死在数秒。
const PACER_REANCHOR_MIN_CORRECTION_US: i64 = 600_000;
/// 触发停顿恢复积压清理的最小单次前向时间线修正阈值（600ms）：
/// 与 `PACER_REANCHOR_MIN_CORRECTION_US` 对齐，避免短时 UI 抖动误触发 `flush_all()` 诱发二次卡顿，
/// 同时确保真实长停顿（如 1–3s 后台冻结）恢复时立即清空队列中陈旧积压 AU。
const STALL_FLUSH_CORRECTION_THRESHOLD_US: i64 = 600_000;
/// 稳态流式通道允许保留的最大积压帧数（28 AU ≈ 597ms，与 600ms 停顿阈值对齐）：
/// 足以完整兜住 10–16 帧级别的短时上游突发与常规调度抖动而不误裁剪；
/// 超过上限（如长停顿恢复后上游音频缓冲突发灌入数十帧）时裁剪至 `LIVE_BACKLOG_KEEP_AUS`。
const MAX_LIVE_BACKLOG_AUS: usize = 28;
/// 触发稳态积压裁剪后保留的最新 AU 数（2 AU ≈ 43ms），兼顾低延迟与抗瞬时欠载缓冲。
const LIVE_BACKLOG_KEEP_AUS: usize = 2;
/// 通道内单帧最大允许排队龄（800ms）：高于稳态突发缓冲上限（≈597ms）加编码开销，
/// 避免正常 10–16 帧突发被误判陈旧，同时在真实长停顿后及时清理过时帧。
const STALE_AU_MAX_AGE_US: i64 = 800_000;
/// 单次轮询从流式通道非阻塞排空的安全上限，避免异常源导致无限循环。
const MAX_DRAIN_PER_POLL: usize = 256;

fn due_after_ms(sent: u64) -> f64 {
    if (sent as usize) < STARTUP_DUE_MS.len() {
        STARTUP_DUE_MS[sent as usize]
    } else {
        STARTUP_DUE_MS[STARTUP_DUE_MS.len() - 1] + (sent - (STARTUP_DUE_MS.len() as u64 - 1)) as f64 * AU_MS
    }
}

fn due_after_us(sent: u64) -> u64 {
    (due_after_ms(sent) * 1000.0).round() as u64
}

/// 带捕获墙钟戳的 AAC AU（µs）。用于端到端延迟估计，不是协议字段。
#[derive(Clone, Debug)]
pub struct CapturedAu {
    /// App：`pushAac` 时刻；静音源：生成该帧的时刻。
    pub capture_us: i64,
    pub aac: Vec<u8>,
}

/// `AuSource::poll_au` 的单步结果，避免 `ChannelSource` 无期限阻塞并长期占用 `media` 互斥锁。
#[derive(Clone, Debug)]
pub enum PollAu {
    Au(CapturedAu),
    Pending,
    Ended,
}

/// AAC-LC 48k 立体声原始 AU 来源（不含 ADTS）。`None` = 结束。
pub trait AuSource: Send {
    fn next_au(&mut self) -> Option<CapturedAu>;
    /// 带超时的轮询读取：默认退化为 `next_au()`，`ChannelSource` 实现为 `recv_timeout`。
    fn poll_au(&mut self, _timeout: Duration) -> PollAu {
        match self.next_au() {
            Some(au) => PollAu::Au(au),
            None => PollAu::Ended,
        }
    }
    /// 非阻塞读取一条已就绪的积压 AU（不等待）；默认返回 `None`（仅流式通道源如 `ChannelSource` 实现）。
    fn try_next_au(&mut self) -> Option<CapturedAu> { None }
    /// 丢掉积压 AU；返回丢弃条数（连接期 backlog / 暂停前缓冲）。
    fn flush(&mut self) -> usize { 0 }
}

/// 全零 PCM 编出的 AAC-LC 立体声静音帧（ffmpeg aac 编码器输出的稳定帧，6 字节）。
pub const SILENT_AAC_LC_STEREO: [u8; 6] = [0x21, 0x10, 0x04, 0x60, 0x8c, 0x1c];

pub struct SilenceSource {
    pub remaining: Option<u64>,
}
impl AuSource for SilenceSource {
    fn next_au(&mut self) -> Option<CapturedAu> {
        if let Some(r) = self.remaining.as_mut() {
            if *r == 0 { return None }
            *r -= 1;
        }
        Some(CapturedAu { capture_us: now_us(), aac: SILENT_AAC_LC_STEREO.to_vec() })
    }
}

/// 由外部（JNI/MediaCodec）推入的 AU。
pub struct ChannelSource(pub ChanRx<CapturedAu>);
impl AuSource for ChannelSource {
    fn next_au(&mut self) -> Option<CapturedAu> {
        self.0.recv().ok()
    }
    fn poll_au(&mut self, timeout: Duration) -> PollAu {
        match self.0.recv_timeout(timeout) {
            Ok(au) => PollAu::Au(au),
            Err(std::sync::mpsc::RecvTimeoutError::Timeout) => PollAu::Pending,
            Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => PollAu::Ended,
        }
    }
    fn try_next_au(&mut self) -> Option<CapturedAu> {
        self.0.try_recv().ok()
    }
    fn flush(&mut self) -> usize {
        let mut n = 0;
        while self.0.try_recv().is_ok() { n += 1 }
        n
    }
}

#[derive(Clone, Debug)]
pub struct CastConfig {
    pub identity: SourceIdentity,
    pub playback_delay_us: i64,
    /// 推流前先用独立 8899 会话把音量设到该值（调试静音用 Some(0)）。
    pub premute: Option<u8>,
    /// RTSP 就绪（PLAY + TIME_OFFSET）后对该音箱设一次音量（None 不设）。中途加入/重连的音箱同样适用。
    pub volume_after_play: Option<u8>,
    /// 控制通道超过该时长没有收到任何帧（心跳 ACK 每 5 s 一次）就判定断线。
    pub heartbeat_timeout: Duration,
    /// 断线后自动重连（复用当前组 TIME_OFFSET，等同中途加入）。
    pub auto_reconnect: bool,
    /// 8899 认证链路：Legacy（明文挑战应答）/ Safety（SafetyAuth 互验后全加密）/
    /// Auto（先尝试明文，引导失败再换新连接走 Safety）。
    pub auth: AuthMode,
}

impl Default for CastConfig {
    fn default() -> Self {
        Self {
            identity: SourceIdentity::default(),
            playback_delay_us: crate::netinfo::DELAY_DEFAULT_US,
            premute: None,
            volume_after_play: None,
            heartbeat_timeout: crate::control::DEFAULT_HEARTBEAT_TIMEOUT,
            auto_reconnect: true,
            auth: AuthMode::Auto,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum AuthMode { Legacy, Safety, Auto }

impl AuthMode {
    pub fn parse(s: &str) -> Self {
        match s { "safety" => Self::Safety, "legacy" => Self::Legacy, _ => Self::Auto }
    }
    pub fn as_str(self) -> &'static str {
        match self { Self::Auto => "auto", Self::Legacy => "legacy", Self::Safety => "safety" }
    }
}

/// 全失败时的结构化摘要（含 auth/phase；无密钥/音频）。v6 全失败路径曾只回 `ip: error`，丢掉 auth。
pub fn connect_failure_summary(stats: &[ReceiverStats]) -> String {
    stats.iter().map(|s| {
        format!(
            "{}: auth={} phase={} mirror={:?} state={:?} err={}",
            s.ip,
            if s.auth.is_empty() { "?" } else { s.auth.as_str() },
            s.phase,
            s.mirror_mode,
            s.state,
            s.error.as_deref().unwrap_or("")
        )
    }).collect::<Vec<_>>().join(" | ")
}

/// 历史真成功（04 Safety / 07 安装 App / E3 L17A）INITIAL：mirror_mode=2,state=0。
/// 来自 bootstrap/prepare 的 GET_*，不是 PLAY 后的 notify。
pub fn preopen_matches_historical_success(mirror: Option<u32>, state: Option<u32>) -> bool {
    mirror == Some(2) && state == Some(0)
}

/// v7 E1/E2/E2A LX06 失败摘要：mirror_mode=1,state=2（Open 超时前无 notify 刷新）。
pub fn preopen_matches_v7_lx06_timeout(mirror: Option<u32>, state: Option<u32>) -> bool {
    mirror == Some(1) && state == Some(2)
}

/// 按模式建立已引导的控制会话；返回 (会话, 实际使用的链路名)。
pub fn connect_bootstrapped(ip: Ipv4Addr, id: &SourceIdentity, mode: AuthMode) -> Result<(ControlSession, &'static str)> {
    let safety = |ip| -> Result<(ControlSession, &'static str)> {
        let mut ctl = ControlSession::connect(ip)?;
        ctl.bootstrap_safety(id)?;
        Ok((ctl, "safety"))
    };
    match mode {
        AuthMode::Safety => safety(ip),
        AuthMode::Legacy | AuthMode::Auto => {
            let mut ctl = ControlSession::connect(ip)?;
            match ctl.bootstrap_legacy(id) {
                Ok(()) => Ok((ctl, "legacy")),
                Err(e) if mode == AuthMode::Auto => {
                    drop(ctl);
                    log::warn!("[{ip}] legacy bootstrap failed ({e}); falling back to Safety");
                    safety(ip).map_err(|e2| Error::Protocol(format!("legacy failed: {e}; safety fallback failed: {e2}")))
                }
                Err(e) => Err(e),
            }
        }
    }
}

#[derive(Clone, Debug, Default)]
pub struct ReceiverStats {
    pub auth: String,
    /// GetDeviceInfo 里的 channel 字段（center/left/right）。
    pub device_channel: Option<String>,
    pub ip: String,
    pub phase: String,
    pub volume_original: Option<u8>,
    pub volume_premute_ack: Option<u8>,
    pub volume_now: Option<u8>,
    pub mirror_mode: Option<u32>,
    pub state: Option<u32>,
    pub rtsp_caps: String,
    pub setup_transport: String,
    pub time_offset_us: Option<i64>,
    pub timer_requests: u64,
    pub video_latency_msgs: u64,
    pub rtsp_runtime_requests: u64,
    pub heartbeat_acks: u64,
    pub notifies: Vec<String>,
    pub aus_written: u64,
    pub bytes_written: u64,
    pub runtime_time_offsets_sent: u64,
    pub runtime_time_offsets_acked: u64,
    pub pauses_acked: u64,
    pub resumes_acked: u64,
    pub volume_after_play_ack: Option<u8>,
    pub reconnects: u64,
    pub joined_late: bool,
    pub aus_blackholed: u64,
    /// GetChannel(0x18) 的 ACK 载荷（十六进制）；None = 未查询或未应答。
    pub channel_ack: Option<String>,
    /// 最近成功写出的 AU 的 PTS（µs，相对时间线）；None = 尚未写出。
    pub last_pts_us: Option<i64>,
    /// 该 AU 的捕获戳（µs）；None = 未知。
    pub last_capture_us: Option<i64>,
    /// 估计捕获→协议播放点（ms）；None = 未知（UI 显示 —）。
    pub latency_e2e_est_ms: Option<i64>,
    /// 相对墙钟的播放超前（ms）；None = 未知。
    pub latency_schedule_ahead_ms: Option<i64>,
    pub error: Option<String>,
    /// 是否因音箱侧显式接管/主动退出（`notify seize` / `RTSP TEARDOWN`）而退出；禁止自动重连抢回。
    pub external_takeover: bool,
    /// 显式接管/退出的结构化原因（如 `"notify:seize=2"` / `"rtsp:teardown"`）；非接管时为 `None`。
    pub takeover_reason: Option<String>,
}

fn json_str(s: &str) -> String {
    let mut o = String::from("\"");
    for ch in s.chars() {
        match ch {
            '"' => o += "\\\"",
            '\\' => o += "\\\\",
            '\n' => o += "\\n",
            '\r' => o += "\\r",
            c if (c as u32) < 0x20 => o += &format!("\\u{:04x}", c as u32),
            c => o.push(c),
        }
    }
    o + "\""
}
fn opt<T: std::fmt::Display>(v: &Option<T>) -> String {
    v.as_ref().map(|x| x.to_string()).unwrap_or_else(|| "null".into())
}

impl ReceiverStats {
    pub fn to_json(&self) -> String {
        let n: Vec<String> = self.notifies.iter().rev().take(20).rev().map(|s| json_str(s)).collect();
        let (ui_state, display_latency_ms) = latency::resolve_receiver_ui_state(
            &self.phase,
            self.latency_e2e_est_ms,
            self.error.as_deref(),
        );
        format!(
            "{{\"ip\":{},\"auth\":{:?},\"device_channel\":{},\"phase\":{},\"ui_state\":{},\"display_latency_ms\":{},\"volume_original\":{},\"volume_premute_ack\":{},\"volume_now\":{},\"mirror_mode\":{},\"state\":{},\"setup_transport\":{},\"time_offset_us\":{},\"timer_requests\":{},\"video_latency_msgs\":{},\"rtsp_runtime_requests\":{},\"heartbeat_acks\":{},\"aus_written\":{},\"bytes_written\":{},\"runtime_time_offsets_sent\":{},\"runtime_time_offsets_acked\":{},\"pauses_acked\":{},\"resumes_acked\":{},\"volume_after_play_ack\":{},\"reconnects\":{},\"joined_late\":{},\"aus_blackholed\":{},\"channel_ack\":{},\"latency_e2e_est_ms\":{},\"latency_schedule_ahead_ms\":{},\"notifies\":[{}],\"error\":{},\"external_takeover\":{},\"takeover_reason\":{}}}",
            json_str(&self.ip), self.auth, self.device_channel.as_ref().map(|c| json_str(c)).unwrap_or("null".into()), json_str(&self.phase), json_str(ui_state.as_str()), opt(&display_latency_ms), opt(&self.volume_original), opt(&self.volume_premute_ack), opt(&self.volume_now),
            opt(&self.mirror_mode), opt(&self.state), json_str(&self.setup_transport), opt(&self.time_offset_us), self.timer_requests,
            self.video_latency_msgs, self.rtsp_runtime_requests, self.heartbeat_acks, self.aus_written, self.bytes_written,
            self.runtime_time_offsets_sent, self.runtime_time_offsets_acked, self.pauses_acked, self.resumes_acked,
            opt(&self.volume_after_play_ack), self.reconnects, self.joined_late, self.aus_blackholed,
            self.channel_ack.as_deref().map(json_str).unwrap_or_else(|| "null".into()),
            opt(&self.latency_e2e_est_ms), opt(&self.latency_schedule_ahead_ms),
            n.join(","), self.error.as_deref().map(json_str).unwrap_or_else(|| "null".into()),
            self.external_takeover,
            self.takeover_reason.as_deref().map(json_str).unwrap_or_else(|| "null".into())
        )
    }
}

struct SharedAu {
    ts: OutputTimestamp,
    pts_us: i64,
    capture_us: i64,
    aac: Vec<u8>,
}

struct ReceiverHandle {
    ip: Ipv4Addr,
    stats: Arc<Mutex<ReceiverStats>>,
    runtime: RuntimeWriter,
    pending_ack: Arc<Mutex<Option<(u16, SyncSender<Frame>)>>>,
    media_tx: SyncSender<Arc<SharedAu>>,
    sockets: Vec<TcpStream>,
    timer_stop: Arc<AtomicBool>,
    alive: Arc<AtomicBool>,
    /// 音箱侧显式接管/退出标记（收到 `notify seize` 或 RTSP 运行期 `TEARDOWN` 后置位）。
    external_takeover: Arc<AtomicBool>,
    /// RTSP 反向连接的写端（握手结束后与运行期循环共用）与下一个源端发起请求的 CSeq（握手用到 5）。
    rtsp_writer: Arc<Mutex<TcpStream>>,
    rtsp: Arc<SourceRtsp>,
    rtsp_cseq: Arc<AtomicU32>,
    /// 最近一次从 8899 收到任何帧的时刻（now_us）。
    last_rx_us: Arc<AtomicI64>,
    /// 调试：置位后读循环不再刷新 last_rx_us，等同“控制通道收不到任何帧”，用于验证 heartbeat_timeout（默认 30 s）心跳超时判定。
    rx_stall: Arc<AtomicBool>,
    /// 调试“网络黑洞”截止时刻（now_us）：控制/音频/RTSP/计时器全部不收不发，TCP 不关。
    blackhole_until: Arc<AtomicI64>,
    timer_mute: Arc<AtomicI64>,
    ctl_mute: Arc<AtomicI64>,
}

impl ReceiverHandle {
    fn set_volume(&self, v: u8) -> Result<u8> {
        let (tx, rx) = sync_channel(1);
        {
            let mut p = self.pending_ack.lock().unwrap();
            *p = Some((0xffff, tx));
        }
        let seq = self.runtime.write(c::SET_VOLUME, encode_volume(v).to_vec())?;
        if let Some((s, _)) = self.pending_ack.lock().unwrap().as_mut() { *s = seq; }
        let f = rx.recv_timeout(Duration::from_secs(3)).map_err(|_| Error::Timeout(format!("SetVolume ack from {}", self.ip)))?;
        let got = crate::frame::decode_volume_ack(&f.payload)
            .ok_or_else(|| Error::Protocol(format!("bad SetVolume ack {:02x?}", f.payload)))?;
        self.stats.lock().unwrap().volume_now = Some(got);
        Ok(got)
    }

    /// 运行期 TIME_OFFSET（RTSP，CSeq 从 6 递增）。恢复播放或切歌时先对每个成员下发新的 `TIME_OFFSET`，不阻塞等待应答。
    fn send_time_offset(&self, offset: i64) -> Result<u32> {
        let cseq = self.rtsp_cseq.fetch_add(1, Ordering::SeqCst);
        let msg = self.rtsp.time_offset(cseq, offset);
        self.rtsp_writer.lock().unwrap().write_all(&msg)?;
        let mut s = self.stats.lock().unwrap();
        s.runtime_time_offsets_sent += 1;
        s.time_offset_us = Some(offset);
        Ok(cseq)
    }

    fn is_taken_over(&self) -> bool {
        self.external_takeover.load(Ordering::Relaxed)
    }

    fn is_healthy(&self, timeout: Duration) -> bool {
        self.alive.load(Ordering::Relaxed)
            && !self.external_takeover.load(Ordering::Relaxed)
            && self.stats.lock().unwrap().error.is_none()
            && now_us() - self.last_rx_us.load(Ordering::Relaxed) < timeout.as_micros() as i64
    }

    fn shutdown(&self, send_close: bool) {
        self.alive.store(false, Ordering::Relaxed);
        if send_close { let _ = self.runtime.close(); std::thread::sleep(Duration::from_millis(50)); }
        self.runtime.shutdown_socket();
        for s in &self.sockets { let _ = s.shutdown(Shutdown::Both); }
        self.timer_stop.store(true, Ordering::Relaxed);
    }
}

struct BarrierState {
    expected: usize,
    arrived: usize,
    fired: bool,
    value: Option<std::result::Result<i64, String>>,
}

/// 组共享 TIME_OFFSET：初始成员在 PLAY 处汇合；最后一个到达者预读起播 AU 并定值。
struct OffsetBarrier {
    state: Mutex<BarrierState>,
    cv: Condvar,
}

impl OffsetBarrier {
    fn new(n: usize) -> Self {
        Self {
            state: Mutex::new(BarrierState {
                expected: n,
                arrived: 0,
                fired: false,
                value: None,
            }),
            cv: Condvar::new(),
        }
    }
    fn try_fire(&self, media: &Mutex<MediaState>, delay: i64) {
        {
            let mut s = self.state.lock().unwrap();
            if s.fired || s.value.is_some() {
                return;
            }
            if s.expected == 0 {
                s.fired = true;
                s.value = Some(Err("no receivers left".to_string()));
                self.cv.notify_all();
                return;
            }
            if s.arrived < s.expected {
                return;
            }
            s.fired = true;
        }
        let v = {
            let mut m = media.lock().unwrap();
            // 可证伪降延迟：丢掉连接期间 AudioPlaybackCapture 灌入的积压，
            // 否则 TIME_OFFSET 会对着数秒前的内容，表现为「几秒」端到端延迟。
            let flushed = m.flush_all();
            if flushed > 0 {
                m.flushed_at_start = m.flushed_at_start.saturating_add(flushed as u64);
                log::info!(
                    "latency: flushed {flushed} connect-time AUs before runway (~{:.0}ms backlog dropped)",
                    flushed as f64 * latency::AU_DURATION_MS
                );
            }
            let mut ok = true;
            let target_runway = latency::startup_runway_aus_for_delay_us(delay);
            while m.runway.len() < target_runway {
                match m.source.next_au() { Some(au) => m.runway.push_back(au), None => { ok = false; break } }
            }
            if ok { Ok(now_us() + delay) } else { Err("source ended during prewarm".to_string()) }
        };
        let mut s = self.state.lock().unwrap();
        s.value = Some(v);
        self.cv.notify_all();
    }
    fn arrive(&self, media: &Mutex<MediaState>, delay: i64) -> Result<i64> {
        {
            let mut s = self.state.lock().unwrap();
            s.arrived += 1;
        }
        self.try_fire(media, delay);
        let mut g = self.state.lock().unwrap();
        let deadline = Instant::now() + Duration::from_secs(30);
        while g.value.is_none() {
            let left = deadline.saturating_duration_since(Instant::now());
            if left.is_zero() { return Err(Error::Timeout("TIME_OFFSET barrier".into())) }
            g = self.cv.wait_timeout(g, left).unwrap().0;
        }
        g.value.clone().unwrap().map_err(Error::Protocol)
    }
    fn abandon(&self, media: &Mutex<MediaState>, delay: i64) {
        {
            let mut s = self.state.lock().unwrap();
            s.expected = s.expected.saturating_sub(1);
            if s.expected == 0 && !s.fired && s.value.is_none() {
                s.fired = true;
                s.value = Some(Err("no receivers left".to_string()));
                self.cv.notify_all();
                return;
            }
        }
        self.try_fire(media, delay);
    }
    fn current(&self) -> Option<i64> {
        self.state.lock().unwrap().value.as_ref().and_then(|r| r.as_ref().ok().copied())
    }
}

struct MediaState {
    source: Box<dyn AuSource>,
    /// 起播预热 runway（冷启动期间按顺序消费，不参与稳态积压裁剪）。
    runway: VecDeque<CapturedAu>,
    /// 从流式通道非阻塞排空出的待发送缓冲，用于在不阻塞生产者的前提下检测并裁剪陈旧积压。
    buffered: VecDeque<CapturedAu>,
    /// TIME_OFFSET 屏障处冲刷掉的连接期积压 AU 数（诊断 / stats）。
    flushed_at_start: u64,
}

impl MediaState {
    fn new(source: Box<dyn AuSource>) -> Self {
        Self {
            source,
            runway: VecDeque::new(),
            buffered: VecDeque::new(),
            flushed_at_start: 0,
        }
    }

    /// 清空起播 runway、内部缓冲与底层音源积压，返回丢弃总帧数。
    fn flush_all(&mut self) -> usize {
        let dropped = self.runway.len() + self.buffered.len();
        self.runway.clear();
        self.buffered.clear();
        dropped + self.source.flush()
    }

    fn drain_ready_from_source(&mut self) {
        for _ in 0..MAX_DRAIN_PER_POLL {
            match self.source.try_next_au() {
                Some(au) => self.buffered.push_back(au),
                None => break,
            }
        }
    }

    /// 稳态读取下一帧 AU：
    /// - 优先消费冷启动 `runway`；
    /// - 之后从流式音源读取并在积压超过 `MAX_LIVE_BACKLOG_AUS` 或队首帧超过 `STALE_AU_MAX_AGE_US`
    ///   （且后续存在更新帧）时丢弃陈旧帧，防止停顿恢复或上游突发灌入把延迟永久顶高。
    /// 返回 `(PollAu, dropped_stale_aus)`。
    fn poll_next_au<F>(&mut self, timeout: Duration, now_fn: F) -> (PollAu, usize)
    where
        F: Fn() -> i64,
    {
        if let Some(au) = self.runway.pop_front() {
            return (PollAu::Au(au), 0);
        }
        self.drain_ready_from_source();
        if self.buffered.is_empty() {
            match self.source.poll_au(timeout) {
                PollAu::Au(au) => {
                    self.buffered.push_back(au);
                    self.drain_ready_from_source();
                }
                other => return (other, 0),
            }
        }
        let mut dropped = 0usize;
        if self.buffered.len() > MAX_LIVE_BACKLOG_AUS {
            let excess = self.buffered.len() - LIVE_BACKLOG_KEEP_AUS;
            self.buffered.drain(..excess);
            dropped += excess;
        }
        let now = now_fn();
        while self.buffered.len() > 1 {
            let stale = self
                .buffered
                .front()
                .map(|au| au.capture_us > 0 && now.saturating_sub(au.capture_us) > STALE_AU_MAX_AGE_US)
                .unwrap_or(false);
            if stale {
                self.buffered.pop_front();
                dropped += 1;
            } else {
                break;
            }
        }
        match self.buffered.pop_front() {
            Some(au) => (PollAu::Au(au), dropped),
            None => (PollAu::Pending, dropped),
        }
    }
}

/// 单帧打戳与节拍推进结果。
struct PacedStamp {
    ts: OutputTimestamp,
    pts_us: i64,
    correction_delta_us: i64,
    corrections: u64,
    sent: u64,
    next_due: Instant,
}

/// 媒体时钟：共享时间线 + 已发送 AU 数 + 发送节奏锚点。暂停/恢复或显著停顿修正时重新锚定。
struct MediaClock {
    timeline: SharedTimeline,
    sent: u64,
    started: Instant,
    /// 锚点时刻对应的 `due_after_us` 偏移（µs）；避免在刚开机系统上用 `Instant::checked_sub` 减大时长下溢。
    anchor_due_us: u64,
}

impl MediaClock {
    fn new(started: Instant) -> Self {
        Self {
            timeline: SharedTimeline::default(),
            sent: 0,
            started,
            anchor_due_us: 0,
        }
    }

    fn due_at(&self, sent: u64) -> Instant {
        self.started + Duration::from_micros(due_after_us(sent).saturating_sub(self.anchor_due_us))
    }

    /// 将节拍锚点重置到 `(sent, now_inst)`，使 `due_at(sent) == now_inst`、`due_at(sent + 1) == now_inst + AU_MS`。
    fn reanchor_pacer(&mut self, sent: u64, now_inst: Instant) {
        self.started = now_inst;
        self.anchor_due_us = due_after_us(sent);
    }

    /// 为当前 AU（`self.sent`）生成共享时间戳并计算下一帧发送截止时刻。
    ///
    /// 当 `SharedTimeline` 发生前向修正时，仅在单次修正量或当前节拍滞后量达到
    /// `PACER_REANCHOR_MIN_CORRECTION_US`（真实停顿）时才单向前移节拍锚点，
    /// 防止停顿恢复后不等待连续冲刷积压帧把 `encoder_pts_us` 与 `correction_us` 双倍叠加；
    /// 短时调度抖动（如 10–250ms）不重锚节拍器，允许发送线程平滑追赶排空队列。
    fn stamp_and_pace(&mut self, output_now_us: i64, now_inst: Instant) -> PacedStamp {
        let idx = self.sent;
        let (ts, correction_delta_us) = self.timeline.stamp_with_correction(idx, output_now_us);
        let pts_us = self.timeline.next_pts_us(idx);
        let next_sent = idx + 1;
        let pacer_lag_us = now_inst
            .saturating_duration_since(self.due_at(idx))
            .as_micros()
            .min(i64::MAX as u128) as i64;
        if correction_delta_us > 0
            && pacer_lag_us > 0
            && (correction_delta_us >= PACER_REANCHOR_MIN_CORRECTION_US
                || pacer_lag_us >= PACER_REANCHOR_MIN_CORRECTION_US)
        {
            self.reanchor_pacer(idx, now_inst);
        }
        self.sent = next_sent;
        let next_due = self.due_at(self.sent);
        PacedStamp {
            ts,
            pts_us,
            correction_delta_us,
            corrections: self.timeline.corrections,
            sent: self.sent,
            next_due,
        }
    }

    fn should_flush_backlog_after_correction(correction_delta_us: i64) -> bool {
        correction_delta_us >= STALL_FLUSH_CORRECTION_THRESHOLD_US
    }
}

/// 会话内部共享状态（媒体线程、监督线程、JNI 调用方共用）。
struct Inner {
    cfg: CastConfig,
    receivers: Mutex<Vec<ReceiverHandle>>,
    stop: AtomicBool,
    paused: AtomicBool,
    /// 暂停原因（`None` = 未暂停；`Some(User)` = 手动暂停；`Some(ExternalTakeover)` = 全员被接管自动暂停）。
    pause_reason: Mutex<Option<PauseReason>>,
    /// 是否处于由全员音箱外部接管触发的暂停态。
    external_takeover_paused: AtomicBool,
    /// 外部接管暂停代次（每次进入全员接管暂停态单调递增，供客户端防重入）。
    external_takeover_epoch: AtomicU64,
    /// 当前组 TIME_OFFSET（初值来自屏障；恢复播放或热更新延迟后更新）。
    /// 有符号微秒偏移，运行期重锚后合法可为 `0` 或负数，用 `Option<i64>` 显式区分是否已初始化。
    offset: Arc<Mutex<Option<i64>>>,
    /// 当前生效的播放缓冲延迟（µs），支持运行期热更新并随 TIME_OFFSET 重锚广播。
    playback_delay_us: AtomicI64,
    media: Arc<Mutex<MediaState>>,
    clock: Mutex<MediaClock>,
    aus_sent: AtomicU64,
    timeline_corrections: AtomicU64,
    /// 用户主动移除的音箱不重连。
    removed: Mutex<Vec<Ipv4Addr>>,
    control_lock: Mutex<()>,
    /// 正在握手连接中的接收端统计与单次尝试取消令牌（供 UI 展示连接转圈并隔离“取消后立即重勾”）。
    connecting: Mutex<Vec<(Ipv4Addr, Arc<Mutex<ReceiverStats>>, Arc<AtomicBool>)>>,
    /// 断线待重连成员的最后统计（重连计数延续）。
    pending: Mutex<Vec<(Ipv4Addr, ReceiverStats)>>,
    /// 因音箱侧显式接管（`seize` / `TEARDOWN`）已退出的成员统计（不自动重连）。
    taken_over: Mutex<Vec<(Ipv4Addr, ReceiverStats)>>,
    /// 用户主动恢复/重连时请求监督线程立即重连的成员 IP。
    reconnect_now: Mutex<Vec<Ipv4Addr>>,
    /// 运行期持久化的组级最新目标音量（供普通断线重连与晚加入复用，不回退到首次建连旧音量）。
    group_target_volume: Mutex<Option<u8>>,
    /// 运行期持久化的单音箱最新目标音量（优先级高于组级目标音量）。
    speaker_target_volumes: Mutex<std::collections::HashMap<Ipv4Addr, u8>>,
    /// 起播前冲刷掉的连接期积压 AU 数。
    feed_flushed_at_start: AtomicU64,
}

pub struct CastSession {
    inner: Arc<Inner>,
    media_thread: Mutex<Option<std::thread::JoinHandle<()>>>,
    supervisor: Mutex<Option<std::thread::JoinHandle<()>>>,
    started_at: Instant,
}

fn accept_timeout(l: &TcpListener, t: Duration, what: &str) -> Result<TcpStream> {
    accept_timeout_while(l, t, what, |_| {})
}

/// 在既有截止时间内等待反向 TCP；`on_wait` 仅用于观测（如排空 8899 ACK），**不得**延长超时。
fn accept_timeout_while<F>(l: &TcpListener, t: Duration, what: &str, mut on_wait: F) -> Result<TcpStream>
where
    F: FnMut(Duration),
{
    l.set_nonblocking(true)?;
    let deadline = Instant::now() + t;
    let started = Instant::now();
    loop {
        match l.accept() {
            Ok((s, _)) => { s.set_nonblocking(false)?; s.set_nodelay(true)?; return Ok(s) }
            Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                let left = deadline.saturating_duration_since(Instant::now());
                if left.is_zero() { return Err(Error::Timeout(format!("reverse {what} connection"))) }
                on_wait(started.elapsed());
                std::thread::sleep(Duration::from_millis(5).min(left));
            }
            Err(e) => return Err(e.into()),
        }
    }
}

/// Open 已发出但反向连接失败时必须尝试 CLOSE，避免音箱侧悬挂 WFD/会话。
/// v5 postcheck：L17A 正常停后 probe `state=0`；LX06 多次 Open 超时后仍 `state=2`（不等价于已入组，但是释放缺失的旁证）。
pub fn close_after_open_failure(ctl: &ControlSession, ip: Ipv4Addr) {
    match ctl.runtime_writer().close() {
        Ok(seq) => log::info!("[{ip}] CLOSE after Open/reverse failure seq={seq}"),
        Err(e) => log::warn!("[{ip}] CLOSE after Open/reverse failure: {e}"),
    }
}

/// 握手半途失败时的统一清理：发 CLOSE → 短暂等待落盘 → 强制 shutdown 8899 与已接受的反向 TCP → 停计时器。
fn cleanup_open_failure(
    ctl: ControlSession,
    ip: Ipv4Addr,
    sockets: &[&TcpStream],
    timer_stop: &AtomicBool,
    alive: Option<&AtomicBool>,
) {
    if let Some(a) = alive {
        a.store(false, Ordering::Relaxed);
    }
    close_after_open_failure(&ctl, ip);
    std::thread::sleep(Duration::from_millis(50));
    ctl.tcp_shutdown_only();
    for s in sockets {
        let _ = s.shutdown(Shutdown::Both);
    }
    timer_stop.store(true, Ordering::Relaxed);
}

/// 晚加入/扩组时选用的 `SetPlaySource.ref_function`。
///
/// 代码契约：组内已有 ≥1 存活成员时不得继续宣称 `single_room`（`stereo` 不变）。
///
/// **v5 真机已证伪「仅修 ref_function 即充分修复 LX06」**（independent-result / v5-test-evidence）：
/// 晚加入与双机同开均已 `ref=multi_room`，手机 `LISTEN` 持续，LX06 仍 10.02s
/// `timeout: reverse RTSP connection`。本函数保留，但不得再被叙述为 LX06 反向超时的充分修复。
pub fn resolve_ref_function_for_join(current: &str, receivers_already_in_group: usize) -> String {
    match current {
        "stereo" => "stereo".into(),
        _ if receivers_already_in_group >= 1 => "multi_room".into(),
        "" => "single_room".into(),
        other => other.to_string(),
    }
}

/// 只做引导 + 设音量 + CLOSE，不建立播放会话。返回 (原音量, ACK 音量)。
pub fn premute(ip: Ipv4Addr, id: &SourceIdentity, v: u8) -> Result<(Option<u8>, Option<u8>)> {
    premute_with(ip, id, v, AuthMode::Legacy)
}

pub fn premute_with(ip: Ipv4Addr, id: &SourceIdentity, v: u8, mode: AuthMode) -> Result<(Option<u8>, Option<u8>)> {
    log::info!("[{ip}] premute auth_requested={}", mode.as_str());
    let (ctl, route) = connect_bootstrapped(ip, id, mode)?;
    log::info!("[{ip}] premute auth_resolved={route}");
    let orig = ctl.status.volume;
    let ack = ctl.set_volume_then_close(v)?;
    Ok((orig, ack))
}

/// Safety 握手探测（认证互验）；与下方 `get_channel`/`probe` 不同路径。
pub fn safety_probe(ip: Ipv4Addr, version: &str) -> Result<crate::control::SafetyReport> {
    safety_probe_ex(ip, version, &[])
}

/// 同上，互验后再发 `post_auth` 里的只读空载荷命令（加密）并观察 6 s。
pub fn safety_probe_ex(ip: Ipv4Addr, version: &str, post_auth: &[u32]) -> Result<crate::control::SafetyReport> {
    let mut ctl = ControlSession::connect(ip)?;
    ctl.safety_handshake(version, post_auth)
}

/// 引导后 GET_CHANNEL，然后协议 **CLOSE**（`command_then_close`）。非无 CLOSE 只查询。
pub fn get_channel(ip: Ipv4Addr, id: &SourceIdentity) -> Result<Option<Vec<u8>>> {
    let mut ctl = ControlSession::connect(ip)?;
    ctl.bootstrap_legacy(id)?;
    Ok(ctl.command_then_close(c::GET_CHANNEL, vec![], c::GET_CHANNEL_ACK)?.map(|f| f.payload))
}

/// **会改音箱设置**（立体声对的左右声道）。官方只在用户在立体声组里指定声道时调用；本项目未在真机上执行过。
pub fn set_channel(ip: Ipv4Addr, id: &SourceIdentity, ch: u8) -> Result<Option<Vec<u8>>> {
    if ch > c::CHANNEL_FRONT_RIGHT { return Err(Error::Protocol(format!("bad channel {ch}"))) }
    let mut ctl = ControlSession::connect(ip)?;
    ctl.bootstrap_legacy(id)?;
    Ok(ctl.command_then_close(c::SET_CHANNEL, vec![ch], c::SET_CHANNEL_ACK)?.map(|f| f.payload))
}

/// 引导读取 mirror/state/volume 后发送协议 **CLOSE(0x0002)**，再结束连接。
/// **不是**无副作用只查询：无证据证明该 CLOSE 仅作用于本探测连接。
/// 状态调查请用 [`crate::inspect::inspect_legacy`]（禁止 CLOSE，仅 TCP shutdown）。
pub fn probe(ip: Ipv4Addr, id: &SourceIdentity) -> Result<ReceiverStats> {
    let mut ctl = ControlSession::connect(ip)?;
    ctl.bootstrap_legacy(id)?;
    let st = ReceiverStats {
        ip: ip.to_string(), phase: "probed".into(), volume_original: ctl.status.volume, volume_now: ctl.status.volume,
        mirror_mode: ctl.status.mirror_mode, state: ctl.status.state, ..Default::default()
    };
    let _ = ctl.runtime_writer().close();
    Ok(st)
}

/// 显式只查询入口（legacy 认证 + 仅 GET_*；结束 TCP shutdown，不发 CLOSE）。
pub fn inspect(ip: Ipv4Addr) -> Result<crate::inspect::InspectReport> {
    crate::inspect::inspect_legacy(ip)
}

/// 硬件音量分档容差（部分音箱如 15/25 档设备会将 0..100 百分比吸附到最接近的硬件档位，
/// 例如下发 18 实际回报 20）。仅适用于非静音（expected > 0）场景。
const PREMUTE_QUANTIZATION_TOLERANCE: u8 = 10;

/// 校验重连后 `GET_VOLUME` 回报的实际音量是否满足预调预期。
/// - `expected == 0`（强制静音场景）：严格要求 `actual == 0`，否则拒绝推流；
/// - `expected > 0`（普通目标音量）：允许硬件分档误差（`actual <= expected + 10`），
///   仅当实际音量显著高于预期（存在炸耳风险）时拒绝推流。
/// 返回 `Ok(true)` 表示精确一致，`Ok(false)` 表示在容差内存在分档偏差。
fn check_premute_volume(expected: u8, actual: u8) -> Result<bool> {
    if expected == 0 {
        if actual != 0 {
            return Err(Error::Protocol(format!(
                "receiver volume is {actual}, expected premuted {expected}; refusing to stream"
            )));
        }
        return Ok(true);
    }
    let max_allowed = expected.saturating_add(PREMUTE_QUANTIZATION_TOLERANCE);
    if actual > max_allowed {
        return Err(Error::Protocol(format!(
            "receiver volume is {actual}, expected premuted {expected} (max allowed {max_allowed}); refusing to stream"
        )));
    }
    Ok(actual == expected)
}

/// 标记单台接收端因音箱侧显式接管/主动退出（`notify seize` / RTSP `TEARDOWN`）而退出。
/// 立即置 `external_takeover = true`、`alive = false` 与 `phase = "taken_over"`，阻止继续推流与自动重连抢回。
fn mark_receiver_external_takeover(
    ip: Ipv4Addr,
    reason: String,
    alive: &AtomicBool,
    external_takeover: &AtomicBool,
    stats: &Mutex<ReceiverStats>,
) {
    let first = !external_takeover.swap(true, Ordering::SeqCst);
    alive.store(false, Ordering::SeqCst);
    let mut s = stats.lock().unwrap();
    s.external_takeover = true;
    s.takeover_reason.get_or_insert(reason.clone());
    s.phase = "taken_over".into();
    s.error = None;
    s.latency_e2e_est_ms = None;
    s.latency_schedule_ahead_ms = None;
    if first {
        log::info!("[{ip}] speaker explicit takeover detected ({reason}); stopping stream & auto-reconnect");
    }
}

/// 运行期 `GET_VOLUME` 回查节流/合并器：
/// - 同一时刻每台音箱最多保持 1 条在途 `GET_VOLUME`，防止小爱连调/硬件长按触发 91 次 `notify volume` 时风暴写盘；
/// - 若在途期间又收到新 `volume` / `sync-volume` 通知，标记 `dirty=true`，待本轮 `GET_VOLUME_ACK` 返回后立即补发 1 次，确保捕获最终稳态音量；
/// - 若音箱固件未应答 `GET_VOLUME_ACK`，超过 `VOLUME_POLL_IN_FLIGHT_TIMEOUT_US` 后自动解除阻塞，允许后续通知重新触发。
const VOLUME_POLL_IN_FLIGHT_TIMEOUT_US: i64 = 2_000_000;

#[derive(Debug, Default)]
struct VolumePollTracker {
    in_flight: bool,
    dirty: bool,
    last_sent_us: i64,
}

impl VolumePollTracker {
    fn request_poll(&mut self, now_us: i64) -> bool {
        if self.in_flight
            && now_us.saturating_sub(self.last_sent_us) < VOLUME_POLL_IN_FLIGHT_TIMEOUT_US
        {
            self.dirty = true;
            return false;
        }
        self.in_flight = true;
        self.dirty = false;
        self.last_sent_us = now_us;
        true
    }

    fn mark_direct_update(&mut self) {
        self.dirty = false;
    }

    fn on_ack(&mut self, now_us: i64) -> bool {
        if self.dirty {
            self.in_flight = true;
            self.dirty = false;
            self.last_sent_us = now_us;
            true
        } else {
            self.in_flight = false;
            false
        }
    }

    fn clear_in_flight(&mut self) {
        self.in_flight = false;
    }
}

/// 运行期控制 `NOTIFY` 处理结果：指示是否已直接更新 `volume_now` 或需触发一次 `GET_VOLUME` 回查。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum ControlNotifyAction {
    None,
    VolumeUpdated(u8),
    PollVolume,
}

/// 处理运行期 8899 `NOTIFY` 帧；
/// - 显式接管信号（如 `seize=2`）标记接管退出；单纯 `key-pause` / `key-resume` 不触发断连或接管；
/// - `volume` / `sync-volume` 通知：能直接解出 `0..=100` 标量时立即回写 `ReceiverStats.volume_now`，
///   无法直接解出（空载荷或未知格式）时记录紧凑十六进制并返回 `ControlNotifyAction::PollVolume` 触发 `GET_VOLUME` 回查。
fn handle_control_notify(
    ip: Ipv4Addr,
    payload: &[u8],
    alive: &AtomicBool,
    external_takeover: &AtomicBool,
    stats: &Mutex<ReceiverStats>,
) -> ControlNotifyAction {
    let decoded = decode_notify_detail(payload);
    let txt = decoded
        .as_ref()
        .map(|d| d.format_summary())
        .unwrap_or_else(|| format!("raw:{}", format_compact_hex(payload, 32)));
    log::info!("[{ip}] notify {txt}");
    stats
        .lock()
        .unwrap()
        .notifies
        .push(format!("{}ms {txt}", now_us() / 1000));
    let Some(decoded) = decoded else {
        return ControlNotifyAction::None;
    };
    if is_takeover_notify(&decoded.label, decoded.as_u8()) {
        mark_receiver_external_takeover(
            ip,
            format!("notify:{txt}"),
            alive,
            external_takeover,
            stats,
        );
        return ControlNotifyAction::None;
    }
    if is_volume_notify_label(&decoded.label) {
        if let Some(vol) = decoded.volume_value() {
            stats.lock().unwrap().volume_now = Some(vol);
            log::info!("[{ip}] notify {} updated volume_now={vol}", decoded.label);
            return ControlNotifyAction::VolumeUpdated(vol);
        }
        if let NotifyValue::Unknown { value_type, ref raw } = decoded.value {
            log::info!(
                "[{ip}] notify {} unknown payload type={value_type:#04x} hex={}; polling GET_VOLUME",
                decoded.label,
                format_compact_hex(raw, 32)
            );
        } else {
            log::info!(
                "[{ip}] notify {} has no scalar volume ({txt}); polling GET_VOLUME",
                decoded.label
            );
        }
        return ControlNotifyAction::PollVolume;
    }
    ControlNotifyAction::None
}

/// 处理运行期 `GET_VOLUME_ACK(0x000f)` 帧：回写 `ReceiverStats.volume_now` 并在未知载荷时打印紧凑十六进制。
fn handle_control_get_volume_ack(
    ip: Ipv4Addr,
    sequence: u16,
    payload: &[u8],
    stats: &Mutex<ReceiverStats>,
    volume_poll: &Mutex<VolumePollTracker>,
    now: i64,
) -> bool {
    match decode_volume_ack(payload) {
        Some(raw) => {
            let vol = raw.min(100);
            stats.lock().unwrap().volume_now = Some(vol);
            log::info!("[{ip}] GET_VOLUME_ACK seq={sequence} volume_now={vol}");
        }
        None => {
            log::warn!(
                "[{ip}] GET_VOLUME_ACK seq={sequence} unrecognized payload hex={}",
                format_compact_hex(payload, 32)
            );
        }
    }
    volume_poll.lock().unwrap().on_ack(now)
}

/// 处理 RTSP 运行期单条消息；返回 `false` 表示应退出 RTSP 读循环。
fn handle_rtsp_runtime_message(
    ip: Ipv4Addr,
    m: &crate::rtsp::RtspMessage,
    rtsp: &SourceRtsp,
    rtsp_writer: &Mutex<TcpStream>,
    blackhole_until: &AtomicI64,
    alive: &AtomicBool,
    external_takeover: &AtomicBool,
    stats: &Mutex<ReceiverStats>,
) -> bool {
    if m.is_response() {
        // 源端发起的运行期 TIME_OFFSET 的应答（CSeq ≥ 6）
        if m.cseq().unwrap_or(0) >= 6 {
            let okr = m.start_line.contains(" 200 ");
            log::info!("[{ip}] RTSP response CSeq {} {}", m.cseq().unwrap_or(0), m.start_line);
            let mut s = stats.lock().unwrap();
            if okr { s.runtime_time_offsets_acked += 1 }
            s.notifies.push(format!("{}ms rtsp-resp cseq={} ok={okr}", now_us() / 1000, m.cseq().unwrap_or(0)));
        }
        return true;
    }
    let method = m.method().to_string();
    if method == "VIDEO_LATENCY" {
        stats.lock().unwrap().video_latency_msgs += 1;
        return true;
    }
    let is_teardown = is_takeover_rtsp_method(&method);
    {
        let mut s = stats.lock().unwrap();
        s.rtsp_runtime_requests += 1;
        if is_teardown {
            s.notifies.push(format!("{}ms rtsp-teardown", now_us() / 1000));
        }
    }
    log::info!("[{ip}] RTSP runtime {method}");
    let cseq = m.cseq().unwrap_or(0);
    let resp = if method == "OPTIONS" { rtsp.options_response(cseq, true) } else { rtsp.generic_ok(cseq) };
    if now_us() >= blackhole_until.load(Ordering::Relaxed) {
        if rtsp_writer.lock().unwrap().write_all(&resp).is_err() && !is_teardown {
            return false;
        }
    }
    if is_teardown {
        mark_receiver_external_takeover(ip, "rtsp:teardown".into(), alive, external_takeover, stats);
        return false;
    }
    true
}

fn connect_receiver(
    ip: Ipv4Addr,
    cfg: &CastConfig,
    stats: Arc<Mutex<ReceiverStats>>,
    offset_provider: Box<dyn FnOnce() -> Result<i64> + Send>,
) -> Result<ReceiverHandle> {
    let phase = |p: &str| { log::info!("[{ip}] {p}"); stats.lock().unwrap().phase = p.to_string(); };
    let use_separate_premute = needs_separate_premute_session(cfg.premute);
    if use_separate_premute {
        let v = cfg.premute.unwrap();
        phase("premute: bootstrap + SetVolume");
        let (orig, ack) = premute_with(ip, &cfg.identity, v, cfg.auth)?;
        let mut s = stats.lock().unwrap();
        if s.volume_original.is_none() { s.volume_original = orig; }
        s.volume_premute_ack = ack;
        drop(s);
        log::info!("[{ip}] premute: original volume {orig:?}, ack {ack:?}");
        if ack != Some(v) {
            return Err(Error::Protocol(format!("premute not acknowledged (ack {ack:?}); refusing to stream")));
        }
        std::thread::sleep(Duration::from_millis(300));
    }
    phase(&format!("8899 connect + bootstrap auth_requested={}", cfg.auth.as_str()));
    let (mut ctl, route) = connect_bootstrapped(ip, &cfg.identity, cfg.auth)?;
    let native_ver = if route == "safety" {
        crate::control::SAFETY_NATIVE_VERSION
    } else {
        crate::control::NATIVE_VERSION_STRING.trim_end_matches('\0')
    };
    log::info!("[{ip}] auth_resolved={route} native_ver={native_ver} secure={}", ctl.secure);
    {
        let mut s = stats.lock().unwrap();
        s.auth = route.to_string();
        s.device_channel = ctl.status.device_info.as_deref().and_then(crate::frame::device_info_channel);
    }
    {
        let mut s = stats.lock().unwrap();
        if s.volume_original.is_none() { s.volume_original = ctl.status.volume; }
        s.volume_now = ctl.status.volume;
        s.mirror_mode = ctl.status.mirror_mode;
        s.state = ctl.status.state;
    }
    if use_separate_premute {
        if let (Some(v), Some(now)) = (cfg.premute, ctl.status.volume) {
            if !check_premute_volume(v, now)? {
                log::warn!(
                    "[{ip}] premute volume quantized: requested {v}, receiver reports {now} (within tolerance)"
                );
            }
        }
    }
    phase(&format!("preparePlayback + SetPlaySource ref={}", cfg.identity.ref_function));
    ctl.prepare_playback(&cfg.identity)?;
    {
        let mut s = stats.lock().unwrap();
        s.mirror_mode = ctl.status.mirror_mode;
        s.state = ctl.status.state;
    }
    // 与历史成功对照：成功 INITIAL 为 mirror=2/state=0；v7 LX06 失败为 mirror=1/state=2。
    // Open 前打点，避免再把采样阶段差当成「无法对照」。
    log::info!(
        "[{ip}] pre-Open mirror_mode={:?} state={:?} secure={} ref={}",
        ctl.status.mirror_mode,
        ctl.status.state,
        ctl.secure,
        cfg.identity.ref_function
    );
    let local = *ctl.local_addr()?.ip();

    let timer = TimerServer::bind(local)?;
    let timer_port = timer.port();
    let timer_stop = timer.stop_handle();
    let timer_count = timer.requests.clone();
    let timer_mute = timer.mute_until.clone();
    let blackhole_until = Arc::new(AtomicI64::new(0));
    std::thread::Builder::new().name(format!("timer-{ip}")).spawn(move || timer.run(vec![ip]))?;

    let listener = TcpListener::bind((local, 0))?;
    let port = listener.local_addr()?.port();
    phase(&format!(
        "Open wfd://{local}:{port}, timer udp {timer_port}, ref={}, listen={}",
        cfg.identity.ref_function,
        listener.local_addr()?
    ));
    ctl.send_open(local, port)?;
    // 恢复历史成功路径：Open 后立即 accept，不再 poll 8899。
    // v7 诊断 poll 在成功机型（L17A）上无害，但是相对 06:10/11:59 成功路径的唯一
    // Open→RTSP 窗口内协议差；根因未证，先去掉诊断读以免干扰 LX06。
    let rtsp_sock = match accept_timeout(&listener, Duration::from_secs(10), "RTSP") {
        Ok(s) => s,
        Err(e) => {
            cleanup_open_failure(ctl, ip, &[], &timer_stop, None);
            return Err(e);
        }
    };
    phase("RTSP connected back; handshake");
    let rtsp = Arc::new(SourceRtsp::new(local, timer_port));
    let rtsp_writer = Arc::new(Mutex::new(rtsp_sock.try_clone()?));
    let rtsp_cseq = Arc::new(AtomicU32::new(6));
    let media_writer = ctl.runtime_writer();
    let source_name = cfg.identity.source_name.clone();
    let (ready_tx, ready_rx) = std::sync::mpsc::channel::<Result<i64>>();
    let rtsp_stream = rtsp_sock.try_clone()?;
    rtsp_stream.set_read_timeout(Some(Duration::from_secs(40)))?;
    let st2 = stats.clone();
    let alive = Arc::new(AtomicBool::new(true));
    let external_takeover = Arc::new(AtomicBool::new(false));
    let alive2 = alive.clone();
    let et2 = external_takeover.clone();
    let bh2 = blackhole_until.clone();
    let (rtsp2, rw2) = (rtsp.clone(), rtsp_writer.clone());
    std::thread::Builder::new().name(format!("rtsp-{ip}")).spawn(move || {
        let mut br = BufReader::new(rtsp_stream);
        let r = rtsp2.handshake(&mut br, || {
            let json = format!(
                r#"{{"mArtist":"Android","mAlbum":"","mTitle":"System Audio","mDuration":2147483647,"id":"","mCoverUrl":"","status":0,"volume":0,"mArt":"","mSourceName":"{}","mDeviceState":2}}"#,
                source_name.replace('/', "\\/")
            );
            let _ = media_writer.write_with_seq(Frame::new(c::SET_MEDIA_INFO, 15, json.into_bytes()));
        }, offset_provider);
        let ok = r.is_ok();
        let _ = ready_tx.send(r);
        if !ok { return }
        let _ = br.get_ref().set_read_timeout(None);
        while alive2.load(Ordering::Relaxed) {
            let m = match read_message(&mut br) { Ok(m) => m, Err(e) => { log::info!("[{ip}] RTSP closed: {e}"); break } };
            if !handle_rtsp_runtime_message(ip, &m, &rtsp2, &rw2, &bh2, &alive2, &et2, &st2) {
                break;
            }
        }
    })?;

    let aux = match accept_timeout(&listener, Duration::from_secs(10), "auxiliary") {
        Ok(s) => s,
        Err(e) => { cleanup_open_failure(ctl, ip, &[&rtsp_sock], &timer_stop, Some(&alive)); return Err(e) }
    };
    let audio = match accept_timeout(&listener, Duration::from_secs(10), "audio") {
        Ok(s) => s,
        Err(e) => { cleanup_open_failure(ctl, ip, &[&rtsp_sock, &aux], &timer_stop, Some(&alive)); return Err(e) }
    };
    drop(listener);
    phase("3 reverse connections up; waiting PLAY/TIME_OFFSET");
    let offset = match ready_rx.recv_timeout(Duration::from_secs(45)).map_err(|_| Error::Timeout("RTSP PLAY".into())) {
        Ok(Ok(o)) => o,
        Ok(Err(e)) => { cleanup_open_failure(ctl, ip, &[&rtsp_sock, &aux, &audio], &timer_stop, Some(&alive)); return Err(e) }
        Err(e) => { cleanup_open_failure(ctl, ip, &[&rtsp_sock, &aux, &audio], &timer_stop, Some(&alive)); return Err(e) }
    };
    stats.lock().unwrap().time_offset_us = Some(offset);
    phase(&format!("PLAY ok, TIME_OFFSET={offset}"));

    // 运行期控制
    let runtime = ctl.runtime_writer();
    let pending_ack: Arc<Mutex<Option<(u16, SyncSender<Frame>)>>> = Arc::new(Mutex::new(None));
    let last_rx_us = Arc::new(AtomicI64::new(now_us()));
    let rx_stall = Arc::new(AtomicBool::new(false));
    let (pa, st3, rw, rw_poll, al, et3, lr, stall) = (
        pending_ack.clone(),
        stats.clone(),
        runtime.clone(),
        runtime.clone(),
        alive.clone(),
        external_takeover.clone(),
        last_rx_us.clone(),
        rx_stall.clone(),
    );
    let volume_poll = Arc::new(Mutex::new(VolumePollTracker::default()));
    let bh3 = blackhole_until.clone();
    let ctl_mute = runtime.mute_handle();
    let heartbeat_timeout = cfg.heartbeat_timeout;
    std::thread::Builder::new().name(format!("ctl-{ip}")).spawn(move || {
        let r = ctl.runtime_read_loop_until(rw, al.clone(), heartbeat_timeout, |f, status| {
            if !stall.load(Ordering::Relaxed) && now_us() >= bh3.load(Ordering::Relaxed) { lr.store(now_us(), Ordering::Relaxed); }
            if f.command == c::NOTIFY {
                {
                    let mut s = st3.lock().unwrap();
                    s.state = status.state.or(s.state);
                }
                match handle_control_notify(ip, &f.payload, &al, &et3, &st3) {
                    ControlNotifyAction::None => {}
                    ControlNotifyAction::VolumeUpdated(_) => {
                        volume_poll.lock().unwrap().mark_direct_update();
                    }
                    ControlNotifyAction::PollVolume => {
                        if al.load(Ordering::Relaxed)
                            && !et3.load(Ordering::Relaxed)
                            && volume_poll.lock().unwrap().request_poll(now_us())
                        {
                            if let Err(e) = rw_poll.get_volume() {
                                volume_poll.lock().unwrap().clear_in_flight();
                                log::warn!("[{ip}] GET_VOLUME poll failed: {e}");
                            }
                        }
                    }
                }
                return;
            }
            if f.command == c::GET_VOLUME_ACK {
                {
                    let mut s = st3.lock().unwrap();
                    s.state = status.state.or(s.state);
                }
                let need_followup = handle_control_get_volume_ack(
                    ip,
                    f.sequence,
                    &f.payload,
                    &st3,
                    &volume_poll,
                    now_us(),
                );
                if need_followup && al.load(Ordering::Relaxed) && !et3.load(Ordering::Relaxed) {
                    if let Err(e) = rw_poll.get_volume() {
                        volume_poll.lock().unwrap().clear_in_flight();
                        log::warn!("[{ip}] follow-up GET_VOLUME poll failed: {e}");
                    }
                }
                return;
            }
            let mut s = st3.lock().unwrap();
            s.state = status.state.or(s.state);
            match f.command {
                c::HEARTBEAT_ACK => s.heartbeat_acks += 1,
                c::PAUSE_ACK => { s.pauses_acked += 1; s.notifies.push(format!("{}ms pause-ack", now_us() / 1000)); }
                c::RESUME_ACK => { s.resumes_acked += 1; s.notifies.push(format!("{}ms resume-ack", now_us() / 1000)); }
                c::SET_VOLUME_ACK => {
                    if let Some((seq, tx)) = pa.lock().unwrap().take() {
                        if seq == f.sequence || seq == 0xffff { let _ = tx.try_send(f.clone()); }
                    }
                }
                c::GET_CHANNEL_ACK | c::SET_CHANNEL_ACK => {
                    let hex: String = f.payload.iter().map(|b| format!("{b:02x}")).collect();
                    log::info!("[{ip}] channel ack {:#06x}/{} payload {hex}", f.command, f.sequence);
                    s.channel_ack = Some(hex.clone());
                    s.notifies.push(format!("{}ms channel-ack {:#06x} {hex}", now_us() / 1000, f.command));
                }
                c::HEARTBEAT => {}
                other => log::info!("[{ip}] control {other:#06x}/{} len {}", f.sequence, f.payload.len()),
            }
        });
        if al.load(Ordering::Relaxed) && !et3.load(Ordering::Relaxed) {
            log::warn!("[{ip}] control loop ended: {r:?}");
            st3.lock().unwrap().error.get_or_insert_with(|| format!("control loop ended: {r:?}"));
        }
    })?;
    let hb = runtime.clone();
    let al = alive.clone();
    std::thread::Builder::new().name(format!("hb-{ip}")).spawn(move || {
        while al.load(Ordering::Relaxed) {
            for _ in 0..50 { if !al.load(Ordering::Relaxed) { return } std::thread::sleep(Duration::from_millis(100)); }
            if let Err(e) = hb.heartbeat() {
                if al.load(Ordering::Relaxed) {
                    log::warn!("[{ip}] heartbeat write failed: {e}");
                }
                break;
            }
        }
    })?;

    // 媒体写线程
    let (media_tx, media_rx) = sync_channel::<Arc<SharedAu>>(256);
    let mut audio_w = audio.try_clone()?;
    let st4 = stats.clone();
    let al = alive.clone();
    let et4 = external_takeover.clone();
    let bh4 = blackhole_until.clone();
    std::thread::Builder::new().name(format!("media-{ip}")).spawn(move || {
        let mut pk = Packetizer::new(PacketizerState::default());
        while let Ok(au) = media_rx.recv() {
            let frames = pk.packetize(&au.aac, &au.ts);
            if now_us() < bh4.load(Ordering::Relaxed) { st4.lock().unwrap().aus_blackholed += 1; continue }
            let mut n = 0;
            for f in &frames {
                if let Err(e) = audio_w.write_all(f) {
                    if al.load(Ordering::Relaxed) && !et4.load(Ordering::Relaxed) {
                        st4.lock().unwrap().error.get_or_insert_with(|| format!("audio write: {e}"));
                    }
                    return;
                }
                n += f.len();
            }
            let mut s = st4.lock().unwrap();
            s.aus_written += 1;
            s.bytes_written += n as u64;
            s.timer_requests = timer_count.load(Ordering::Relaxed);
            s.last_pts_us = Some(au.pts_us);
            s.last_capture_us = Some(au.capture_us);
        }
    })?;

    let h = ReceiverHandle {
        ip, stats: stats.clone(), runtime, pending_ack, media_tx,
        sockets: vec![rtsp_sock, aux, audio], timer_stop, alive, external_takeover,
        rtsp_writer, rtsp, rtsp_cseq, last_rx_us, rx_stall, blackhole_until, timer_mute, ctl_mute,
    };
    let target_vol_after_play = cfg
        .volume_after_play
        .or_else(|| cfg.premute.filter(|&v| v > 0));
    if let Some(v) = target_vol_after_play {
        match h.set_volume(v) {
            Ok(got) => { stats.lock().unwrap().volume_after_play_ack = Some(got); log::info!("[{ip}] volume_after_play {v} -> ack {got}"); }
            Err(e) => {
                // 静音保护：设不上就不推这台
                h.shutdown(true);
                return Err(Error::Protocol(format!("volume_after_play({v}) failed: {e}")));
            }
        }
    }
    phase("streaming");
    Ok(h)
}

impl Inner {
    fn current_offset(&self) -> Option<i64> {
        *self.offset.lock().unwrap()
    }

    fn set_offset(&self, offset: i64) {
        *self.offset.lock().unwrap() = Some(offset);
    }

    fn require_time_offset(&self) -> Result<i64> {
        self.current_offset()
            .ok_or_else(|| Error::Protocol("no TIME_OFFSET yet".into()))
    }

    fn make_offset_provider(&self) -> Box<dyn FnOnce() -> Result<i64> + Send> {
        let offset_arc = self.offset.clone();
        Box::new(move || {
            (*offset_arc.lock().unwrap())
                .ok_or_else(|| Error::Protocol("no TIME_OFFSET yet".into()))
        })
    }

    /// 若建连握手期间发生过运行期 `TIME_OFFSET` 重锚，则在入组前补发最新值。
    fn sync_receiver_offset_if_stale(&self, h: &ReceiverHandle) {
        let delivered = h.stats.lock().unwrap().time_offset_us;
        if let Some(latest) = self.current_offset() {
            if delivered != Some(latest) {
                let _ = h.send_time_offset(latest);
            }
        }
    }

    /// 持久化运行期通过 `set_volume` 下发的最新目标音量，供普通断线自动重连与晚加入复用。
    fn record_target_volume(&self, ip: Option<Ipv4Addr>, v: u8) {
        let clamped = v.min(100);
        match ip {
            None => {
                *self.group_target_volume.lock().unwrap() = Some(clamped);
                self.speaker_target_volumes.lock().unwrap().clear();
            }
            Some(addr) => {
                self.speaker_target_volumes.lock().unwrap().insert(addr, clamped);
            }
        }
    }

    /// 构造晚加入/自动重连使用的 `CastConfig`：
    /// - 组内已有成员时按既有契约升级 `ref_function`；
    /// - 优先采用该音箱（或组级）运行期最新调整的目标音量作为 `volume_after_play`，避免重连回退覆盖为首次建连旧音量。
    fn resolve_reconnect_config(&self, ip: Ipv4Addr, already_in_group: usize) -> CastConfig {
        let mut cfg = self.cfg.clone();
        cfg.identity.ref_function = resolve_ref_function_for_join(&cfg.identity.ref_function, already_in_group);
        let persisted_vol = self
            .speaker_target_volumes
            .lock()
            .unwrap()
            .get(&ip)
            .copied()
            .or_else(|| *self.group_target_volume.lock().unwrap());
        if let Some(v) = persisted_vol {
            cfg.volume_after_play = Some(v);
            if v > 0 && cfg.premute == Some(0) {
                cfg.premute = None;
            } else if cfg.premute.is_some() {
                cfg.premute = Some(v);
            }
        }
        cfg
    }

    /// 中途加入/重连：复用当前组 TIME_OFFSET，从实时 AU 开始。
    fn add_receiver(&self, ip: Ipv4Addr, prior: Option<ReceiverStats>) -> Result<ReceiverStats> {
        if self.stop.load(Ordering::Relaxed) {
            return Err(Error::Protocol("session stopped".into()));
        }
        if self.paused.load(Ordering::SeqCst) { return Err(Error::Protocol("group is paused; resume first".into())) }
        if let Some(existing) = self.receivers.lock().unwrap().iter().find(|r| r.ip == ip && r.alive.load(Ordering::Relaxed)) {
            return Ok(existing.stats.lock().unwrap().clone());
        }
        if let Some((_, inflight, _)) = self
            .connecting
            .lock()
            .unwrap()
            .iter()
            .find(|(i, _, cancel)| *i == ip && !cancel.load(Ordering::SeqCst))
            .cloned()
        {
            return Ok(inflight.lock().unwrap().clone());
        }
        self.require_time_offset()?;
        let already = self.receivers.lock().unwrap().iter().filter(|r| r.alive.load(Ordering::Relaxed)).count();
        let before = self.cfg.identity.ref_function.clone();
        let cfg = self.resolve_reconnect_config(ip, already);
        if cfg.identity.ref_function != before {
            log::info!("[{ip}] late-join ref_function {before} → {} (already_in_group={already})", cfg.identity.ref_function);
        }
        let is_initial_late_join = prior.is_none();
        let mut init = ReceiverStats {
            ip: ip.to_string(),
            phase: "connecting".into(),
            joined_late: true,
            ..Default::default()
        };
        if let Some(p) = prior { init.reconnects = p.reconnects + 1; init.volume_original = p.volume_original; }
        let stats = Arc::new(Mutex::new(init));
        let cancelled = Arc::new(AtomicBool::new(false));
        {
            let mut c = self.connecting.lock().unwrap();
            c.retain(|(i, _, cancel)| *i != ip || !cancel.load(Ordering::SeqCst));
            c.push((ip, stats.clone(), cancelled.clone()));
        }
        // offset 可能在连接期间因恢复播放或切换延迟而更新：provider 在 PLAY 时刻读取最新值
        let mut conn_res = connect_receiver(ip, &cfg, stats.clone(), self.make_offset_provider());
        if let Err(ref first_err) = conn_res {
            if is_initial_late_join
                && !self.stop.load(Ordering::Relaxed)
                && !self.paused.load(Ordering::SeqCst)
                && !cancelled.load(Ordering::SeqCst)
                && !self.removed.lock().unwrap().contains(&ip)
            {
                log::warn!("[{ip}] initial late-join failed ({first_err}); retrying once after cleanup");
                {
                    let mut st = stats.lock().unwrap();
                    let orig_vol = st.volume_original;
                    *st = ReceiverStats {
                        ip: ip.to_string(),
                        phase: "connecting".into(),
                        joined_late: true,
                        reconnects: 1,
                        volume_original: orig_vol,
                        ..Default::default()
                    };
                }
                std::thread::sleep(LATE_JOIN_RETRY_COOLDOWN);
                if !self.stop.load(Ordering::Relaxed)
                    && !cancelled.load(Ordering::SeqCst)
                    && !self.removed.lock().unwrap().contains(&ip)
                {
                    conn_res = connect_receiver(ip, &cfg, stats.clone(), self.make_offset_provider());
                }
            }
        }
        self.connecting.lock().unwrap().retain(|(_, st, _)| !Arc::ptr_eq(st, &stats));
        if self.stop.load(Ordering::Relaxed)
            || cancelled.load(Ordering::SeqCst)
            || self.removed.lock().unwrap().contains(&ip)
        {
            if let Ok(h) = conn_res {
                log::info!("[{ip}] receiver removed or session stopped during connect; shutting down");
                h.shutdown(true);
            }
            return Err(Error::Protocol("receiver removed during connect".into()));
        }
        let h = conn_res?;
        self.sync_receiver_offset_if_stale(&h);
        self.pending.lock().unwrap().retain(|(i, _)| *i != ip);
        self.taken_over.lock().unwrap().retain(|(i, _)| *i != ip);
        self.reconnect_now.lock().unwrap().retain(|i| *i != ip);
        let mut rs = self.receivers.lock().unwrap();
        rs.retain(|r| r.ip != ip);
        rs.push(h);
        let s = stats.lock().unwrap().clone();
        Ok(s)
    }
}

impl CastSession {
    /// 并行连接所有音箱，成功 ≥1 台即开始推流。
    pub fn start(ips: &[Ipv4Addr], source: Box<dyn AuSource>, cfg: CastConfig) -> Result<(Self, Vec<ReceiverStats>)> {
        if ips.is_empty() || ips.len() > MAX_RECEIVERS { return Err(Error::Protocol("bad receiver count".into())) }
        let media = Arc::new(Mutex::new(MediaState::new(source)));
        let barrier = Arc::new(OffsetBarrier::new(ips.len()));
        let mut joins = vec![];
        for &ip in ips {
            let (cfg2, media2, barrier2) = (cfg.clone(), media.clone(), barrier.clone());
            let stats = Arc::new(Mutex::new(ReceiverStats { ip: ip.to_string(), ..Default::default() }));
            joins.push((stats.clone(), std::thread::spawn(move || {
                let arrived = Arc::new(AtomicBool::new(false));
                let arrived2 = arrived.clone();
                let (m3, b3, d) = (media2.clone(), barrier2.clone(), cfg2.playback_delay_us);
                let provider: Box<dyn FnOnce() -> Result<i64> + Send> = Box::new(move || {
                    arrived2.store(true, Ordering::SeqCst);
                    b3.arrive(&m3, d)
                });
                let r = connect_receiver(ip, &cfg2, stats.clone(), provider);
                if let Err(e) = &r {
                    log::error!("[{ip}] failed: {e}");
                    stats.lock().unwrap().error = Some(e.to_string());
                    if !arrived.load(Ordering::SeqCst) { barrier2.abandon(&media2, cfg2.playback_delay_us) }
                }
                r
            })));
        }
        let mut receivers = vec![];
        let mut all_stats = vec![];
        for (stats, j) in joins {
            if let Ok(Ok(h)) = j.join() { receivers.push(h) }
            all_stats.push(stats.lock().unwrap().clone());
        }
        if receivers.is_empty() {
            for s in &all_stats {
                log::error!("connect failed receiver_stats {}", s.to_json());
            }
            let summary = connect_failure_summary(&all_stats);
            log::error!("connect failed summary: {summary}");
            return Err(Error::Protocol(format!("no receiver connected: {summary}")));
        }
        let flushed_at_start = media.lock().unwrap().flushed_at_start;
        let initial_pending: Vec<(Ipv4Addr, ReceiverStats)> = if cfg.auto_reconnect {
            all_stats
                .iter()
                .filter(|s| receivers.iter().all(|r| r.ip.to_string() != s.ip))
                .filter_map(|s| s.ip.parse::<Ipv4Addr>().ok().map(|ip| (ip, s.clone())))
                .collect()
        } else {
            vec![]
        };
        let initial_delay_us = clamp_playback_delay_us(cfg.playback_delay_us);
        let initial_target_vol = cfg.volume_after_play.or_else(|| cfg.premute.filter(|&v| v > 0));
        let inner = Arc::new(Inner {
            cfg,
            receivers: Mutex::new(receivers),
            stop: AtomicBool::new(false),
            paused: AtomicBool::new(false),
            pause_reason: Mutex::new(None),
            external_takeover_paused: AtomicBool::new(false),
            external_takeover_epoch: AtomicU64::new(0),
            offset: Arc::new(Mutex::new(barrier.current())),
            playback_delay_us: AtomicI64::new(initial_delay_us),
            media,
            clock: Mutex::new(MediaClock::new(Instant::now())),
            aus_sent: AtomicU64::new(0),
            timeline_corrections: AtomicU64::new(0),
            removed: Mutex::new(vec![]),
            control_lock: Mutex::new(()),
            connecting: Mutex::new(vec![]),
            pending: Mutex::new(initial_pending),
            taken_over: Mutex::new(vec![]),
            reconnect_now: Mutex::new(vec![]),
            group_target_volume: Mutex::new(initial_target_vol),
            speaker_target_volumes: Mutex::new(std::collections::HashMap::new()),
            feed_flushed_at_start: AtomicU64::new(flushed_at_start),
        });
        let i2 = inner.clone();
        let media_thread = std::thread::Builder::new().name("media-clock".into()).spawn(move || {
            i2.clock.lock().unwrap().reanchor_pacer(0, Instant::now());
            while !i2.stop.load(Ordering::Relaxed) {
                if i2.paused.load(Ordering::SeqCst) { std::thread::sleep(Duration::from_millis(5)); continue }
                let (poll, dropped_stale) = {
                    let mut m = i2.media.lock().unwrap();
                    m.poll_next_au(Duration::from_millis(50), now_us)
                };
                if dropped_stale > 0 {
                    log::warn!(
                        "latency: dropped {dropped_stale} stale queued AUs (~{:.0}ms backlog trimmed)",
                        dropped_stale as f64 * latency::AU_DURATION_MS
                    );
                }
                let CapturedAu { capture_us, aac } = match poll {
                    PollAu::Au(au) => au,
                    PollAu::Pending => continue,
                    PollAu::Ended => { log::info!("source ended"); break }
                };
                // 取 AU 期间可能被暂停（ChannelSource 阻塞）：暂停中取到的 AU 属于暂停前，丢弃
                if i2.paused.load(Ordering::SeqCst) { continue }
                let (due, correction_delta_us, corrections) = {
                    let mut ck = i2.clock.lock().unwrap();
                    let stamped = ck.stamp_and_pace(now_us(), Instant::now());
                    i2.timeline_corrections.store(stamped.corrections, Ordering::Relaxed);
                    let shared = Arc::new(SharedAu {
                        ts: stamped.ts,
                        pts_us: stamped.pts_us,
                        capture_us,
                        aac,
                    });
                    for r in i2.receivers.lock().unwrap().iter() {
                        if !r.alive.load(Ordering::Relaxed) { continue }
                        match r.media_tx.try_send(shared.clone()) {
                            Ok(()) => {}
                            Err(TrySendError::Full(_)) => {
                                log::warn!("[{}] media queue full, dropping receiver", r.ip);
                                r.stats.lock().unwrap().error.get_or_insert_with(|| "media queue full".into());
                                r.alive.store(false, Ordering::Relaxed);
                            }
                            Err(TrySendError::Disconnected(_)) => r.alive.store(false, Ordering::Relaxed),
                        }
                    }
                    i2.aus_sent.store(stamped.sent, Ordering::Relaxed);
                    (stamped.next_due, stamped.correction_delta_us, stamped.corrections)
                };
                if MediaClock::should_flush_backlog_after_correction(correction_delta_us) {
                    let flushed = i2.media.lock().unwrap().flush_all();
                    log::warn!(
                        "latency: timeline stalled by {}ms (corrections={corrections}); reanchored pacer and flushed {flushed} queued AUs",
                        correction_delta_us / 1000
                    );
                }
                let now = Instant::now();
                if due > now { std::thread::sleep(due - now) }
            }
        })?;
        let i3 = inner.clone();
        let supervisor = std::thread::Builder::new().name("supervisor".into()).spawn(move || supervise(i3))?;
        Ok((Self {
            inner,
            media_thread: Mutex::new(Some(media_thread)),
            supervisor: Mutex::new(Some(supervisor)),
            started_at: Instant::now(),
        }, all_stats))
    }

    pub fn add_receiver(&self, ip: Ipv4Addr) -> Result<ReceiverStats> {
        self.inner.removed.lock().unwrap().retain(|x| *x != ip);
        self.inner.taken_over.lock().unwrap().retain(|(x, _)| *x != ip);
        self.inner.reconnect_now.lock().unwrap().retain(|x| *x != ip);
        if self.inner.external_takeover_paused.load(Ordering::SeqCst) {
            let _g = self.inner.control_lock.lock().unwrap();
            if self.inner.external_takeover_paused.load(Ordering::SeqCst) {
                let _ = self.rebase_and_broadcast("add_after_takeover_pause");
                self.inner.external_takeover_paused.store(false, Ordering::SeqCst);
                *self.inner.pause_reason.lock().unwrap() = None;
                self.inner.paused.store(false, Ordering::SeqCst);
            }
        }
        match self.inner.add_receiver(ip, None) {
            Ok(s) => Ok(s),
            Err(e) => {
                let cancelled = e.to_string().contains("receiver removed during connect");
                if !cancelled
                    && self.inner.cfg.auto_reconnect
                    && !self.inner.stop.load(Ordering::Relaxed)
                    && !self.inner.paused.load(Ordering::SeqCst)
                    && !self.inner.removed.lock().unwrap().contains(&ip)
                {
                    let st = ReceiverStats {
                        ip: ip.to_string(),
                        phase: "reconnecting".into(),
                        joined_late: true,
                        error: Some(e.to_string()),
                        ..Default::default()
                    };
                    pending_insert(&self.inner, ip, st);
                }
                Err(e)
            }
        }
    }

    pub fn remove_receiver(&self, ip: Ipv4Addr) {
        {
            let mut rem = self.inner.removed.lock().unwrap();
            if !rem.contains(&ip) {
                rem.push(ip);
            }
        }
        {
            let mut c = self.inner.connecting.lock().unwrap();
            for (i, _, cancel) in c.iter() {
                if *i == ip {
                    cancel.store(true, Ordering::SeqCst);
                }
            }
            c.retain(|(i, _, _)| *i != ip);
        }
        self.inner.pending.lock().unwrap().retain(|(i, _)| *i != ip);
        self.inner.taken_over.lock().unwrap().retain(|(i, _)| *i != ip);
        self.inner.reconnect_now.lock().unwrap().retain(|i| *i != ip);
        self.inner.speaker_target_volumes.lock().unwrap().remove(&ip);
        let removed_handle = {
            let mut rs = self.inner.receivers.lock().unwrap();
            rs.iter().position(|r| r.ip == ip).map(|i| rs.remove(i))
        };
        if let Some(r) = removed_handle {
            r.shutdown(true);
        }
    }

    /// 调试用：不发 CLOSE、直接断开某台的全部连接，模拟网络掉线（用于验证自动重连）。
    pub fn debug_drop_connection(&self, ip: Ipv4Addr) -> bool {
        let rs = self.inner.receivers.lock().unwrap();
        match rs.iter().find(|r| r.ip == ip) {
            Some(r) => { for s in &r.sockets { let _ = s.shutdown(Shutdown::Both); } true }
            None => false,
        }
    }

    /// 调试用：让某台的“最近收帧时间”停止刷新，模拟控制通道静默；监督线程应在 heartbeat_timeout（默认 30 s）后判定掉线并重连。
    pub fn debug_stall_rx(&self, ip: Ipv4Addr) -> bool {
        let rs = self.inner.receivers.lock().unwrap();
        match rs.iter().find(|r| r.ip == ip) {
            Some(r) => { r.rx_stall.store(true, Ordering::Relaxed); true }
            None => false,
        }
    }

    /// 调试用“网络黑洞”：secs 秒内对该音箱的控制帧（含心跳/心跳 ACK）、音频、RTSP 应答、计时器应答全部静默丢弃，
    /// 收到的帧也不算“活着”；TCP 不发 FIN/RST。等同于音箱短暂不可达（丢包）。监督线程应按 heartbeat_timeout（默认 30 s）超时判定并重连。
    pub fn debug_blackhole(&self, ip: Ipv4Addr, secs: u64) -> bool {
        let rs = self.inner.receivers.lock().unwrap();
        match rs.iter().find(|r| r.ip == ip) {
            Some(r) => {
                let until = now_us() + secs as i64 * 1_000_000;
                for a in [&r.blackhole_until, &r.timer_mute, &r.ctl_mute] { a.store(until, Ordering::Relaxed); }
                r.stats.lock().unwrap().notifies.push(format!("{}ms blackhole {secs}s", now_us() / 1000));
                true
            }
            None => false,
        }
    }

    pub fn set_volume(&self, ip: Option<Ipv4Addr>, v: u8) -> Vec<(Ipv4Addr, Result<u8>)> {
        let clamped = v.min(100);
        self.inner.record_target_volume(ip, clamped);
        let rs = self.inner.receivers.lock().unwrap();
        rs.iter().filter(|r| ip.map_or(true, |x| x == r.ip) && r.alive.load(Ordering::Relaxed))
            .map(|r| (r.ip, r.set_volume(clamped))).collect()
    }

    /// 暂停：先停发媒体，再对每台发 8899 Pause(0x0004)。
    pub fn pause(&self) -> Vec<(Ipv4Addr, Result<u16>)> {
        let _g = self.inner.control_lock.lock().unwrap();
        self.inner.paused.store(true, Ordering::SeqCst);
        self.inner.external_takeover_paused.store(false, Ordering::SeqCst);
        *self.inner.pause_reason.lock().unwrap() = Some(PauseReason::User);
        let rs = self.inner.receivers.lock().unwrap();
        rs.iter().filter(|r| r.alive.load(Ordering::Relaxed)).map(|r| (r.ip, r.runtime.pause())).collect()
    }

    /// 恢复：`newOffset = serverNow - sendPos + playDelay`，先对**全部成员**下发同一个运行期 `TIME_OFFSET`，
    /// 再发 `Resume`（8899 连发两次），最后重新锚定时间线并恢复发送。PTS 保持连续。
    /// 若此前因音箱被外部接管退出，恢复时自动重新排队重连未被移除的已接管音箱，防止会话卡死。
    pub fn resume(&self) -> Result<i64> {
        let _g = self.inner.control_lock.lock().unwrap();
        if !self.inner.paused.load(Ordering::SeqCst) { return self.inner.require_time_offset() }
        let new_offset = self.rebase_and_broadcast("resume");
        {
            let rs = self.inner.receivers.lock().unwrap();
            for r in rs.iter().filter(|r| r.alive.load(Ordering::Relaxed)) {
                if let Err(e) = r.runtime.resume() { log::warn!("[{}] resume failed: {e}", r.ip) }
            }
        }
        self.inner.external_takeover_paused.store(false, Ordering::SeqCst);
        *self.inner.pause_reason.lock().unwrap() = None;
        self.inner.paused.store(false, Ordering::SeqCst);
        let removed_snapshot = self.inner.removed.lock().unwrap().clone();
        let to_reconnect: Vec<(Ipv4Addr, ReceiverStats)> = {
            let mut taken = self.inner.taken_over.lock().unwrap();
            std::mem::take(&mut *taken)
                .into_iter()
                .filter(|(ip, _)| !removed_snapshot.contains(ip))
                .collect()
        };
        if !to_reconnect.is_empty() {
            let mut rn = self.inner.reconnect_now.lock().unwrap();
            for (ip, mut st) in to_reconnect {
                st.external_takeover = false;
                st.takeover_reason = None;
                st.error = None;
                st.phase = "reconnecting".into();
                pending_insert(&self.inner, ip, st);
                if !rn.contains(&ip) {
                    rn.push(ip);
                }
            }
        }
        Ok(new_offset)
    }

    /// 切歌/换音源：不暂停，丢掉旧音源已缓冲的数据，
    /// 时间线在下一个 AU 处重新锚定，并向所有成员重发 RTSP `TIME_OFFSET`。音箱侧无 Pause/Resume。
    pub fn switch_source(&self) -> Result<i64> {
        let _g = self.inner.control_lock.lock().unwrap();
        if self.inner.paused.load(Ordering::SeqCst) {
            // 暂停中切歌：只清缓冲，恢复时自然重锚
            self.inner.media.lock().unwrap().flush_all();
            return self.inner.require_time_offset();
        }
        Ok(self.rebase_and_broadcast("switch_source"))
    }

    /// 运行期热更新播放缓冲延迟（µs）：无需断开重连，清缓冲并向全部存活成员重锚广播 RTSP `TIME_OFFSET`。
    /// 暂停态下仅更新延迟并清空缓冲，恢复播放时自动按新值重锚。
    pub fn set_playback_delay_us(&self, delay_us: i64) -> Result<(i64, i64)> {
        let clamped = clamp_playback_delay_us(delay_us);
        let _g = self.inner.control_lock.lock().unwrap();
        self.inner.playback_delay_us.store(clamped, Ordering::SeqCst);
        if self.inner.paused.load(Ordering::SeqCst) {
            self.inner.media.lock().unwrap().flush_all();
            return Ok((clamped, self.inner.require_time_offset()?));
        }
        let new_offset = self.rebase_and_broadcast("set_delay");
        Ok((clamped, new_offset))
    }

    /// 清缓冲 → newOffset = now − sendPos + playDelay → 时间线重锚、发送节奏重置 → 对所有存活成员发 RTSP TIME_OFFSET。
    fn rebase_and_broadcast(&self, why: &str) -> i64 {
        {
            self.inner.media.lock().unwrap().flush_all();
        }
        let mut ck = self.inner.clock.lock().unwrap();
        let now = now_us();
        let send_pos = ck.timeline.next_pts_us(ck.sent);
        let delay_us = self.inner.playback_delay_us.load(Ordering::SeqCst);
        let new_offset = now - send_pos + delay_us;
        let idx = ck.sent;
        ck.timeline.reanchor(idx, now);
        // 发送节奏：下一个 AU 立即发，之后按 21.333 ms
        ck.reanchor_pacer(idx, Instant::now());
        self.inner.set_offset(new_offset);
        let rs = self.inner.receivers.lock().unwrap();
        for r in rs.iter().filter(|r| r.alive.load(Ordering::Relaxed)) {
            match r.send_time_offset(new_offset) {
                Ok(cseq) => log::info!("[{}] {why}: runtime TIME_OFFSET CSeq {cseq} = {new_offset} (sendPos {send_pos})", r.ip),
                Err(e) => log::warn!("[{}] {why}: runtime TIME_OFFSET failed: {e}", r.ip),
            }
        }
        drop(rs);
        drop(ck);
        new_offset
    }

    /// 只读：对运行中的每台发 GetChannel(0x18)，最多等 2 s 收 0x19。返回 (ip, ACK 载荷十六进制)。
    pub fn query_channel(&self) -> Vec<(Ipv4Addr, Option<String>)> {
        let targets: Vec<(Ipv4Addr, Arc<Mutex<ReceiverStats>>)> = {
            let rs = self.inner.receivers.lock().unwrap();
            rs.iter().filter(|r| r.alive.load(Ordering::Relaxed)).map(|r| {
                r.stats.lock().unwrap().channel_ack = None;
                let _ = r.runtime.write(c::GET_CHANNEL, vec![]);
                (r.ip, r.stats.clone())
            }).collect()
        };
        let deadline = Instant::now() + Duration::from_secs(2);
        while Instant::now() < deadline && targets.iter().any(|(_, s)| s.lock().unwrap().channel_ack.is_none()) {
            std::thread::sleep(Duration::from_millis(20));
        }
        targets.into_iter().map(|(ip, s)| (ip, s.lock().unwrap().channel_ack.clone())).collect()
    }

    pub fn is_paused(&self) -> bool { self.inner.paused.load(Ordering::SeqCst) }

    pub fn is_paused_by_external_takeover(&self) -> bool {
        self.inner.paused.load(Ordering::SeqCst)
            && self.inner.external_takeover_paused.load(Ordering::SeqCst)
    }

    pub fn is_receiver_taken_over(&self, ip: Ipv4Addr) -> bool {
        self.inner.taken_over.lock().unwrap().iter().any(|(i, _)| *i == ip)
            || self.inner.receivers.lock().unwrap().iter().any(|r| r.ip == ip && r.is_taken_over())
    }

    /// 返回当前存活接收端的实时音量快照（来自 `ReceiverStats.volume_now`），供高音量安全裁决与重连同步。
    pub fn live_receiver_volumes(&self) -> std::collections::HashMap<Ipv4Addr, u8> {
        self.inner
            .receivers
            .lock()
            .unwrap()
            .iter()
            .filter(|r| r.alive.load(Ordering::Relaxed) && !r.is_taken_over())
            .filter_map(|r| r.stats.lock().unwrap().volume_now.map(|v| (r.ip, v.min(100))))
            .collect()
    }

    pub fn stats(&self) -> Vec<ReceiverStats> {
        let off = self.inner.current_offset();
        let now = now_us();
        let auto_reconnect = self.inner.cfg.auto_reconnect;
        let stopped = self.inner.stop.load(Ordering::Relaxed);
        let paused = self.inner.paused.load(Ordering::SeqCst);
        let active: Vec<ReceiverStats> = self.inner.receivers.lock().unwrap().iter().map(|r| {
            let mut s = r.stats.lock().unwrap().clone();
            let alive = r.alive.load(Ordering::Relaxed);
            let taken_over = r.is_taken_over();
            normalize_active_receiver_stats(
                &mut s,
                alive,
                taken_over,
                off,
                now,
                auto_reconnect,
                stopped,
                paused,
            );
            s
        }).collect();
        let connecting: Vec<ReceiverStats> = self
            .inner
            .connecting
            .lock()
            .unwrap()
            .iter()
            .filter(|(_, _, cancel)| !cancel.load(Ordering::SeqCst))
            .map(|(_, st, _)| st.lock().unwrap().clone())
            .collect();
        let pending = self.inner.pending.lock().unwrap().clone();
        let taken_over = self.inner.taken_over.lock().unwrap().clone();
        let with_connecting = merge_active_and_connecting_stats(active, &connecting);
        let with_pending = merge_active_and_pending_stats(with_connecting, &pending);
        merge_active_and_taken_over_stats(with_pending, &taken_over)
    }

    pub fn stats_json(&self) -> String {
        self.stats_json_with_overlay(&[], &[])
    }

    /// 输出统计 JSON，并在跨端协调层叠加尚未进入会话的 `extra_connecting` 及需剔除的 `exclude` IP。
    pub fn stats_json_with_overlay(&self, extra_connecting: &[Ipv4Addr], exclude: &[Ipv4Addr]) -> String {
        let mut rs = self.stats();
        if !exclude.is_empty() {
            rs.retain(|s| {
                s.ip.parse::<Ipv4Addr>()
                    .map(|ip| !exclude.contains(&ip))
                    .unwrap_or(true)
            });
        }
        if !extra_connecting.is_empty() {
            let mut seen: std::collections::HashSet<String> = rs.iter().map(|s| s.ip.clone()).collect();
            for ip in extra_connecting {
                if exclude.contains(ip) {
                    continue;
                }
                let ip_str = ip.to_string();
                if seen.insert(ip_str.clone()) {
                    rs.push(ReceiverStats {
                        ip: ip_str,
                        phase: "connecting".into(),
                        ..Default::default()
                    });
                }
            }
        }
        let rs_json: Vec<String> = rs.iter().map(|s| s.to_json()).collect();
        // 顶层 time_offset_us 保持非空整型 JSON 契约（兼容 Apple EngineStats.timeOffsetUs: Int64）；
        // 运行中始终为已初始化的有符号 i64（含 0 与负值），仅极罕见未初始化态回落为 0。
        let off = self.inner.current_offset().unwrap_or(0);
        let delay_us = self.inner.playback_delay_us.load(Ordering::SeqCst);
        let flushed = self.inner.feed_flushed_at_start.load(Ordering::Relaxed);
        // 总体端到端：各接收端估计的最大值（组共享时间线，通常接近；缺测时 null）
        let e2e_overall = rs.iter().filter_map(|s| s.latency_e2e_est_ms).max();
        let ahead_overall = rs.iter().filter_map(|s| s.latency_schedule_ahead_ms).max();
        let e2e_js = e2e_overall.map(|v| v.to_string()).unwrap_or_else(|| "null".into());
        let ahead_js = ahead_overall.map(|v| v.to_string()).unwrap_or_else(|| "null".into());
        let pause_reason_js = self
            .inner
            .pause_reason
            .lock()
            .unwrap()
            .map(|r| json_str(r.as_str()))
            .unwrap_or_else(|| "null".into());
        let ext_takeover_paused = self.is_paused_by_external_takeover();
        let ext_takeover_epoch = self.inner.external_takeover_epoch.load(Ordering::SeqCst);
        format!(
            "{{\"uptime_ms\":{},\"aus_sent\":{},\"timeline_corrections\":{},\"time_offset_us\":{},\"playback_delay_us\":{},\"paused\":{},\"pause_reason\":{},\"external_takeover_paused\":{},\"external_takeover_epoch\":{},\
\"latency\":{{\"kind\":\"estimate\",\"definition\":{},\"playback_delay_ms\":{},\"startup_runway_ms\":{},\
\"feed_flushed_aus_at_start\":{},\"feed_flushed_est_ms\":{},\"e2e_est_ms\":{},\"schedule_ahead_ms\":{},\
\"segments\":[\"capture_stamp\",\"encode_to_au\",\"sender_schedule\",\"playback_delay\",\"startup_runway_age\"],\
\"unknown_segments\":[\"speaker_playout_buffer\",\"network_one_way\"]}},\"receivers\":[{}]}}",
            self.started_at.elapsed().as_millis(), self.inner.aus_sent.load(Ordering::Relaxed),
            self.inner.timeline_corrections.load(Ordering::Relaxed), off, delay_us,
            self.is_paused(),
            pause_reason_js,
            ext_takeover_paused,
            ext_takeover_epoch,
            json_str(LATENCY_DEFINITION),
            delay_us / 1000,
            latency::startup_runway_ms(latency::startup_runway_aus_for_delay_us(delay_us)),
            flushed,
            (flushed as f64 * latency::AU_DURATION_MS).round() as i64,
            e2e_js,
            ahead_js,
            rs_json.join(",")
        )
    }

    pub fn is_running(&self) -> bool {
        !self.inner.stop.load(Ordering::Relaxed) && self.media_thread.lock().unwrap().as_ref().map_or(false, |t| !t.is_finished())
    }

    pub fn stop(&self) {
        self.inner.stop.store(true, Ordering::Relaxed);
        if let Some(t) = self.media_thread.lock().unwrap().take() { let _ = t.join(); }
        if let Some(t) = self.supervisor.lock().unwrap().take() { let _ = t.join(); }
        for r in self.inner.receivers.lock().unwrap().iter() { r.shutdown(true); }
    }
}

#[derive(Default)]
struct SuperviseState {
    backoff: std::collections::HashMap<Ipv4Addr, (Instant, u32)>,
    manual_reconnect_ips: std::collections::HashSet<Ipv4Addr>,
}

impl SuperviseState {
    /// 执行一轮监督检查：
    /// 1. 收到显式接管信号（`notify seize` / RTSP `TEARDOWN`）的接收端立即安静断开并转入 `taken_over`，绝不自动重连抢回；
    /// 2. 普通心跳超时或非接管异常断连保留原有 2s 退避重连与 `MAX_RECONNECT_ATTEMPTS`（3 次）熔断行为；
    /// 3. 当会话内无任何存活、连接中或待重连成员且存在 `taken_over` 成员时，自动将整个会话转入外部接管暂停态；
    /// 4. 用户主动 `resume()` 后通过 `reconnect_now` 立即触发原被接管音箱重连。
    fn step<F>(&mut self, inner: &Inner, now: Instant, mut reconnect_fn: F)
    where
        F: FnMut(Ipv4Addr, Option<ReceiverStats>) -> Result<ReceiverStats>,
    {
        let mut dead: Vec<(Ipv4Addr, ReceiverStats)> = vec![];
        let mut taken_over_exits: Vec<(Ipv4Addr, ReceiverStats)> = vec![];
        {
            let mut rs = inner.receivers.lock().unwrap();
            let mut i = 0;
            while i < rs.len() {
                if rs[i].is_taken_over() {
                    let r = rs.remove(i);
                    let mut st = r.stats.lock().unwrap().clone();
                    st.external_takeover = true;
                    st.phase = "taken_over".into();
                    st.error = None;
                    st.latency_e2e_est_ms = None;
                    st.latency_schedule_ahead_ms = None;
                    log::info!(
                        "[{}] exited by external takeover (reason={:?}); disconnecting without auto-reconnect",
                        r.ip,
                        st.takeover_reason
                    );
                    r.shutdown(false);
                    taken_over_exits.push((r.ip, st));
                } else if !rs[i].is_healthy(inner.cfg.heartbeat_timeout) {
                    let r = rs.remove(i);
                    let st = r.stats.lock().unwrap().clone();
                    log::warn!("[{}] unhealthy (error={:?}); disconnecting", r.ip, st.error);
                    r.shutdown(true);
                    dead.push((r.ip, st));
                } else {
                    i += 1;
                }
            }
        }
        for (ip, st) in taken_over_exits {
            self.backoff.remove(&ip);
            self.manual_reconnect_ips.remove(&ip);
            inner.pending.lock().unwrap().retain(|(i, _)| *i != ip);
            inner.reconnect_now.lock().unwrap().retain(|i| *i != ip);
            taken_over_insert(inner, ip, st);
        }
        for (ip, st) in dead {
            if let Some(vol) = st.volume_now {
                inner.speaker_target_volumes.lock().unwrap().insert(ip, vol.min(100));
            }
            self.backoff.entry(ip).or_insert((now + Duration::from_secs(2), 0));
            pending_insert(inner, ip, st);
        }

        // 若所有接收端均已退出（无存活、无连接中、无重连中）且存在被外部接管退出的成员，转入外部接管暂停态
        {
            let _g = inner.control_lock.lock().unwrap();
            let has_live = !inner.receivers.lock().unwrap().is_empty();
            let has_connecting = inner
                .connecting
                .lock()
                .unwrap()
                .iter()
                .any(|(_, _, cancel)| !cancel.load(Ordering::SeqCst));
            let has_reconnecting = inner
                .pending
                .lock()
                .unwrap()
                .iter()
                .any(|(_, st)| !st.phase.eq_ignore_ascii_case("failed"));
            let has_taken_over = !inner.taken_over.lock().unwrap().is_empty();
            if !has_live
                && !has_connecting
                && !has_reconnecting
                && has_taken_over
                && !inner.external_takeover_paused.load(Ordering::SeqCst)
            {
                inner.paused.store(true, Ordering::SeqCst);
                inner.external_takeover_paused.store(true, Ordering::SeqCst);
                *inner.pause_reason.lock().unwrap() = Some(PauseReason::ExternalTakeover);
                let epoch = inner.external_takeover_epoch.fetch_add(1, Ordering::SeqCst) + 1;
                let flushed = inner.media.lock().unwrap().flush_all();
                log::info!(
                    "all receivers exited via external takeover; session transitioned to paused (epoch={epoch}, flushed_aus={flushed})"
                );
            }
        }

        {
            let urgent: Vec<Ipv4Addr> = std::mem::take(&mut *inner.reconnect_now.lock().unwrap());
            for ip in urgent {
                if !inner.removed.lock().unwrap().contains(&ip) {
                    self.backoff.insert(ip, (now, 0));
                    self.manual_reconnect_ips.insert(ip);
                }
            }
        }
        {
            let p = inner.pending.lock().unwrap();
            for (ip, st) in p.iter() {
                if !st.phase.eq_ignore_ascii_case("failed") {
                    self.backoff.entry(*ip).or_insert((now + Duration::from_secs(2), 0));
                }
            }
        }
        if inner.paused.load(Ordering::SeqCst) {
            return;
        }
        let due: Vec<Ipv4Addr> = self
            .backoff
            .iter()
            .filter(|(ip, (t, _))| {
                *t <= now && (inner.cfg.auto_reconnect || self.manual_reconnect_ips.contains(ip))
            })
            .map(|(ip, _)| *ip)
            .collect();
        for ip in due {
            if inner.removed.lock().unwrap().contains(&ip)
                || inner.taken_over.lock().unwrap().iter().any(|(i, _)| *i == ip)
            {
                self.backoff.remove(&ip);
                self.manual_reconnect_ips.remove(&ip);
                continue;
            }
            let prior = inner
                .pending
                .lock()
                .unwrap()
                .iter()
                .find(|(i, _)| *i == ip)
                .map(|(_, s)| s.clone());
            log::info!("[{ip}] reconnecting");
            match reconnect_fn(ip, prior.clone()) {
                Ok(s) => {
                    log::info!("[{ip}] reconnected: {}", s.to_json());
                    self.backoff.remove(&ip);
                    self.manual_reconnect_ips.remove(&ip);
                    inner.pending.lock().unwrap().retain(|(i, _)| *i != ip);
                }
                Err(e) => {
                    let (_, n) = self.backoff[&ip];
                    let next_attempts = n + 1;
                    let mut next_pending = prior.unwrap_or_else(|| ReceiverStats {
                        ip: ip.to_string(),
                        ..Default::default()
                    });
                    next_pending.reconnects += 1;
                    next_pending.error = Some(e.to_string());
                    if should_attempt_reconnect(next_attempts, MAX_RECONNECT_ATTEMPTS) {
                        next_pending.phase = "reconnecting".into();
                        pending_insert(inner, ip, next_pending);
                        let wait = Duration::from_secs((2u64 << n.min(4)).min(30));
                        log::warn!(
                            "[{ip}] reconnect failed ({next_attempts}/{MAX_RECONNECT_ATTEMPTS}): {e}; retry in {wait:?}"
                        );
                        self.backoff.insert(ip, (now + wait, next_attempts));
                    } else {
                        next_pending.phase = "failed".into();
                        pending_insert(inner, ip, next_pending);
                        self.backoff.remove(&ip);
                        self.manual_reconnect_ips.remove(&ip);
                        log::error!(
                            "[{ip}] reconnect circuit-breaker tripped after {next_attempts} failures: {e}"
                        );
                    }
                }
            }
        }
    }
}

/// 监督线程：定期检查成员健康与外部接管信号；
/// - 收到 `notify seize` / RTSP `TEARDOWN` 时立刻清理并不再自动重连，全员退出时转入外部接管暂停态；
/// - 超过 `heartbeat_timeout`（默认 30 s）没收到控制帧或普通连接出错 → 尽力发送 CLOSE 并退避重连，
///   连续失败达到 `MAX_RECONNECT_ATTEMPTS` 后自动熔断，防止反复拍打音箱导致其离线。
fn supervise(inner: Arc<Inner>) {
    let mut state = SuperviseState::default();
    while !inner.stop.load(Ordering::Relaxed) {
        for _ in 0..10 {
            if inner.stop.load(Ordering::Relaxed) {
                return;
            }
            let urgent = !inner.reconnect_now.lock().unwrap().is_empty()
                || inner
                    .receivers
                    .lock()
                    .unwrap()
                    .iter()
                    .any(|r| r.is_taken_over());
            if urgent {
                break;
            }
            std::thread::sleep(Duration::from_millis(100));
        }
        if inner.stop.load(Ordering::Relaxed) {
            return;
        }
        state.step(&inner, Instant::now(), |ip, prior| inner.add_receiver(ip, prior));
    }
}

fn pending_insert(inner: &Inner, ip: Ipv4Addr, st: ReceiverStats) {
    let mut p = inner.pending.lock().unwrap();
    p.retain(|(i, _)| *i != ip);
    p.push((ip, st));
}

fn taken_over_insert(inner: &Inner, ip: Ipv4Addr, st: ReceiverStats) {
    let mut t = inner.taken_over.lock().unwrap();
    t.retain(|(i, _)| *i != ip);
    t.push((ip, st));
}

/// 对 `CastSession::stats()` 中的活跃接收端快照做归一化：
/// - 若已标记外部接管（`external_takeover == true`），保留 `phase = "taken_over"`、`error = None` 且清空延迟估算，
///   避免在 `supervise` 接管前的瞬态窗口误显示 `"reconnecting"`；
/// - 若 `!alive` 且无错误详情，补齐 `"not alive"`；
/// - 当成员已不健康（`!alive` 或 `error.is_some()`），且会话处于自动重连生效态
///   （`auto_reconnect && !stopped && !paused`）且成员尚未熔断（`phase != "failed"`）时，
///   在 `supervise` 线程接管前的瞬态窗口即归一化为 `phase = "reconnecting"` 并清空陈旧延迟估算，
///   避免跨端 UI 短暂闪现 `ui_state = "error"`（「连接异常」）；
/// - 其余情况保留原始 `phase` 并按当前时间线计算延迟估算。
fn normalize_active_receiver_stats(
    s: &mut ReceiverStats,
    alive: bool,
    external_takeover: bool,
    offset_us: Option<i64>,
    now_us: i64,
    auto_reconnect: bool,
    stopped: bool,
    paused: bool,
) {
    if external_takeover || s.external_takeover {
        s.external_takeover = true;
        s.phase = "taken_over".into();
        s.error = None;
        s.latency_e2e_est_ms = None;
        s.latency_schedule_ahead_ms = None;
        return;
    }
    if !alive && s.error.is_none() {
        s.error = Some("not alive".into());
    }
    let unhealthy = !alive || s.error.is_some();
    if unhealthy
        && auto_reconnect
        && !stopped
        && !paused
        && !s.phase.eq_ignore_ascii_case("failed")
    {
        s.phase = "reconnecting".into();
        s.latency_e2e_est_ms = None;
        s.latency_schedule_ahead_ms = None;
        return;
    }
    let pts = s.last_pts_us.unwrap_or(0);
    let cap = s.last_capture_us.unwrap_or(0);
    s.latency_e2e_est_ms = latency::capture_to_play_est_ms(offset_us, pts, cap);
    s.latency_schedule_ahead_ms = if s.last_pts_us.is_some() {
        latency::schedule_ahead_ms(offset_us, pts, now_us)
    } else {
        None
    };
}

/// 将正在握手连接中的接收端合并进统计视图，使中途加入期间 UI 可直接显示加载转圈（`latency_e2e_est_ms = null, error = null`）。
pub fn merge_active_and_connecting_stats(
    mut active: Vec<ReceiverStats>,
    connecting: &[ReceiverStats],
) -> Vec<ReceiverStats> {
    for st in connecting {
        if active.iter().all(|a| a.ip != st.ip) {
            let mut c = st.clone();
            if c.phase.is_empty() {
                c.phase = "connecting".into();
            }
            c.error = None;
            c.latency_e2e_est_ms = None;
            c.latency_schedule_ahead_ms = None;
            active.push(c);
        }
    }
    active
}

/// 将等待重连退避或已熔断失败的接收端合并进统计视图，保持多音箱断线期间状态连续可见。
pub fn merge_active_and_pending_stats(
    mut active: Vec<ReceiverStats>,
    pending: &[(Ipv4Addr, ReceiverStats)],
) -> Vec<ReceiverStats> {
    for (ip, st) in pending {
        let ip_str = ip.to_string();
        if active.iter().all(|a| a.ip != ip_str) {
            let mut p = st.clone();
            if p.phase.eq_ignore_ascii_case("failed") {
                p.phase = "failed".into();
                if p.error.is_none() {
                    p.error = Some("reconnect failed".into());
                }
            } else {
                p.phase = "reconnecting".into();
                if p.error.is_none() {
                    p.error = Some("reconnecting".into());
                }
            }
            p.latency_e2e_est_ms = None;
            p.latency_schedule_ahead_ms = None;
            active.push(p);
        }
    }
    active
}

/// 将因音箱侧显式接管（`seize` / `TEARDOWN`）而退出的接收端合并进统计视图，供跨端 UI 感知接管退出态。
pub fn merge_active_and_taken_over_stats(
    mut active: Vec<ReceiverStats>,
    taken_over: &[(Ipv4Addr, ReceiverStats)],
) -> Vec<ReceiverStats> {
    for (ip, st) in taken_over {
        let ip_str = ip.to_string();
        if active.iter().all(|a| a.ip != ip_str) {
            let mut t = st.clone();
            t.phase = "taken_over".into();
            t.external_takeover = true;
            t.error = None;
            t.latency_e2e_est_ms = None;
            t.latency_schedule_ahead_ms = None;
            active.push(t);
        }
    }
    active
}

impl Drop for CastSession {
    fn drop(&mut self) {
        if !self.inner.stop.load(Ordering::Relaxed) { self.stop() }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::control::{open_wfd_url, SourceIdentity};
    use std::sync::mpsc::sync_channel;

    #[test]
    fn default_cast_config_heartbeat_timeout_is_30s() {
        assert_eq!(CastConfig::default().heartbeat_timeout, Duration::from_secs(30));
        assert_eq!(
            CastConfig::default().heartbeat_timeout,
            crate::control::DEFAULT_HEARTBEAT_TIMEOUT
        );
    }

    #[test]
    fn channel_source_flush_returns_dropped_count() {
        let (tx, rx) = sync_channel(8);
        for i in 0..5 {
            tx.send(CapturedAu { capture_us: 1_000_000 + i, aac: vec![i as u8] }).unwrap();
        }
        let mut src = ChannelSource(rx);
        assert_eq!(src.flush(), 5);
        assert_eq!(src.flush(), 0);
    }

    #[test]
    fn receiver_stats_latency_json_uses_null_not_zero_when_unknown() {
        let s = ReceiverStats { ip: "192.168.1.10".into(), ..Default::default() };
        let j = s.to_json();
        assert!(j.contains("\"latency_e2e_est_ms\":null"), "{j}");
        assert!(j.contains("\"latency_schedule_ahead_ms\":null"), "{j}");
        assert!(!j.contains("\"latency_e2e_est_ms\":0"), "{j}");
    }

    #[test]
    fn late_join_upgrades_single_room_to_multi_room() {
        // 契约仍成立；v5 已证伪「升 multi_room 即充分修复 LX06 reverse」
        assert_eq!(resolve_ref_function_for_join("single_room", 1), "multi_room");
        assert_eq!(resolve_ref_function_for_join("", 1), "multi_room");
        assert_eq!(resolve_ref_function_for_join("single_room", 0), "single_room");
        assert_eq!(resolve_ref_function_for_join("multi_room", 1), "multi_room");
        assert_eq!(resolve_ref_function_for_join("stereo", 1), "stereo");
    }

    #[test]
    fn v5_evidence_locks_h1_not_sufficient_alone() {
        // independent-result_020b / v5-test：晚加入与双机同开均 multi_room 仍 timeout。
        // 锁定：升级函数输出 multi_room ≠ 宣称 LX06 已修好。
        let late = resolve_ref_function_for_join("single_room", 1);
        let dual_auto = if 2usize > 1 { "multi_room" } else { "single_room" };
        assert_eq!(late, "multi_room");
        assert_eq!(dual_auto, "multi_room");
        assert_eq!(Error::Timeout("reverse RTSP connection".into()).to_string(), "timeout: reverse RTSP connection");
    }

    #[test]
    fn open_failure_cleanup_helper_is_callable() {
        // 编译期锁定符号存在；真机用 CLOSE after Open/reverse failure 日志核验。
        let _f: fn(&ControlSession, Ipv4Addr) = close_after_open_failure;
    }

    #[test]
    fn late_join_set_play_source_json_must_not_claim_single_room() {
        let mut id = SourceIdentity::default();
        assert_eq!(id.ref_function, "single_room");
        id.ref_function = resolve_ref_function_for_join(&id.ref_function, 1);
        let json = id.set_play_source_json();
        assert!(json.contains(r#""ref_function":"multi_room""#), "got {json}");
        assert!(!json.contains(r#""ref_function":"single_room""#), "got {json}");
    }

    #[test]
    fn open_url_keeps_official_mirror_mode_and_nul() {
        let u = open_wfd_url("192.0.2.182".parse().unwrap(), 40159);
        assert_eq!(u, "wfd://192.0.2.182:40159?mirrorMode=1\0");
    }

    #[test]
    fn accept_timeout_message_matches_field_error() {
        // 与 group-numeric.txt 中的错误文案对齐，避免误改超时文案掩盖回归检索
        let err = Error::Timeout("reverse RTSP connection".into());
        assert_eq!(err.to_string(), "timeout: reverse RTSP connection");
    }

    #[test]
    fn connect_failure_summary_must_include_auth_not_only_ip_error() {
        // v6 全失败只回 "ip: timeout…"，D1 无法证明 Safety；锁定摘要含 auth=
        let s = ReceiverStats {
            ip: "192.0.2.234".into(),
            auth: "legacy".into(),
            phase: "Open wfd://x".into(),
            mirror_mode: Some(1),
            state: Some(2),
            error: Some("timeout: reverse RTSP connection".into()),
            ..Default::default()
        };
        let msg = connect_failure_summary(&[s]);
        assert!(msg.contains("auth=legacy"), "{msg}");
        assert!(msg.contains("timeout: reverse RTSP connection"), "{msg}");
        assert!(msg.contains("192.0.2.234"), "{msg}");
    }

    #[test]
    fn history_success_vs_v7_fail_preopen_mirror_state_differs() {
        // history-comparison：04/07/E3 INITIAL mirror=2 state=0；v7 E1/E2/E2A mirror=1 state=2。
        // 区分力锁定：不得再把 LX06 失败解释成「未选中 Safety」。
        assert!(preopen_matches_historical_success(Some(2), Some(0)));
        assert!(preopen_matches_v7_lx06_timeout(Some(1), Some(2)));
        assert!(!preopen_matches_historical_success(Some(1), Some(2)));
        assert!(!preopen_matches_v7_lx06_timeout(Some(2), Some(0)));
        let success_summary = connect_failure_summary(&[ReceiverStats {
            ip: "lx06".into(),
            auth: "safety".into(),
            phase: "streaming".into(),
            mirror_mode: Some(2),
            state: Some(0),
            ..Default::default()
        }]);
        let fail_summary = connect_failure_summary(&[ReceiverStats {
            ip: "lx06".into(),
            auth: "safety".into(),
            phase: "Open".into(),
            mirror_mode: Some(1),
            state: Some(2),
            error: Some("timeout: reverse RTSP connection".into()),
            ..Default::default()
        }]);
        assert!(success_summary.contains("mirror=Some(2)"), "{success_summary}");
        assert!(fail_summary.contains("mirror=Some(1)"), "{fail_summary}");
        assert!(fail_summary.contains("auth=safety"), "{fail_summary}");
    }

    #[test]
    fn default_open_path_uses_plain_accept_not_poll_loop() {
        // 编译期锁定：默认反向等待入口是 accept_timeout（无 8899 poll 回调）。
        let _f: fn(&TcpListener, Duration, &str) -> Result<TcpStream> = accept_timeout;
        let _cleanup: fn(&ControlSession, Ipv4Addr) = close_after_open_failure;
    }

    #[test]
    fn pending_reconnecting_receiver_is_preserved_in_stats_view() {
        let active = vec![ReceiverStats {
            ip: "192.0.2.34".into(),
            phase: "streaming".into(),
            reconnects: 0,
            ..Default::default()
        }];
        let pending = vec![(
            "192.0.2.234".parse().unwrap(),
            ReceiverStats {
                ip: "192.0.2.234".into(),
                phase: "streaming".into(),
                reconnects: 2,
                error: Some("media queue full".into()),
                ..Default::default()
            },
        )];
        let merged = merge_active_and_pending_stats(active, &pending);
        assert_eq!(merged.len(), 2);
        let p = merged.iter().find(|s| s.ip == "192.0.2.234").unwrap();
        assert_eq!(p.phase, "reconnecting");
        assert_eq!(p.reconnects, 2);
        assert_eq!(p.error.as_deref(), Some("media queue full"));
    }

    #[test]
    fn connecting_receiver_is_merged_without_error_and_takes_precedence_over_pending() {
        let active = vec![ReceiverStats {
            ip: "192.0.2.34".into(),
            phase: "streaming".into(),
            ..Default::default()
        }];
        let connecting = vec![ReceiverStats {
            ip: "192.0.2.234".into(),
            phase: "Open wfd://192.0.2.234".into(),
            error: Some("transient".into()),
            latency_e2e_est_ms: Some(999),
            ..Default::default()
        }];
        let pending = vec![(
            "192.0.2.234".parse().unwrap(),
            ReceiverStats {
                ip: "192.0.2.234".into(),
                phase: "reconnecting".into(),
                error: Some("timeout".into()),
                ..Default::default()
            },
        )];
        let with_connecting = merge_active_and_connecting_stats(active, &connecting);
        let merged = merge_active_and_pending_stats(with_connecting, &pending);
        assert_eq!(merged.len(), 2);
        let c = merged.iter().find(|s| s.ip == "192.0.2.234").unwrap();
        assert_eq!(c.phase, "Open wfd://192.0.2.234");
        assert!(c.error.is_none());
        assert!(c.latency_e2e_est_ms.is_none());
    }

    #[test]
    fn channel_source_poll_au_times_out_and_detects_disconnect() {
        let (tx, rx) = sync_channel(4);
        let mut src = ChannelSource(rx);
        assert!(matches!(src.poll_au(Duration::from_millis(10)), PollAu::Pending));
        tx.send(CapturedAu { capture_us: 42, aac: vec![1, 2, 3] }).unwrap();
        match src.poll_au(Duration::from_millis(10)) {
            PollAu::Au(au) => assert_eq!(au.capture_us, 42),
            other => panic!("expected Au, got {other:?}"),
        }
        drop(tx);
        assert!(matches!(src.poll_au(Duration::from_millis(10)), PollAu::Ended));
    }

    #[test]
    fn clamp_playback_delay_enforces_safe_bounds() {
        assert_eq!(clamp_playback_delay_us(10_000), MIN_PLAYBACK_DELAY_US);
        assert_eq!(clamp_playback_delay_us(400_000), 400_000);
        assert_eq!(clamp_playback_delay_us(9_000_000), MAX_PLAYBACK_DELAY_US);
    }

    #[test]
    fn check_premute_volume_strict_on_zero_and_tolerant_on_hardware_steps() {
        // 强制静音（0）：必须精确为 0
        assert_eq!(check_premute_volume(0, 0).unwrap(), true);
        assert!(check_premute_volume(0, 1).is_err());
        assert!(check_premute_volume(0, 20).is_err());

        // 普通目标音量：精确命中返回 true，硬件分档吸附或偏低在容差内放行并返回 false
        assert_eq!(check_premute_volume(20, 20).unwrap(), true);
        assert_eq!(check_premute_volume(18, 20).unwrap(), false);
        assert_eq!(check_premute_volume(18, 28).unwrap(), false);
        assert_eq!(check_premute_volume(20, 12).unwrap(), false);
        assert_eq!(check_premute_volume(95, 100).unwrap(), false);

        // 显著高于目标音量（超出分档容差）：仍拒绝推流防炸耳
        assert!(check_premute_volume(18, 29).is_err());
        assert!(check_premute_volume(18, 80).is_err());
    }

    #[test]
    fn separate_premute_session_is_only_used_for_zero_mute_guard() {
        assert!(needs_separate_premute_session(Some(0)));
        assert!(!needs_separate_premute_session(None));
        assert!(!needs_separate_premute_session(Some(1)));
        assert!(!needs_separate_premute_session(Some(30)));
        assert!(!needs_separate_premute_session(Some(100)));
    }

    #[test]
    fn reconnect_circuit_breaker_stops_after_max_attempts_and_exposes_error_ui_state() {
        assert!(should_attempt_reconnect(0, MAX_RECONNECT_ATTEMPTS));
        assert!(should_attempt_reconnect(1, MAX_RECONNECT_ATTEMPTS));
        assert!(should_attempt_reconnect(2, MAX_RECONNECT_ATTEMPTS));
        assert!(!should_attempt_reconnect(3, MAX_RECONNECT_ATTEMPTS));
        assert!(!should_attempt_reconnect(10, MAX_RECONNECT_ATTEMPTS));

        let active = vec![ReceiverStats {
            ip: "192.0.2.34".into(),
            phase: "streaming".into(),
            ..Default::default()
        }];
        let pending = vec![(
            "192.0.2.234".parse().unwrap(),
            ReceiverStats {
                ip: "192.0.2.234".into(),
                phase: "failed".into(),
                reconnects: 3,
                error: Some("timeout: reverse RTSP connection".into()),
                ..Default::default()
            },
        )];
        let merged = merge_active_and_pending_stats(active, &pending);
        let failed = merged.iter().find(|s| s.ip == "192.0.2.234").unwrap();
        assert_eq!(failed.phase, "failed");
        let (ui_state, lat) = latency::resolve_receiver_ui_state(
            &failed.phase,
            failed.latency_e2e_est_ms,
            failed.error.as_deref(),
        );
        assert_eq!(ui_state, latency::UiReceiverState::Error);
        assert!(lat.is_none());
    }

    #[test]
    fn offset_barrier_abandon_to_zero_does_not_block_on_channel_source() {
        let (tx, rx) = sync_channel(8);
        let media = Arc::new(Mutex::new(MediaState::new(Box::new(ChannelSource(rx)))));
        let barrier = Arc::new(OffsetBarrier::new(1));
        let b2 = barrier.clone();
        let m2 = media.clone();
        let start = Instant::now();
        let j = std::thread::spawn(move || b2.abandon(&m2, 0));
        j.join().unwrap();
        assert!(start.elapsed() < Duration::from_millis(500));
        assert!(barrier.current().is_none());
        assert!(tx.try_send(CapturedAu { capture_us: 1, aac: vec![1, 2, 3] }).is_ok());

        let (tx2, rx2) = sync_channel(8);
        let media2 = Arc::new(Mutex::new(MediaState::new(Box::new(ChannelSource(rx2)))));
        let barrier2 = Arc::new(OffsetBarrier::new(2));
        barrier2.abandon(&media2, 0);
        barrier2.abandon(&media2, 0);
        assert!(barrier2.current().is_none());
        assert!(tx2.try_send(CapturedAu { capture_us: 2, aac: vec![4, 5, 6] }).is_ok());
    }

    #[test]
    fn offset_barrier_one_abandons_one_arrives_fires_normally() {
        // Order 1: abandon first, then arrive
        let media1 = Arc::new(Mutex::new(MediaState::new(Box::new(SilenceSource { remaining: None }))));
        let barrier1 = Arc::new(OffsetBarrier::new(2));
        barrier1.abandon(&media1, 200_000);
        assert!(barrier1.current().is_none());
        let off1 = barrier1.arrive(&media1, 200_000).unwrap();
        assert_eq!(barrier1.current(), Some(off1));

        // Order 2: arrive blocks on condvar first, then abandon fires barrier
        let media2 = Arc::new(Mutex::new(MediaState::new(Box::new(SilenceSource { remaining: None }))));
        let barrier2 = Arc::new(OffsetBarrier::new(2));
        let b2 = barrier2.clone();
        let m2 = media2.clone();
        let j = std::thread::spawn(move || b2.arrive(&m2, 200_000));
        std::thread::sleep(Duration::from_millis(20));
        barrier2.abandon(&media2, 200_000);
        let off2 = j.join().unwrap().unwrap();
        assert_eq!(barrier2.current(), Some(off2));
    }

    #[test]
    fn offset_barrier_prewarm_unblocks_when_channel_source_closes() {
        let (tx, rx) = sync_channel(8);
        let media = Arc::new(Mutex::new(MediaState::new(Box::new(ChannelSource(rx)))));
        let barrier = Arc::new(OffsetBarrier::new(1));
        let b2 = barrier.clone();
        let m2 = media.clone();
        let j = std::thread::spawn(move || b2.arrive(&m2, 0));
        std::thread::sleep(Duration::from_millis(20));
        drop(tx);
        let res = j.join().unwrap();
        match res {
            Err(Error::Protocol(msg)) => assert_eq!(msg, "source ended during prewarm"),
            other => panic!("expected source ended during prewarm error, got {other:?}"),
        }
        assert!(barrier.current().is_none());
    }

    #[test]
    fn stall_with_backlogged_aus_does_not_ratchet_latency_and_keeps_pts_monotonic() {
        // 复现 #89：playback_delay = 200ms、5 AU runway 稳态运行后发生多次数秒停顿，
        // 恢复瞬间伴随大量积压 AU 突发到达；验证延迟回落至配置的 playback_delay 附近而不永久叠高到 3–5s。
        let playback_delay_us: i64 = 200_000;
        let au_us: i64 = 21_333;
        let base_us: i64 = 10_000_000;
        let time_offset_us: i64 = base_us + playback_delay_us;
        let base_inst = Instant::now();

        let (tx, rx) = sync_channel::<CapturedAu>(256);
        let mut media = MediaState::new(Box::new(ChannelSource(rx)));
        for i in 0..5 {
            media.runway.push_back(CapturedAu {
                capture_us: base_us - (5 - i) * au_us,
                aac: vec![i as u8],
            });
        }
        let mut clock = MediaClock::new(base_inst);
        let mut now_us_sim = base_us;
        let mut now_inst_sim = base_inst;
        let mut last_pts_90khz: Option<u64> = None;

        // 1) 冷启动 5 AU runway + 45 帧稳态推流
        for frame in 0..50u64 {
            if frame >= 5 {
                tx.send(CapturedAu { capture_us: now_us_sim, aac: vec![(frame & 0xff) as u8] })
                    .unwrap();
            }
            let (poll, dropped) = media.poll_next_au(Duration::from_millis(5), || now_us_sim);
            assert_eq!(dropped, 0, "no false flush during startup/steady state");
            let au = match poll {
                PollAu::Au(a) => a,
                other => panic!("expected Au, got {other:?}"),
            };
            let st = clock.stamp_and_pace(now_us_sim, now_inst_sim);
            if let Some(prev) = last_pts_90khz {
                assert!(st.ts.pts_90khz > prev, "PTS must be strictly monotonic");
            }
            last_pts_90khz = Some(st.ts.pts_90khz);
            let step_us = if frame < 5 {
                (due_after_us(frame + 1).saturating_sub(due_after_us(frame))) as i64
            } else {
                au_us
            };
            now_us_sim += step_us;
            now_inst_sim += Duration::from_micros(step_us as u64);
            let _ = au;
        }
        assert_eq!(clock.timeline.corrections, 0);

        // 2) 连续两次大停顿（3.35s + 2.0s），每次停顿后上游突发灌入 150 帧积压 AU（分两批到达）
        for (stall_idx, stall_us) in [3_350_000i64, 2_000_000i64].into_iter().enumerate() {
            let stall_start_us = now_us_sim;
            now_us_sim += stall_us;
            now_inst_sim += Duration::from_micros(stall_us as u64);

            // 第一批：停顿期间已在 ChannelSource 积压 90 帧陈旧 AU
            for k in 0..90i64 {
                let cap = (stall_start_us + k * au_us).min(now_us_sim);
                tx.send(CapturedAu { capture_us: cap, aac: vec![0xaa] }).unwrap();
            }

            let (poll, dropped1) = media.poll_next_au(Duration::from_millis(5), || now_us_sim);
            assert!(dropped1 >= 80, "stall #{stall_idx}: expected stale backlog trim, dropped={dropped1}");
            let au = match poll {
                PollAu::Au(a) => a,
                other => panic!("expected Au after stall, got {other:?}"),
            };
            let st = clock.stamp_and_pace(now_us_sim, now_inst_sim);
            assert!(
                st.correction_delta_us > 1_500_000,
                "stall #{stall_idx}: expected large forward correction, got {}",
                st.correction_delta_us
            );
            assert!(
                MediaClock::should_flush_backlog_after_correction(st.correction_delta_us),
                "stall #{stall_idx}: expected post-stall flush trigger"
            );
            // 关键：节拍器已前移重锚，next_due 必须落在约 21.333ms 后的未来，绝不能留在数秒前的过去导致突发冲刷
            assert!(
                st.next_due >= now_inst_sim + Duration::from_millis(20),
                "stall #{stall_idx}: next_due fell behind now_inst (would burst-send on top of correction_us)"
            );
            if let Some(prev) = last_pts_90khz {
                assert!(st.ts.pts_90khz > prev, "PTS must stay strictly monotonic across stall");
            }
            last_pts_90khz = Some(st.ts.pts_90khz);
            let _ = media.flush_all();

            // 模拟按 next_due 正常等待 1 帧，等待期间上游又突发补推 60 帧积压 AU（类似 Android 音频缓冲排空）
            let sleep_dur = st.next_due.saturating_duration_since(now_inst_sim);
            now_us_sim += sleep_dur.as_micros() as i64;
            now_inst_sim = st.next_due;
            for k in 0..60i64 {
                tx.send(CapturedAu {
                    capture_us: now_us_sim - (60 - k) * 100,
                    aac: vec![0xbb],
                })
                .unwrap();
            }

            // 随后恢复正常 1 AU / 21.333ms 实时采集，跑 15 帧后检查稳定延迟
            let mut latest_pts_us = st.pts_us;
            let mut latest_cap_us = au.capture_us;
            for f in 0..15i64 {
                if f > 0 {
                    tx.send(CapturedAu { capture_us: now_us_sim, aac: vec![0xcc] }).unwrap();
                }
                let (p, _) = media.poll_next_au(Duration::from_millis(5), || now_us_sim);
                let cur = match p {
                    PollAu::Au(a) => a,
                    other => panic!("expected Au during recovery, got {other:?}"),
                };
                let step_st = clock.stamp_and_pace(now_us_sim, now_inst_sim);
                if let Some(prev) = last_pts_90khz {
                    assert!(step_st.ts.pts_90khz > prev, "PTS must remain strictly monotonic");
                }
                last_pts_90khz = Some(step_st.ts.pts_90khz);
                latest_pts_us = step_st.pts_us;
                latest_cap_us = cur.capture_us;

                let wait = step_st.next_due.saturating_duration_since(now_inst_sim);
                assert!(wait >= Duration::from_millis(19) && wait <= Duration::from_millis(23));
                now_us_sim += wait.as_micros() as i64;
                now_inst_sim = step_st.next_due;
            }

            let ahead_ms = latency::schedule_ahead_ms(Some(time_offset_us), latest_pts_us, now_us_sim - au_us).unwrap();
            let e2e_ms = latency::capture_to_play_est_ms(Some(time_offset_us), latest_pts_us, latest_cap_us).unwrap();
            assert!(
                (150..=300).contains(&ahead_ms),
                "stall #{stall_idx}: schedule_ahead_ms should return near 200ms playback_delay, got {ahead_ms}ms"
            );
            assert!(
                (150..=320).contains(&e2e_ms),
                "stall #{stall_idx}: capture_to_play_est_ms should return near 200ms playback_delay, got {e2e_ms}ms"
            );
        }
    }

    #[test]
    fn normal_jitter_and_startup_runway_do_not_false_flush_or_drift() {
        let base_us: i64 = 5_000_000;
        let au_us: i64 = 21_333;
        let base_inst = Instant::now();

        // 1) 14 AU 冷启动 runway（标准 800ms 档）绝不因超过 MAX_LIVE_BACKLOG_AUS 而误删
        let (tx, rx) = sync_channel::<CapturedAu>(64);
        let mut media = MediaState::new(Box::new(ChannelSource(rx)));
        for i in 0..STARTUP_RUNWAY_AUS {
            media.runway.push_back(CapturedAu {
                capture_us: base_us - ((STARTUP_RUNWAY_AUS - i) as i64) * au_us,
                aac: vec![i as u8],
            });
        }
        for i in 0..STARTUP_RUNWAY_AUS {
            let (poll, dropped) = media.poll_next_au(Duration::from_millis(5), || base_us);
            assert_eq!(dropped, 0);
            match poll {
                PollAu::Au(au) => assert_eq!(au.aac, vec![i as u8]),
                other => panic!("expected runway Au #{i}, got {other:?}"),
            }
        }

        // 2) 稳态下常规 6 AU（≈128ms）回调批处理抖动不触发误丢帧
        let mut now_us_sim = base_us;
        for i in 0..6u8 {
            tx.send(CapturedAu {
                capture_us: now_us_sim - (6 - i as i64) * au_us,
                aac: vec![100 + i],
            })
            .unwrap();
        }
        for i in 0..6u8 {
            let (poll, dropped) = media.poll_next_au(Duration::from_millis(5), || now_us_sim);
            assert_eq!(dropped, 0, "normal 6-AU jitter burst must not flush");
            match poll {
                PollAu::Au(au) => assert_eq!(au.aac, vec![100 + i]),
                other => panic!("expected jitter Au #{i}, got {other:?}"),
            }
            now_us_sim += au_us;
        }

        // 3) 0.5ms 系统 sleep 超睡抖动在重锚后不会引发逐帧漂移修正
        let mut clock = MediaClock::new(base_inst);
        let mut t_us = base_us;
        let mut t_inst = base_inst;
        for _ in 0..20 {
            let st = clock.stamp_and_pace(t_us, t_inst);
            let wait = st.next_due.saturating_duration_since(t_inst);
            t_us += wait.as_micros() as i64;
            t_inst = st.next_due;
        }
        // 模拟一次 rebase_and_broadcast（behind 从 0 起步）
        let idx = clock.sent;
        clock.timeline.reanchor(idx, t_us);
        clock.reanchor_pacer(idx, t_inst);
        let corrections_before = clock.timeline.corrections;
        for _ in 0..30 {
            let st = clock.stamp_and_pace(t_us, t_inst);
            // 每帧模拟 OS sleep 固定晚醒 500µs
            let oversleep = Duration::from_micros(500);
            let wait = st.next_due.saturating_duration_since(t_inst) + oversleep;
            t_us += wait.as_micros() as i64;
            t_inst += wait;
        }
        // 仅允许首次高水位吸收 1 次微小修正，之后自稳定（绝不出现 30 次逐帧递增）
        assert!(
            clock.timeline.corrections <= corrections_before + 1,
            "tiny sleep oversleep caused runaway corrections: {} -> {}",
            corrections_before,
            clock.timeline.corrections
        );
    }

    #[test]
    fn media_state_drops_stale_age_aus_when_fresher_au_exists() {
        let now = 20_000_000i64;
        let (tx, rx) = sync_channel::<CapturedAu>(16);
        // 仅 4 帧（低于 MAX_LIVE_BACKLOG_AUS），前 3 帧龄期超过 STALE_AU_MAX_AGE_US（800ms），第 4 帧为新鲜帧
        tx.send(CapturedAu { capture_us: now - 1_500_000, aac: vec![1] }).unwrap();
        tx.send(CapturedAu { capture_us: now - 1_100_000, aac: vec![2] }).unwrap();
        tx.send(CapturedAu { capture_us: now - 850_000, aac: vec![3] }).unwrap();
        tx.send(CapturedAu { capture_us: now - 15_000, aac: vec![4] }).unwrap();

        let mut media = MediaState::new(Box::new(ChannelSource(rx)));
        let (poll, dropped) = media.poll_next_au(Duration::from_millis(5), || now);
        assert_eq!(dropped, 3);
        match poll {
            PollAu::Au(au) => assert_eq!(au.aac, vec![4]),
            other => panic!("expected freshest Au, got {other:?}"),
        }

        // 龄期在 300–500ms（低于 STALE_AU_MAX_AGE_US）的短时抖动帧不得被误删
        tx.send(CapturedAu { capture_us: now - 500_000, aac: vec![10] }).unwrap();
        tx.send(CapturedAu { capture_us: now - 300_000, aac: vec![11] }).unwrap();
        tx.send(CapturedAu { capture_us: now - 15_000, aac: vec![12] }).unwrap();
        for expected in [10u8, 11, 12] {
            let (p, d) = media.poll_next_au(Duration::from_millis(5), || now);
            assert_eq!(d, 0, "moderate 300-500ms age AU must not be false-pruned");
            match p {
                PollAu::Au(au) => assert_eq!(au.aac, vec![expected]),
                other => panic!("expected Au {expected}, got {other:?}"),
            }
        }
    }

    #[test]
    fn short_scheduling_jitter_catches_up_without_pacer_reanchor_or_stall_flush() {
        // 复现 #152：400ms 均衡延迟稳态运行期间反复出现 50–250ms 的切应用/回桌面/锁屏线程调度抖动；
        // 验证不误触发节拍重锚、不丢帧、不触发 stall flush，且后续同级抖动不再引发修正风暴；
        // 末尾再注入 2.5s 真实后台冻结 + 100 AU 积压，验证长停顿恢复仍正常生效。
        let playback_delay_us: i64 = 400_000;
        let au_us: i64 = 21_333;
        let base_us: i64 = 10_000_000;
        let base_inst = Instant::now();

        let (tx, rx) = sync_channel::<CapturedAu>(256);
        let mut media = MediaState::new(Box::new(ChannelSource(rx)));
        for i in 0..8 {
            media.runway.push_back(CapturedAu {
                capture_us: base_us - (8 - i) * au_us,
                aac: vec![i as u8],
            });
        }
        let mut clock = MediaClock::new(base_inst);
        let mut now_us_sim = base_us;
        let mut now_inst_sim = base_inst;
        let mut last_pts_90khz: Option<u64> = None;

        // 1) 冷启动 8 AU runway + 32 帧稳态推流
        for frame in 0..40u64 {
            if frame >= 8 {
                tx.send(CapturedAu { capture_us: now_us_sim, aac: vec![(frame & 0xff) as u8] })
                    .unwrap();
            }
            let (poll, dropped) = media.poll_next_au(Duration::from_millis(5), || now_us_sim);
            assert_eq!(dropped, 0);
            assert!(matches!(poll, PollAu::Au(_)));
            let st = clock.stamp_and_pace(now_us_sim, now_inst_sim);
            if let Some(prev) = last_pts_90khz {
                assert!(st.ts.pts_90khz > prev);
            }
            last_pts_90khz = Some(st.ts.pts_90khz);
            let wait = st.next_due.saturating_duration_since(now_inst_sim);
            now_us_sim += wait.as_micros() as i64;
            now_inst_sim = st.next_due;
        }
        // 模拟运行期已 rebase_and_broadcast（同步更新 TIME_OFFSET，且 behind 从 0 起步，最严苛场景）
        let cur_idx = clock.sent;
        let send_pos = clock.timeline.next_pts_us(cur_idx);
        let time_offset_us = now_us_sim - send_pos + playback_delay_us;
        clock.timeline.reanchor(cur_idx, now_us_sim);
        clock.reanchor_pacer(cur_idx, now_inst_sim);

        // 2) 反复注入 50ms / 120ms / 180ms / 250ms / 180ms / 250ms / 100ms 切屏/锁屏调度抖动
        let mut corrections_after_peak: Option<u64> = None;
        for (round, jitter_ms) in [50i64, 120, 180, 250, 180, 250, 100].into_iter().enumerate() {
            let jitter_us = jitter_ms * 1000;
            let queued = ((jitter_us + au_us - 1) / au_us) as usize;
            let jitter_start_us = now_us_sim;
            now_us_sim += jitter_us;
            now_inst_sim += Duration::from_micros(jitter_us as u64);

            // 调度抖动期间上游按 48kHz 持续产出对应帧数进入 ChannelSource
            for k in 0..queued {
                let cap = (jitter_start_us + (k as i64) * au_us).min(now_us_sim);
                tx.send(CapturedAu { capture_us: cap, aac: vec![round as u8, k as u8] })
                    .unwrap();
            }

            // 发送线程醒来后追赶排空全部积压帧，不得丢帧、不得触发 stall flush、不得提前重锚节拍器
            for k in 0..queued {
                let (poll, dropped) = media.poll_next_au(Duration::from_millis(5), || now_us_sim);
                assert_eq!(
                    dropped, 0,
                    "round {round} ({jitter_ms}ms jitter) frame {k}: must not drop queued AUs"
                );
                match poll {
                    PollAu::Au(au) => assert_eq!(au.aac, vec![round as u8, k as u8]),
                    other => panic!("expected Au, got {other:?}"),
                }
                let st = clock.stamp_and_pace(now_us_sim, now_inst_sim);
                assert!(
                    !MediaClock::should_flush_backlog_after_correction(st.correction_delta_us),
                    "round {round} ({jitter_ms}ms jitter): must not trigger stall flush (delta={}us)",
                    st.correction_delta_us
                );
                if k + 1 < queued {
                    assert!(
                        st.next_due <= now_inst_sim,
                        "round {round} ({jitter_ms}ms jitter) frame {k}: pacer must not reanchor so queue catches up"
                    );
                }
                if let Some(prev) = last_pts_90khz {
                    assert!(st.ts.pts_90khz > prev, "PTS must stay strictly monotonic");
                }
                last_pts_90khz = Some(st.ts.pts_90khz);
                if st.next_due > now_inst_sim {
                    let wait = st.next_due.saturating_duration_since(now_inst_sim);
                    now_us_sim += wait.as_micros() as i64;
                    now_inst_sim = st.next_due;
                }
            }

            // 抖动后恢复 5 帧正常节拍
            for _ in 0..5 {
                tx.send(CapturedAu { capture_us: now_us_sim, aac: vec![0x7f] }).unwrap();
                let (poll, dropped) = media.poll_next_au(Duration::from_millis(5), || now_us_sim);
                assert_eq!(dropped, 0);
                assert!(matches!(poll, PollAu::Au(_)));
                let st = clock.stamp_and_pace(now_us_sim, now_inst_sim);
                assert!(!MediaClock::should_flush_backlog_after_correction(st.correction_delta_us));
                if let Some(prev) = last_pts_90khz {
                    assert!(st.ts.pts_90khz > prev);
                }
                last_pts_90khz = Some(st.ts.pts_90khz);
                let wait = st.next_due.saturating_duration_since(now_inst_sim);
                now_us_sim += wait.as_micros() as i64;
                now_inst_sim = st.next_due;
            }

            if round == 3 {
                // 已经历最高 250ms 抖动，后续 <= 250ms 抖动不得再引发新的 timeline_corrections
                corrections_after_peak = Some(clock.timeline.corrections);
            } else if let Some(peak_corr) = corrections_after_peak {
                assert_eq!(
                    clock.timeline.corrections, peak_corr,
                    "subsequent <=250ms jitter after high-water mark must not ratchet corrections"
                );
            }
        }

        // 3) 真实长停顿（2.5s 后台冻结 + 100 AU 积压）仍必须裁剪积压、重锚节拍器并触发 stall flush
        let stall_us: i64 = 2_500_000;
        let stall_start_us = now_us_sim;
        now_us_sim += stall_us;
        now_inst_sim += Duration::from_micros(stall_us as u64);
        for k in 0..100i64 {
            let cap = (stall_start_us + k * au_us).min(now_us_sim);
            tx.send(CapturedAu { capture_us: cap, aac: vec![0xee] }).unwrap();
        }
        let (poll, dropped) = media.poll_next_au(Duration::from_millis(5), || now_us_sim);
        assert!(dropped >= 90, "expected stale backlog trim on 2.5s stall, dropped={dropped}");
        assert!(matches!(poll, PollAu::Au(_)));
        let st_stall = clock.stamp_and_pace(now_us_sim, now_inst_sim);
        assert!(MediaClock::should_flush_backlog_after_correction(st_stall.correction_delta_us));
        assert!(
            st_stall.next_due >= now_inst_sim + Duration::from_millis(20),
            "2.5s stall must reanchor pacer to avoid bursting on top of correction_us"
        );
        assert!(st_stall.ts.pts_90khz > last_pts_90khz.unwrap());
        let _ = media.flush_all();

        let ahead_ms = latency::schedule_ahead_ms(Some(time_offset_us), st_stall.pts_us, now_us_sim).unwrap();
        assert!(
            (300..=500).contains(&ahead_ms),
            "after 2.5s stall recovery, schedule_ahead_ms should return near 400ms delay, got {ahead_ms}ms"
        );
    }

    #[test]
    fn short_upstream_bursts_10_to_16_aus_do_not_false_trim_or_stall_flush() {
        // 复现 #152 中上游 10–16 帧短突发（213–341ms）：验证稳态缓冲完整保留且不触发误裁剪/误 flush，
        // 超过 MAX_LIVE_BACKLOG_AUS 的大规模积压（如 40 帧）仍正常裁剪至 LIVE_BACKLOG_KEEP_AUS。
        let au_us: i64 = 21_333;
        let base_us: i64 = 8_000_000;
        let base_inst = Instant::now();
        let (tx, rx) = sync_channel::<CapturedAu>(128);
        let mut media = MediaState::new(Box::new(ChannelSource(rx)));
        let mut clock = MediaClock::new(base_inst);
        let mut now_us_sim = base_us;
        let mut now_inst_sim = base_inst;
        let mut last_pts_90khz: Option<u64> = None;

        // 跳过冷启动窗口并重锚至稳态
        for _ in 0..25 {
            let st = clock.stamp_and_pace(now_us_sim, now_inst_sim);
            last_pts_90khz = Some(st.ts.pts_90khz);
            let wait = st.next_due.saturating_duration_since(now_inst_sim);
            now_us_sim += wait.as_micros() as i64;
            now_inst_sim = st.next_due;
        }
        let idx = clock.sent;
        clock.timeline.reanchor(idx, now_us_sim);
        clock.reanchor_pacer(idx, now_inst_sim);

        for burst_len in [10usize, 12, 16] {
            let burst_us = (burst_len as i64) * au_us;
            let burst_start_us = now_us_sim;
            now_us_sim += burst_us;
            now_inst_sim += Duration::from_micros(burst_us as u64);

            for k in 0..burst_len {
                tx.send(CapturedAu {
                    capture_us: burst_start_us + (k as i64) * au_us,
                    aac: vec![burst_len as u8, k as u8],
                })
                .unwrap();
            }

            for k in 0..burst_len {
                let (poll, dropped) = media.poll_next_au(Duration::from_millis(5), || now_us_sim);
                assert_eq!(
                    dropped, 0,
                    "{burst_len}-AU upstream burst frame {k} must not trigger stale backlog trim"
                );
                match poll {
                    PollAu::Au(au) => assert_eq!(au.aac, vec![burst_len as u8, k as u8]),
                    other => panic!("expected burst Au #{k}, got {other:?}"),
                }
                let st = clock.stamp_and_pace(now_us_sim, now_inst_sim);
                assert!(
                    !MediaClock::should_flush_backlog_after_correction(st.correction_delta_us),
                    "{burst_len}-AU burst must not trigger stall flush (delta={}us)",
                    st.correction_delta_us
                );
                if let Some(prev) = last_pts_90khz {
                    assert!(st.ts.pts_90khz > prev);
                }
                last_pts_90khz = Some(st.ts.pts_90khz);
                if st.next_due > now_inst_sim {
                    let wait = st.next_due.saturating_duration_since(now_inst_sim);
                    now_us_sim += wait.as_micros() as i64;
                    now_inst_sim = st.next_due;
                }
            }
        }

        // 超过 MAX_LIVE_BACKLOG_AUS 的 40 帧真实积压突发仍正常裁剪至 LIVE_BACKLOG_KEEP_AUS
        let big_burst = 40usize;
        for k in 0..big_burst {
            tx.send(CapturedAu {
                capture_us: now_us_sim - ((big_burst - k) as i64) * 1_000,
                aac: vec![0x99, k as u8],
            })
            .unwrap();
        }
        let (poll, dropped) = media.poll_next_au(Duration::from_millis(5), || now_us_sim);
        assert_eq!(dropped, big_burst - LIVE_BACKLOG_KEEP_AUS);
        match poll {
            PollAu::Au(au) => assert_eq!(au.aac, vec![0x99, (big_burst - LIVE_BACKLOG_KEEP_AUS) as u8]),
            other => panic!("expected trimmed freshest-window Au, got {other:?}"),
        }
    }

    #[test]
    fn staircase_jitter_exceeding_reanchor_threshold_still_reanchors_pacer() {
        // 若前期中等抖动已抬高 correction_us（例如 250ms -> 500ms），后续发生 750ms 真实停顿时
        // 虽然单次 correction_delta_us 仅 250ms，但 pacer_lag_us 已达 750ms >= 600ms，仍须重锚节拍器以封顶延迟。
        let base_us: i64 = 5_000_000;
        let base_inst = Instant::now();
        let mut clock = MediaClock::new(base_inst);
        let mut t_us = base_us;
        let mut t_inst = base_inst;

        for _ in 0..25 {
            let st = clock.stamp_and_pace(t_us, t_inst);
            let wait = st.next_due.saturating_duration_since(t_inst);
            t_us += wait.as_micros() as i64;
            t_inst = st.next_due;
        }
        let idx = clock.sent;
        clock.timeline.reanchor(idx, t_us);
        clock.reanchor_pacer(idx, t_inst);

        // 先经历 250ms 与 500ms 阶梯抖动（均低于 600ms，不重锚）并追赶回正轨
        for jitter_ms in [250i64, 500] {
            let jitter_us = jitter_ms * 1000;
            let st = clock.stamp_and_pace(t_us + jitter_us, t_inst + Duration::from_micros(jitter_us as u64));
            assert!(
                st.next_due <= t_inst + Duration::from_micros(jitter_us as u64),
                "{jitter_ms}ms jitter must not prematurely reanchor pacer"
            );
            // 追赶剩余帧直到 due 追上时钟
            let target_inst = t_inst + Duration::from_micros(jitter_us as u64);
            let target_us = t_us + jitter_us;
            let mut cur_due = st.next_due;
            while cur_due <= target_inst {
                let s = clock.stamp_and_pace(target_us, target_inst);
                cur_due = s.next_due;
            }
            let wait = cur_due.saturating_duration_since(target_inst);
            t_us = target_us + wait.as_micros() as i64;
            t_inst = cur_due;
        }

        // 随后出现 750ms 停顿（单次 delta 约 250ms，但 pacer_lag_us = 750ms >= 600ms）→ 必须重锚节拍器
        let stall_us = 750_000i64;
        let stall_inst = t_inst + Duration::from_micros(stall_us as u64);
        let st_big = clock.stamp_and_pace(t_us + stall_us, stall_inst);
        assert!(st_big.correction_delta_us > 0);
        assert!(
            st_big.next_due >= stall_inst + Duration::from_millis(20),
            "750ms lag after prior staircase jitter must reanchor pacer, next_due={:?}, stall_inst={:?}",
            st_big.next_due,
            stall_inst
        );
    }

    #[test]
    fn reanchor_pacer_after_prior_stall_does_not_sleep_for_old_correction_or_underflow() {
        // 模拟已发送 100_000 帧（≈35 分钟）且累计过 3s correction_us 后触发 rebase_and_broadcast：
        // 锚点偏移机制必须不依赖 Instant::checked_sub，且下一帧间隔严格维持 ~21.333ms。
        let now_inst = Instant::now();
        let mut clock = MediaClock::new(now_inst);
        let base_us = 1_000_000i64;
        let mut t_us = base_us;
        for i in 0..25u64 {
            let _ = clock.stamp_and_pace(t_us, now_inst + Duration::from_micros(due_after_us(i)));
            t_us += 21_333;
        }
        // 触发 3s 停顿修正
        let stall_us = 3_000_000i64;
        t_us += stall_us;
        let after_stall_inst = now_inst + Duration::from_micros(due_after_us(25) + stall_us as u64);
        let st_stall = clock.stamp_and_pace(t_us, after_stall_inst);
        assert!(st_stall.correction_delta_us > 2_500_000);
        assert!(clock.timeline.correction_us() > 2_500_000);

        // 模拟高帧号下执行 rebase（如暂停恢复/切换延迟档位），验证无下溢、无残留 3s 等待
        clock.sent = 100_000;
        let rebase_inst = Instant::now();
        clock.reanchor_pacer(clock.sent, rebase_inst);
        let due_cur = clock.due_at(clock.sent);
        let due_next = clock.due_at(clock.sent + 1);
        assert_eq!(due_cur, rebase_inst);
        let gap = due_next.saturating_duration_since(rebase_inst);
        assert!(
            gap >= Duration::from_millis(21) && gap <= Duration::from_millis(22),
            "expected ~21.333ms pacing gap after rebase, got {gap:?}"
        );
    }

    fn make_test_receiver_handle(
        initial_stats: ReceiverStats,
        alive: bool,
    ) -> (ReceiverHandle, TcpStream) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let client = TcpStream::connect(addr).unwrap();
        let (server, _) = listener.accept().unwrap();
        let rtsp_sock = client.try_clone().unwrap();
        let ip: Ipv4Addr = initial_stats.ip.parse().unwrap();
        let (media_tx, _media_rx) = sync_channel(4);
        let handle = ReceiverHandle {
            ip,
            stats: Arc::new(Mutex::new(initial_stats)),
            runtime: RuntimeWriter::for_test(client),
            pending_ack: Arc::new(Mutex::new(None)),
            media_tx,
            sockets: vec![],
            timer_stop: Arc::new(AtomicBool::new(false)),
            alive: Arc::new(AtomicBool::new(alive)),
            external_takeover: Arc::new(AtomicBool::new(false)),
            rtsp_writer: Arc::new(Mutex::new(rtsp_sock)),
            rtsp: Arc::new(SourceRtsp::new(Ipv4Addr::LOCALHOST, 0)),
            rtsp_cseq: Arc::new(AtomicU32::new(6)),
            last_rx_us: Arc::new(AtomicI64::new(now_us())),
            rx_stall: Arc::new(AtomicBool::new(false)),
            blackhole_until: Arc::new(AtomicI64::new(0)),
            timer_mute: Arc::new(AtomicI64::new(0)),
            ctl_mute: Arc::new(AtomicI64::new(0)),
        };
        (handle, server)
    }

    fn test_session_with_receivers(
        cfg: CastConfig,
        handles: Vec<ReceiverHandle>,
        stopped: bool,
        paused: bool,
        offset_us: Option<i64>,
    ) -> CastSession {
        let initial_target_vol = cfg.volume_after_play.or_else(|| cfg.premute.filter(|&v| v > 0));
        let inner = Arc::new(Inner {
            cfg,
            receivers: Mutex::new(handles),
            stop: AtomicBool::new(stopped),
            paused: AtomicBool::new(paused),
            pause_reason: Mutex::new(if paused { Some(PauseReason::User) } else { None }),
            external_takeover_paused: AtomicBool::new(false),
            external_takeover_epoch: AtomicU64::new(0),
            offset: Arc::new(Mutex::new(offset_us)),
            playback_delay_us: AtomicI64::new(400_000),
            media: Arc::new(Mutex::new(MediaState::new(Box::new(SilenceSource { remaining: Some(0) })))),
            clock: Mutex::new(MediaClock::new(Instant::now())),
            aus_sent: AtomicU64::new(0),
            timeline_corrections: AtomicU64::new(0),
            removed: Mutex::new(vec![]),
            control_lock: Mutex::new(()),
            connecting: Mutex::new(vec![]),
            pending: Mutex::new(vec![]),
            taken_over: Mutex::new(vec![]),
            reconnect_now: Mutex::new(vec![]),
            group_target_volume: Mutex::new(initial_target_vol),
            speaker_target_volumes: Mutex::new(std::collections::HashMap::new()),
            feed_flushed_at_start: AtomicU64::new(0),
        });
        CastSession {
            inner,
            media_thread: Mutex::new(None),
            supervisor: Mutex::new(None),
            started_at: Instant::now(),
        }
    }

    fn test_session_with_active_receiver(
        cfg: CastConfig,
        initial_stats: ReceiverStats,
        alive: bool,
        stopped: bool,
        paused: bool,
        offset_us: Option<i64>,
    ) -> (CastSession, TcpStream) {
        let (handle, server) = make_test_receiver_handle(initial_stats, alive);
        let session = test_session_with_receivers(cfg, vec![handle], stopped, paused, offset_us);
        (session, server)
    }

    #[test]
    fn stats_normalizes_transient_unhealthy_active_receiver_to_reconnecting() {
        let now = now_us();
        let off = now + 400_000;

        // 1) Control loop / audio write error while alive=true (pre-supervise 0-1s window)
        let mut st_err = ReceiverStats {
            ip: "192.0.2.10".into(),
            phase: "streaming".into(),
            last_pts_us: Some(200_000),
            last_capture_us: Some(now - 50_000),
            latency_e2e_est_ms: Some(650),
            latency_schedule_ahead_ms: Some(600),
            error: Some("control loop ended: Err(Io(Os { code: 103 }))".into()),
            ..Default::default()
        };
        st_err.reconnects = 1;
        let (session_err, _peer1) = test_session_with_active_receiver(
            CastConfig { auto_reconnect: true, ..Default::default() },
            st_err,
            true,
            false,
            false,
            Some(off),
        );
        let snap_err = session_err.stats();
        assert_eq!(snap_err.len(), 1);
        assert_eq!(snap_err[0].phase, "reconnecting");
        assert!(snap_err[0].latency_e2e_est_ms.is_none());
        assert!(snap_err[0].latency_schedule_ahead_ms.is_none());
        assert!(snap_err[0].error.as_deref().unwrap().contains("103"));
        let json_err = session_err.stats_json();
        assert!(json_err.contains("\"phase\":\"reconnecting\""), "{json_err}");
        assert!(json_err.contains("\"ui_state\":\"reconnecting\""), "{json_err}");
        assert!(json_err.contains("\"display_latency_ms\":null"), "{json_err}");
        assert!(json_err.contains("\"latency_e2e_est_ms\":null"), "{json_err}");
        assert!(json_err.contains("\"latency_schedule_ahead_ms\":null"), "{json_err}");
        assert!(json_err.contains("\"e2e_est_ms\":null"), "{json_err}");
        assert!(json_err.contains("\"schedule_ahead_ms\":null"), "{json_err}");
        session_err.inner.stop.store(true, Ordering::Relaxed);

        // 2) !alive with error=None (e.g., media channel disconnected before supervise runs)
        let st_dead = ReceiverStats {
            ip: "192.0.2.11".into(),
            phase: "streaming".into(),
            last_pts_us: Some(200_000),
            last_capture_us: Some(now - 50_000),
            latency_e2e_est_ms: Some(650),
            latency_schedule_ahead_ms: Some(600),
            error: None,
            ..Default::default()
        };
        let (session_dead, _peer2) = test_session_with_active_receiver(
            CastConfig { auto_reconnect: true, ..Default::default() },
            st_dead,
            false,
            false,
            false,
            Some(off),
        );
        let snap_dead = session_dead.stats();
        assert_eq!(snap_dead.len(), 1);
        assert_eq!(snap_dead[0].phase, "reconnecting");
        assert_eq!(snap_dead[0].error.as_deref(), Some("not alive"));
        assert!(snap_dead[0].latency_e2e_est_ms.is_none());
        assert!(snap_dead[0].latency_schedule_ahead_ms.is_none());
        let (ui_state, lat) = latency::resolve_receiver_ui_state(
            &snap_dead[0].phase,
            snap_dead[0].latency_e2e_est_ms,
            snap_dead[0].error.as_deref(),
        );
        assert_eq!(ui_state, latency::UiReceiverState::Reconnecting);
        assert!(lat.is_none());
        session_dead.inner.stop.store(true, Ordering::Relaxed);
    }

    #[test]
    fn stats_preserves_error_when_auto_reconnect_disabled_failed_stopped_or_paused() {
        let now = now_us();
        let off = now + 400_000;
        let base = |phase: &str| ReceiverStats {
            ip: "192.0.2.20".into(),
            phase: phase.into(),
            last_pts_us: Some(200_000),
            last_capture_us: Some(now - 50_000),
            error: Some("control loop ended: eof".into()),
            ..Default::default()
        };

        // 1) auto_reconnect == false
        let (s_no_reconn, _p1) = test_session_with_active_receiver(
            CastConfig { auto_reconnect: false, ..Default::default() },
            base("streaming"),
            true,
            false,
            false,
            Some(off),
        );
        let r1 = &s_no_reconn.stats()[0];
        assert_eq!(r1.phase, "streaming");
        assert_eq!(
            latency::resolve_receiver_ui_state(&r1.phase, r1.latency_e2e_est_ms, r1.error.as_deref()),
            (latency::UiReceiverState::Error, None)
        );
        s_no_reconn.inner.stop.store(true, Ordering::Relaxed);

        // 2) phase == "failed" (circuit-broken)
        let (s_failed, _p2) = test_session_with_active_receiver(
            CastConfig { auto_reconnect: true, ..Default::default() },
            base("failed"),
            false,
            false,
            false,
            Some(off),
        );
        let r2 = &s_failed.stats()[0];
        assert_eq!(r2.phase, "failed");
        assert_eq!(
            latency::resolve_receiver_ui_state(&r2.phase, r2.latency_e2e_est_ms, r2.error.as_deref()),
            (latency::UiReceiverState::Error, None)
        );
        s_failed.inner.stop.store(true, Ordering::Relaxed);

        // 3) session stopped
        let (s_stopped, _p3) = test_session_with_active_receiver(
            CastConfig { auto_reconnect: true, ..Default::default() },
            base("streaming"),
            false,
            true,
            false,
            Some(off),
        );
        let r3 = &s_stopped.stats()[0];
        assert_eq!(r3.phase, "streaming");
        assert_eq!(
            latency::resolve_receiver_ui_state(&r3.phase, r3.latency_e2e_est_ms, r3.error.as_deref()),
            (latency::UiReceiverState::Error, None)
        );

        // 4) session paused
        let (s_paused, _p4) = test_session_with_active_receiver(
            CastConfig { auto_reconnect: true, ..Default::default() },
            base("streaming"),
            true,
            false,
            true,
            Some(off),
        );
        let r4 = &s_paused.stats()[0];
        assert_eq!(r4.phase, "streaming");
        assert_eq!(
            latency::resolve_receiver_ui_state(&r4.phase, r4.latency_e2e_est_ms, r4.error.as_deref()),
            (latency::UiReceiverState::Error, None)
        );
        s_paused.inner.stop.store(true, Ordering::Relaxed);

        // 5) healthy streaming receiver keeps phase="streaming" and computed latency
        let healthy = ReceiverStats {
            ip: "192.0.2.21".into(),
            phase: "streaming".into(),
            last_pts_us: Some(200_000),
            last_capture_us: Some(now - 50_000),
            error: None,
            ..Default::default()
        };
        let (s_ok, _p5) = test_session_with_active_receiver(
            CastConfig { auto_reconnect: true, ..Default::default() },
            healthy,
            true,
            false,
            false,
            Some(off),
        );
        let r5 = &s_ok.stats()[0];
        assert_eq!(r5.phase, "streaming");
        assert!(r5.latency_e2e_est_ms.is_some());
        assert!(r5.latency_schedule_ahead_ms.is_some());
        assert_eq!(
            latency::resolve_receiver_ui_state(&r5.phase, r5.latency_e2e_est_ms, r5.error.as_deref()).0,
            latency::UiReceiverState::Streaming
        );
        s_ok.inner.stop.store(true, Ordering::Relaxed);
    }

    #[test]
    fn stats_and_json_handle_zero_negative_and_uninitialized_time_offset() {
        let now = now_us();

        // 1) 合法负值 TIME_OFFSET（复现 #107：-587_009）
        let neg_off: i64 = -587_009;
        let pts_neg = now - neg_off + 250_000;
        let cap_neg = now - 20_000;
        let (s_neg, _p1) = test_session_with_active_receiver(
            CastConfig::default(),
            ReceiverStats {
                ip: "192.0.2.30".into(),
                phase: "streaming".into(),
                time_offset_us: Some(neg_off),
                last_pts_us: Some(pts_neg),
                last_capture_us: Some(cap_neg),
                ..Default::default()
            },
            true,
            false,
            false,
            Some(neg_off),
        );
        let r_neg = &s_neg.stats()[0];
        assert_eq!(r_neg.latency_e2e_est_ms, Some(270));
        assert!(
            matches!(r_neg.latency_schedule_ahead_ms, Some(ms) if (100..=260).contains(&ms)),
            "unexpected ahead={:?}",
            r_neg.latency_schedule_ahead_ms
        );
        let json_neg = s_neg.stats_json();
        assert!(json_neg.contains("\"time_offset_us\":-587009"), "{json_neg}");
        assert!(json_neg.contains("\"ui_state\":\"streaming\""), "{json_neg}");
        assert!(json_neg.contains("\"display_latency_ms\":270"), "{json_neg}");
        assert!(json_neg.contains("\"e2e_est_ms\":270"), "{json_neg}");
        assert!(!json_neg.contains("\"schedule_ahead_ms\":null"), "{json_neg}");
        s_neg.inner.stop.store(true, Ordering::Relaxed);

        // 2) 合法零值 TIME_OFFSET == 0
        let pts_zero = now + 250_000;
        let cap_zero = now - 15_000;
        let (s_zero, _p2) = test_session_with_active_receiver(
            CastConfig::default(),
            ReceiverStats {
                ip: "192.0.2.31".into(),
                phase: "streaming".into(),
                time_offset_us: Some(0),
                last_pts_us: Some(pts_zero),
                last_capture_us: Some(cap_zero),
                ..Default::default()
            },
            true,
            false,
            false,
            Some(0),
        );
        let r_zero = &s_zero.stats()[0];
        assert_eq!(r_zero.latency_e2e_est_ms, Some(265));
        assert!(
            matches!(r_zero.latency_schedule_ahead_ms, Some(ms) if (100..=260).contains(&ms)),
            "unexpected ahead={:?}",
            r_zero.latency_schedule_ahead_ms
        );
        let json_zero = s_zero.stats_json();
        assert!(json_zero.contains("\"time_offset_us\":0"), "{json_zero}");
        assert!(json_zero.contains("\"ui_state\":\"streaming\""), "{json_zero}");
        assert!(json_zero.contains("\"display_latency_ms\":265"), "{json_zero}");
        s_zero.inner.stop.store(true, Ordering::Relaxed);

        // 3) 真正未初始化 TIME_OFFSET == None：延迟为 None、UI 保持 connecting，且顶层 JSON 维持整型兼容
        let (s_none, _p3) = test_session_with_active_receiver(
            CastConfig::default(),
            ReceiverStats {
                ip: "192.0.2.32".into(),
                phase: "streaming".into(),
                time_offset_us: None,
                last_pts_us: Some(now + 250_000),
                last_capture_us: Some(now - 15_000),
                ..Default::default()
            },
            true,
            false,
            false,
            None,
        );
        let r_none = &s_none.stats()[0];
        assert!(r_none.latency_e2e_est_ms.is_none());
        assert!(r_none.latency_schedule_ahead_ms.is_none());
        let json_none = s_none.stats_json();
        assert!(json_none.contains("\"time_offset_us\":0"), "{json_none}");
        assert!(json_none.contains("\"ui_state\":\"connecting\""), "{json_none}");
        assert!(json_none.contains("\"display_latency_ms\":null"), "{json_none}");
        assert!(json_none.contains("\"e2e_est_ms\":null"), "{json_none}");
        assert!(json_none.contains("\"schedule_ahead_ms\":null"), "{json_none}");
        s_none.inner.stop.store(true, Ordering::Relaxed);
    }

    #[test]
    fn set_playback_delay_rebase_to_negative_time_offset_keeps_streaming_state_and_broadcasts_rtsp() {
        let (session, rtsp_peer) = test_session_with_active_receiver(
            CastConfig::default(),
            ReceiverStats {
                ip: "192.0.2.40".into(),
                phase: "streaming".into(),
                time_offset_us: Some(now_us() + 400_000),
                ..Default::default()
            },
            true,
            false,
            false,
            Some(now_us() + 400_000),
        );
        // 构造 send_pos > now_us() + 250_000，使热切低延迟（250ms）后重锚算出合法负值 TIME_OFFSET
        let target_send_pos = now_us() + 1_000_000;
        let sent_aus = (target_send_pos as u64 / 21_333) + 1;
        {
            let mut ck = session.inner.clock.lock().unwrap();
            ck.sent = sent_aus;
        }
        let (applied_us, new_offset) = session.set_playback_delay_us(250_000).unwrap();
        assert_eq!(applied_us, 250_000);
        assert!(
            new_offset < 0,
            "expected negative TIME_OFFSET after rebase when send_pos > now + delay, got {new_offset}"
        );
        assert_eq!(session.inner.current_offset(), Some(new_offset));
        assert_eq!(session.inner.require_time_offset().unwrap(), new_offset);

        // 验证通过 RTSP 下发了该有符号负值 TIME_OFFSET
        rtsp_peer.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
        let mut br = BufReader::new(rtsp_peer);
        let rtsp_msg = read_message(&mut br).unwrap();
        assert_eq!(rtsp_msg.method(), "TIME_OFFSET");
        assert_eq!(
            rtsp_msg.headers.get("timeoffset").map(String::as_str),
            Some(new_offset.to_string().as_str())
        );

        // 模拟重锚后写出下一帧 AU，验证 stats/JSON 保持 streaming 且延迟约 250ms（不卡在 connecting）
        let post_pts = session.inner.clock.lock().unwrap().timeline.next_pts_us(sent_aus);
        let post_cap = now_us() - 10_000;
        {
            let rs = session.inner.receivers.lock().unwrap();
            let mut st = rs[0].stats.lock().unwrap();
            st.last_pts_us = Some(post_pts);
            st.last_capture_us = Some(post_cap);
        }
        let snap = session.stats();
        assert_eq!(snap.len(), 1);
        assert!(
            matches!(snap[0].latency_e2e_est_ms, Some(ms) if (100..=320).contains(&ms)),
            "expected ~260ms e2e latency after negative TIME_OFFSET rebase, got {:?}",
            snap[0].latency_e2e_est_ms
        );
        assert!(
            matches!(snap[0].latency_schedule_ahead_ms, Some(ms) if (100..=270).contains(&ms)),
            "expected ~250ms schedule_ahead after negative TIME_OFFSET rebase, got {:?}",
            snap[0].latency_schedule_ahead_ms
        );
        let json = session.stats_json();
        assert!(json.contains("\"ui_state\":\"streaming\""), "{json}");
        assert!(!json.contains("\"display_latency_ms\":null"), "{json}");
        assert!(!json.contains("\"e2e_est_ms\":null"), "{json}");
        assert!(!json.contains("\"schedule_ahead_ms\":null"), "{json}");
        session.inner.stop.store(true, Ordering::Relaxed);
    }

    #[test]
    fn add_receiver_and_offset_sync_handle_none_zero_and_negative_time_offset() {
        // 1) offset == None：add_receiver 与 provider 均明确返回 "no TIME_OFFSET yet"
        let (s_none, _p_none) = test_session_with_active_receiver(
            CastConfig::default(),
            ReceiverStats {
                ip: "192.0.2.50".into(),
                phase: "streaming".into(),
                ..Default::default()
            },
            true,
            false,
            false,
            None,
        );
        let err = s_none
            .inner
            .add_receiver("192.0.2.51".parse().unwrap(), None)
            .unwrap_err();
        assert!(err.to_string().contains("no TIME_OFFSET yet"), "got {err}");
        assert!(s_none.inner.make_offset_provider()().is_err());
        s_none.inner.stop.store(true, Ordering::Relaxed);

        // 2) offset == Some(0) 与 Some(-587_009)：均被视为已初始化，provider 读取最新符号值，
        //    且建连后同步检查能识别 0 ↔ 负值 变化并补发 RTSP TIME_OFFSET
        let (s_signed, rtsp_peer) = test_session_with_active_receiver(
            CastConfig::default(),
            ReceiverStats {
                ip: "192.0.2.52".into(),
                phase: "streaming".into(),
                time_offset_us: Some(0),
                ..Default::default()
            },
            true,
            false,
            false,
            Some(0),
        );
        assert_eq!(s_signed.inner.require_time_offset().unwrap(), 0);
        let provider_zero = s_signed.inner.make_offset_provider();
        assert_eq!(provider_zero().unwrap(), 0);

        // 模拟建连握手期间发生 set_delay 重锚：0 → -587_009
        let provider_live = s_signed.inner.make_offset_provider();
        s_signed.inner.set_offset(-587_009);
        assert_eq!(s_signed.inner.require_time_offset().unwrap(), -587_009);
        assert_eq!(provider_live().unwrap(), -587_009);

        // 已交付 0 而最新为 -587_009 → sync_receiver_offset_if_stale 必须补发 -587_009
        {
            let rs = s_signed.inner.receivers.lock().unwrap();
            s_signed.inner.sync_receiver_offset_if_stale(&rs[0]);
            assert_eq!(rs[0].stats.lock().unwrap().time_offset_us, Some(-587_009));
            assert_eq!(rs[0].stats.lock().unwrap().runtime_time_offsets_sent, 1);
            // 再次同步：值已一致，不重复发送
            s_signed.inner.sync_receiver_offset_if_stale(&rs[0]);
            assert_eq!(rs[0].stats.lock().unwrap().runtime_time_offsets_sent, 1);
        }

        // 反方向：-587_009 → 0 也必须识别并补发 0
        s_signed.inner.set_offset(0);
        {
            let rs = s_signed.inner.receivers.lock().unwrap();
            s_signed.inner.sync_receiver_offset_if_stale(&rs[0]);
            assert_eq!(rs[0].stats.lock().unwrap().time_offset_us, Some(0));
            assert_eq!(rs[0].stats.lock().unwrap().runtime_time_offsets_sent, 2);
        }

        rtsp_peer.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
        let mut br = BufReader::new(rtsp_peer);
        let msg1 = read_message(&mut br).unwrap();
        let msg2 = read_message(&mut br).unwrap();
        assert_eq!(msg1.method(), "TIME_OFFSET");
        assert_eq!(msg1.headers.get("timeoffset").map(String::as_str), Some("-587009"));
        assert_eq!(msg2.method(), "TIME_OFFSET");
        assert_eq!(msg2.headers.get("timeoffset").map(String::as_str), Some("0"));
        s_signed.inner.stop.store(true, Ordering::Relaxed);
    }

    #[test]
    fn takeover_signal_classifiers_distinguish_seize_teardown_and_key_pause() {
        // Explicit takeover signals
        assert!(is_takeover_notify("seize", Some(2)));
        assert!(is_takeover_notify("seize", Some(1)));
        assert!(is_takeover_notify("SEIZE", None));
        assert!(is_takeover_rtsp_method("TEARDOWN"));
        assert!(is_takeover_rtsp_method("teardown"));

        // Non-takeover signals: key-pause / key-resume / seize=0 / state / OPTIONS
        assert!(!is_takeover_notify("seize", Some(0)));
        assert!(!is_takeover_notify("key-pause", None));
        assert!(!is_takeover_notify("key-resume", None));
        assert!(!is_takeover_notify("state", Some(2)));
        assert!(!is_takeover_notify("volume", Some(20)));
        assert!(!is_takeover_rtsp_method("OPTIONS"));
        assert!(!is_takeover_rtsp_method("GET_PARAMETER"));
        assert!(!is_takeover_rtsp_method("VIDEO_LATENCY"));
    }

    #[test]
    fn key_pause_and_key_resume_notifies_do_not_kill_connection_or_trigger_takeover() {
        let ip: Ipv4Addr = "192.0.2.60".parse().unwrap();
        let (session, _peer) = test_session_with_active_receiver(
            CastConfig { auto_reconnect: true, ..Default::default() },
            ReceiverStats {
                ip: ip.to_string(),
                phase: "streaming".into(),
                ..Default::default()
            },
            true,
            false,
            false,
            Some(now_us() + 400_000),
        );

        // Encode `key-pause=null` and `key-resume=null` notify payloads
        let mut kp_payload = vec![b"key-pause".len() as u8];
        kp_payload.extend_from_slice(b"key-pause");
        let mut kr_payload = vec![b"key-resume".len() as u8];
        kr_payload.extend_from_slice(b"key-resume");

        {
            let rs = session.inner.receivers.lock().unwrap();
            let r = &rs[0];
            handle_control_notify(ip, &kp_payload, &r.alive, &r.external_takeover, &r.stats);
            assert!(r.alive.load(Ordering::Relaxed));
            assert!(!r.is_taken_over());
            assert!(r.is_healthy(Duration::from_secs(30)));

            handle_control_notify(ip, &kr_payload, &r.alive, &r.external_takeover, &r.stats);
            assert!(r.alive.load(Ordering::Relaxed));
            assert!(!r.is_taken_over());
            assert!(r.is_healthy(Duration::from_secs(30)));
        }

        let mut sup = SuperviseState::default();
        let mut reconnect_calls = 0usize;
        let t0 = Instant::now();
        sup.step(&session.inner, t0, |_, _| {
            reconnect_calls += 1;
            Err(Error::Protocol("unexpected reconnect".into()))
        });
        assert_eq!(reconnect_calls, 0);
        assert_eq!(session.inner.receivers.lock().unwrap().len(), 1);
        assert!(!session.is_paused());
        assert!(!session.is_paused_by_external_takeover());
        session.inner.stop.store(true, Ordering::Relaxed);
    }

    #[test]
    fn notify_seize_2_and_rtsp_teardown_stop_auto_reconnect_and_pause_when_all_exit() {
        let ip_a: Ipv4Addr = "192.0.2.61".parse().unwrap();
        let ip_b: Ipv4Addr = "192.0.2.62".parse().unwrap();
        let (h_a, _peer_a) = make_test_receiver_handle(
            ReceiverStats { ip: ip_a.to_string(), phase: "streaming".into(), ..Default::default() },
            true,
        );
        let (h_b, peer_b) = make_test_receiver_handle(
            ReceiverStats { ip: ip_b.to_string(), phase: "streaming".into(), ..Default::default() },
            true,
        );
        let session = test_session_with_receivers(
            CastConfig { auto_reconnect: true, ..Default::default() },
            vec![h_a, h_b],
            false,
            false,
            Some(now_us() + 400_000),
        );

        // 1) Speaker A receives `notify seize=2`
        let mut seize_payload = vec![b"seize".len() as u8];
        seize_payload.extend_from_slice(b"seize");
        seize_payload.push(0x03);
        seize_payload.push(2);
        {
            let rs = session.inner.receivers.lock().unwrap();
            let ra = &rs[0];
            handle_control_notify(ip_a, &seize_payload, &ra.alive, &ra.external_takeover, &ra.stats);
            assert!(!ra.alive.load(Ordering::Relaxed));
            assert!(ra.is_taken_over());
        }

        // Before supervise runs, transient stats must already report taken_over (never reconnecting)
        let pre_snap = session.stats();
        let pre_a = pre_snap.iter().find(|s| s.ip == ip_a.to_string()).unwrap();
        assert_eq!(pre_a.phase, "taken_over");
        assert!(pre_a.external_takeover);

        // Supervise step: A exits without reconnect; B is still alive so session stays unpaused
        let mut sup = SuperviseState::default();
        let mut reconnect_ips = Vec::new();
        let t0 = Instant::now();
        sup.step(&session.inner, t0, |ip, _| {
            reconnect_ips.push(ip);
            Err(Error::Protocol("must not auto-reconnect seized receiver".into()))
        });
        sup.step(&session.inner, t0 + Duration::from_secs(10), |ip, _| {
            reconnect_ips.push(ip);
            Err(Error::Protocol("must not auto-reconnect seized receiver".into()))
        });
        assert!(reconnect_ips.is_empty(), "seized speaker A must never auto-reconnect");
        assert_eq!(session.inner.receivers.lock().unwrap().len(), 1);
        assert!(!session.is_paused());
        assert!(!session.is_paused_by_external_takeover());

        // 2) Speaker B receives RTSP runtime `TEARDOWN`
        let teardown_raw = b"TEARDOWN rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 9\r\n\r\n";
        let teardown_msg = read_message(&mut &teardown_raw[..]).unwrap();
        {
            let rs = session.inner.receivers.lock().unwrap();
            let rb = &rs[0];
            let keep_going = handle_rtsp_runtime_message(
                ip_b,
                &teardown_msg,
                &rb.rtsp,
                &rb.rtsp_writer,
                &rb.blackhole_until,
                &rb.alive,
                &rb.external_takeover,
                &rb.stats,
            );
            assert!(!keep_going, "TEARDOWN must exit RTSP runtime loop");
            assert!(!rb.alive.load(Ordering::Relaxed));
            assert!(rb.is_taken_over());
        }
        // Verify 200 OK was written back for TEARDOWN
        peer_b.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
        let mut br_b = BufReader::new(peer_b);
        let resp_b = read_message(&mut br_b).unwrap();
        assert!(resp_b.start_line.contains("200 OK"), "got {}", resp_b.start_line);
        assert_eq!(resp_b.cseq(), Some(9));

        // Supervise step: B exits without reconnect; now all receivers exited -> session enters external-takeover paused!
        sup.step(&session.inner, t0 + Duration::from_secs(12), |ip, _| {
            reconnect_ips.push(ip);
            Err(Error::Protocol("must not auto-reconnect torn-down receiver".into()))
        });
        sup.step(&session.inner, t0 + Duration::from_secs(25), |ip, _| {
            reconnect_ips.push(ip);
            Err(Error::Protocol("must not auto-reconnect torn-down receiver".into()))
        });
        assert!(reconnect_ips.is_empty(), "no auto-reconnect after both speakers taken over");
        assert!(session.is_paused());
        assert!(session.is_paused_by_external_takeover());

        // Verify backward-compatible stats_json exposes takeover state and preserves legacy fields
        let json = session.stats_json();
        assert!(json.contains("\"paused\":true"), "{json}");
        assert!(json.contains("\"pause_reason\":\"external_takeover\""), "{json}");
        assert!(json.contains("\"external_takeover_paused\":true"), "{json}");
        assert!(json.contains("\"external_takeover_epoch\":1"), "{json}");
        assert!(json.contains("\"phase\":\"taken_over\""), "{json}");
        assert!(json.contains("\"external_takeover\":true"), "{json}");
        assert!(json.contains("\"takeover_reason\":\"notify:seize=2\""), "{json}");
        assert!(json.contains("\"takeover_reason\":\"rtsp:teardown\""), "{json}");
        assert!(json.contains("\"ui_state\":\"error\""), "{json}");
        assert!(json.contains("\"time_offset_us\":"), "{json}");
        assert!(json.contains("\"latency\":{"), "{json}");

        // 3) User triggers resume() -> unpauses, clears takeover pause latch, and queues both speakers for immediate reconnect
        let resumed_offset = session.resume().unwrap();
        assert_eq!(session.inner.current_offset(), Some(resumed_offset));
        assert!(!session.is_paused());
        assert!(!session.is_paused_by_external_takeover());
        let json_resuming = session.stats_json();
        assert!(json_resuming.contains("\"paused\":false"), "{json_resuming}");
        assert!(json_resuming.contains("\"pause_reason\":null"), "{json_resuming}");
        assert!(json_resuming.contains("\"external_takeover_paused\":false"), "{json_resuming}");

        let mut resumed_ips = Vec::new();
        sup.step(&session.inner, t0 + Duration::from_secs(26), |ip, _| {
            resumed_ips.push(ip);
            Ok(ReceiverStats { ip: ip.to_string(), phase: "streaming".into(), ..Default::default() })
        });
        assert!(resumed_ips.contains(&ip_a), "resume must reconnect {ip_a}, got {resumed_ips:?}");
        assert!(resumed_ips.contains(&ip_b), "resume must reconnect {ip_b}, got {resumed_ips:?}");
        session.inner.stop.store(true, Ordering::Relaxed);
    }

    #[test]
    fn ordinary_heartbeat_timeout_and_tcp_error_keep_backoff_reconnect_and_circuit_breaker() {
        let ip_hb: Ipv4Addr = "192.0.2.71".parse().unwrap();
        let ip_tcp: Ipv4Addr = "192.0.2.72".parse().unwrap();
        let (h_hb, _p1) = make_test_receiver_handle(
            ReceiverStats { ip: ip_hb.to_string(), phase: "streaming".into(), ..Default::default() },
            true,
        );
        let (h_tcp, _p2) = make_test_receiver_handle(
            ReceiverStats {
                ip: ip_tcp.to_string(),
                phase: "streaming".into(),
                error: Some("control loop ended: eof".into()),
                ..Default::default()
            },
            true,
        );
        // Simulate heartbeat timeout (> 30s) on ip_hb
        h_hb.last_rx_us.store(now_us() - 35_000_000, Ordering::Relaxed);

        let session = test_session_with_receivers(
            CastConfig {
                auto_reconnect: true,
                heartbeat_timeout: Duration::from_secs(30),
                ..Default::default()
            },
            vec![h_hb, h_tcp],
            false,
            false,
            Some(now_us() + 400_000),
        );

        let mut sup = SuperviseState::default();
        let mut attempts: std::collections::HashMap<Ipv4Addr, u32> = Default::default();
        let t0 = Instant::now();

        // Step 0: both detected unhealthy, moved to pending with 2s initial backoff (NOT paused!)
        sup.step(&session.inner, t0, |ip, _| {
            *attempts.entry(ip).or_default() += 1;
            Err(Error::Protocol("connect failed".into()))
        });
        assert!(attempts.is_empty(), "must wait 2s backoff before first reconnect");
        assert!(!session.is_paused(), "ordinary disconnect must not trigger external-takeover pause");
        assert!(!session.is_paused_by_external_takeover());

        // Attempt 1 at +2s (next wait 2s -> +4s)
        sup.step(&session.inner, t0 + Duration::from_secs(2), |ip, _| {
            *attempts.entry(ip).or_default() += 1;
            Err(Error::Protocol("connect failed 1".into()))
        });
        assert_eq!(attempts.get(&ip_hb), Some(&1));
        assert_eq!(attempts.get(&ip_tcp), Some(&1));

        // Attempt 2 at +4s (next wait 4s -> +8s)
        sup.step(&session.inner, t0 + Duration::from_secs(4), |ip, _| {
            *attempts.entry(ip).or_default() += 1;
            Err(Error::Protocol("connect failed 2".into()))
        });
        assert_eq!(attempts.get(&ip_hb), Some(&2));
        assert_eq!(attempts.get(&ip_tcp), Some(&2));

        // Attempt 3 at +8s -> trips MAX_RECONNECT_ATTEMPTS (3) circuit breaker to phase="failed"
        sup.step(&session.inner, t0 + Duration::from_secs(8), |ip, _| {
            *attempts.entry(ip).or_default() += 1;
            Err(Error::Protocol("connect failed 3".into()))
        });
        assert_eq!(attempts.get(&ip_hb), Some(&MAX_RECONNECT_ATTEMPTS));
        assert_eq!(attempts.get(&ip_tcp), Some(&MAX_RECONNECT_ATTEMPTS));

        // No further attempts after circuit breaker tripped
        sup.step(&session.inner, t0 + Duration::from_secs(60), |ip, _| {
            *attempts.entry(ip).or_default() += 1;
            Err(Error::Protocol("must not retry after breaker".into()))
        });
        assert_eq!(attempts.get(&ip_hb), Some(&MAX_RECONNECT_ATTEMPTS));
        assert_eq!(attempts.get(&ip_tcp), Some(&MAX_RECONNECT_ATTEMPTS));

        let snap = session.stats();
        for ip in [ip_hb, ip_tcp] {
            let st = snap.iter().find(|s| s.ip == ip.to_string()).unwrap();
            assert_eq!(st.phase, "failed");
            assert!(!st.external_takeover);
        }
        assert!(!session.is_paused_by_external_takeover());
        session.inner.stop.store(true, Ordering::Relaxed);
    }

    #[test]
    fn runtime_set_volume_is_persisted_for_reconnect_and_late_join_instead_of_initial_cfg() {
        let ip1: Ipv4Addr = "192.0.2.81".parse().unwrap();
        let ip2: Ipv4Addr = "192.0.2.82".parse().unwrap();
        let ip3: Ipv4Addr = "192.0.2.83".parse().unwrap();

        let (h1, _p1) = make_test_receiver_handle(
            ReceiverStats { ip: ip1.to_string(), phase: "streaming".into(), ..Default::default() },
            false, // non-alive so set_volume skips network ACK while still persisting session target volume
        );
        let (h2, _p2) = make_test_receiver_handle(
            ReceiverStats { ip: ip2.to_string(), phase: "streaming".into(), ..Default::default() },
            false,
        );
        let session = test_session_with_receivers(
            CastConfig {
                premute: Some(12),
                volume_after_play: Some(12),
                auto_reconnect: true,
                ..Default::default()
            },
            vec![h1, h2],
            false,
            false,
            Some(now_us() + 400_000),
        );

        // Initial reconnect config uses initial volume 12
        assert_eq!(session.inner.resolve_reconnect_config(ip1, 1).volume_after_play, Some(12));

        // 1) Runtime per-speaker set_volume(ip1, 20): ip1 reconnects with 20 while ip2 stays 12
        let _ = session.set_volume(Some(ip1), 20);
        let cfg_ip1 = session.inner.resolve_reconnect_config(ip1, 1);
        let cfg_ip2 = session.inner.resolve_reconnect_config(ip2, 1);
        assert_eq!(cfg_ip1.volume_after_play, Some(20));
        assert_eq!(cfg_ip1.premute, Some(20));
        assert!(!needs_separate_premute_session(cfg_ip1.premute));
        assert_eq!(cfg_ip2.volume_after_play, Some(12));

        // 2) Runtime group set_volume(None, 28): all speakers & late joiners use 28
        let _ = session.set_volume(None, 28);
        assert_eq!(session.inner.resolve_reconnect_config(ip1, 1).volume_after_play, Some(28));
        assert_eq!(session.inner.resolve_reconnect_config(ip2, 1).volume_after_play, Some(28));
        assert_eq!(session.inner.resolve_reconnect_config(ip3, 2).volume_after_play, Some(28));

        // 3) Further per-speaker override after group change
        let _ = session.set_volume(Some(ip2), 34);
        assert_eq!(session.inner.resolve_reconnect_config(ip2, 1).volume_after_play, Some(34));
        assert_eq!(session.inner.resolve_reconnect_config(ip1, 1).volume_after_play, Some(28));

        // 4) Initial premute=Some(0) upgraded to runtime volume > 0 must clear separate premute-to-0
        let (h0, _p0) = make_test_receiver_handle(
            ReceiverStats { ip: ip1.to_string(), phase: "streaming".into(), ..Default::default() },
            false,
        );
        let s_zero = test_session_with_receivers(
            CastConfig {
                premute: Some(0),
                volume_after_play: Some(0),
                ..Default::default()
            },
            vec![h0],
            false,
            false,
            Some(now_us() + 400_000),
        );
        let _ = s_zero.set_volume(Some(ip1), 22);
        let cfg_after_unmute = s_zero.inner.resolve_reconnect_config(ip1, 0);
        assert_eq!(cfg_after_unmute.volume_after_play, Some(22));
        assert!(!needs_separate_premute_session(cfg_after_unmute.premute));

        session.inner.stop.store(true, Ordering::Relaxed);
        s_zero.inner.stop.store(true, Ordering::Relaxed);
    }

    #[test]
    fn notify_volume_direct_and_unknown_fallback_with_get_volume_ack_and_coalescing() {
        let ip: Ipv4Addr = "192.0.2.90".parse().unwrap();
        let (session, _peer) = test_session_with_active_receiver(
            CastConfig::default(),
            ReceiverStats {
                ip: ip.to_string(),
                phase: "streaming".into(),
                volume_now: Some(30),
                ..Default::default()
            },
            true,
            false,
            false,
            Some(now_us() + 400_000),
        );

        let tracker = Mutex::new(VolumePollTracker::default());
        {
            let rs = session.inner.receivers.lock().unwrap();
            let r = &rs[0];

            // 1) Direct u32be volume notify updates volume_now immediately without polling
            let mut p_direct = vec![b"volume".len() as u8];
            p_direct.extend_from_slice(b"volume");
            p_direct.push(0x05);
            p_direct.extend_from_slice(&48u32.to_be_bytes());
            let act1 = handle_control_notify(ip, &p_direct, &r.alive, &r.external_takeover, &r.stats);
            assert_eq!(act1, ControlNotifyAction::VolumeUpdated(48));
            assert_eq!(r.stats.lock().unwrap().volume_now, Some(48));

            // 2) Signal-only `sync-volume=null` triggers GET_VOLUME fallback
            let mut p_null = vec![b"sync-volume".len() as u8];
            p_null.extend_from_slice(b"sync-volume");
            let act2 = handle_control_notify(ip, &p_null, &r.alive, &r.external_takeover, &r.stats);
            assert_eq!(act2, ControlNotifyAction::PollVolume);
            assert!(tracker.lock().unwrap().request_poll(1_000_000));

            // 3) Burst unknown payload notify while first GET_VOLUME is in flight coalesces cleanly
            let mut p_unk = vec![b"volume".len() as u8];
            p_unk.extend_from_slice(b"volume");
            p_unk.extend_from_slice(&[0x09, 0xde, 0xad, 0xbe, 0xef]);
            let act3 = handle_control_notify(ip, &p_unk, &r.alive, &r.external_takeover, &r.stats);
            assert_eq!(act3, ControlNotifyAction::PollVolume);
            assert!(
                !tracker.lock().unwrap().request_poll(1_050_000),
                "in-flight GET_VOLUME must coalesce burst notifies"
            );
            assert!(
                r.stats
                    .lock()
                    .unwrap()
                    .notifies
                    .iter()
                    .any(|n| n.contains("09deadbeef")),
                "unknown payload compact hex must be recorded for real-device diagnostics"
            );

            // 4) First GET_VOLUME_ACK updates volume_now and requests 1 follow-up GET_VOLUME for the dirty burst
            let ack1 = [0x00, 0x00, 0x00, 0x00, 52]; // 5-byte scalar = 52
            let need_followup = handle_control_get_volume_ack(ip, 17, &ack1, &r.stats, &tracker, 1_100_000);
            assert_eq!(r.stats.lock().unwrap().volume_now, Some(52));
            assert!(need_followup, "dirty burst must trigger one follow-up GET_VOLUME");

            // 5) Follow-up GET_VOLUME_ACK (4-byte format) settles final volume and clears in_flight
            let ack2 = 64u32.to_be_bytes();
            let need_followup2 = handle_control_get_volume_ack(ip, 18, &ack2, &r.stats, &tracker, 1_150_000);
            assert_eq!(r.stats.lock().unwrap().volume_now, Some(64));
            assert!(!need_followup2);

            // 6) Unrecognized GET_VOLUME_ACK payload leaves volume_now untouched (no panic/corrupt value)
            let bad_ack = [0x01, 0x02];
            let need_followup3 = handle_control_get_volume_ack(ip, 19, &bad_ack, &r.stats, &tracker, 1_200_000);
            assert_eq!(r.stats.lock().unwrap().volume_now, Some(64));
            assert!(!need_followup3);
        }

        // Verify stats_json backward compatibility and updated volume_now
        let json = session.stats_json();
        assert!(json.contains("\"volume_now\":64"), "{json}");
        assert_eq!(session.live_receiver_volumes().get(&ip), Some(&64));

        // Verify ordinary disconnect preserves externally synced volume_now for reconnect config
        {
            let rs = session.inner.receivers.lock().unwrap();
            rs[0].stats.lock().unwrap().error = Some("simulated drop".into());
        }
        let mut sup = SuperviseState::default();
        sup.step(&session.inner, Instant::now(), |_, _| Err(Error::Protocol("noop".into())));
        let reconnect_cfg = session.inner.resolve_reconnect_config(ip, 0);
        assert_eq!(reconnect_cfg.volume_after_play, Some(64));

        session.inner.stop.store(true, Ordering::Relaxed);
    }

    #[test]
    fn runtime_control_loop_polls_get_volume_on_null_notify_and_updates_stats() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let server = std::thread::spawn(move || {
            let (mut sock, _) = listener.accept().unwrap();
            sock.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
            // Send NOTIFY `volume=null` (no value bytes)
            let mut notify_payload = vec![b"volume".len() as u8];
            notify_payload.extend_from_slice(b"volume");
            Frame::new(c::NOTIFY, 1, notify_payload).write_to(&mut sock).unwrap();
            sock.flush().unwrap();

            // Expect client to send GET_VOLUME (0x000e)
            let req = Frame::read_from(&mut sock).unwrap();
            assert_eq!(req.command, c::GET_VOLUME);
            assert!(req.payload.is_empty());

            // Reply GET_VOLUME_ACK (0x000f) with 5-byte scalar = 77
            Frame::new(c::GET_VOLUME_ACK, req.sequence, vec![0x00, 0x00, 0x00, 0x00, 77])
                .write_to(&mut sock)
                .unwrap();
            sock.flush().unwrap();
            std::thread::sleep(Duration::from_millis(50));
        });

        let client_sock = TcpStream::connect(addr).unwrap();
        client_sock.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
        let mut reader = BufReader::new(client_sock.try_clone().unwrap());
        let mut writer = client_sock;

        let stats = Arc::new(Mutex::new(ReceiverStats {
            ip: "192.0.2.91".into(),
            phase: "streaming".into(),
            volume_now: Some(30),
            ..Default::default()
        }));
        let alive = Arc::new(AtomicBool::new(true));
        let external_takeover = Arc::new(AtomicBool::new(false));
        let tracker = Mutex::new(VolumePollTracker::default());

        // Frame 1: NOTIFY volume=null -> triggers GET_VOLUME
        let f1 = Frame::read_from(&mut reader).unwrap();
        assert_eq!(f1.command, c::NOTIFY);
        let action = handle_control_notify(
            "192.0.2.91".parse().unwrap(),
            &f1.payload,
            &alive,
            &external_takeover,
            &stats,
        );
        assert_eq!(action, ControlNotifyAction::PollVolume);
        assert!(tracker.lock().unwrap().request_poll(now_us()));
        Frame::empty(c::GET_VOLUME, 16).write_to(&mut writer).unwrap();
        writer.flush().unwrap();

        // Frame 2: GET_VOLUME_ACK -> updates stats.volume_now to 77
        let f2 = Frame::read_from(&mut reader).unwrap();
        assert_eq!(f2.command, c::GET_VOLUME_ACK);
        let need_more = handle_control_get_volume_ack(
            "192.0.2.91".parse().unwrap(),
            f2.sequence,
            &f2.payload,
            &stats,
            &tracker,
            now_us(),
        );
        assert!(!need_more);
        assert_eq!(stats.lock().unwrap().volume_now, Some(77));

        server.join().unwrap();
    }
}
