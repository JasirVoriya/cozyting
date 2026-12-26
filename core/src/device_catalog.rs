//! 跨端共享设备发现分类、缓存合并、路由互斥状态机与认证模式解析。
//!
//! 下沉自 Android 客户端 `CastRouteSelection.kt` 与 `AuthModeResolve.kt`，供 Android JNI
//! 与后续 iOS C ABI / SwiftUI 共用同一份业务口径，避免双端重复实现。

use crate::discovery::Speaker;
use crate::frame::DeviceInfoMeta;
use std::collections::{HashMap, HashSet};
use std::net::Ipv4Addr;

pub const DEFAULT_CACHE_LIMIT: usize = 16;

// ---------------------------------------------------------------------------
// 认证模式解析（0=auto, 1=legacy, 2=safety）
// ---------------------------------------------------------------------------

pub fn parse_auth_mode(raw: &str) -> Option<i32> {
    match raw.trim().to_ascii_lowercase().as_str() {
        "auto" => Some(0),
        "legacy" => Some(1),
        "safety" => Some(2),
        _ => None,
    }
}

pub fn coerce_auth_mode(mode: i32) -> i32 {
    mode.clamp(0, 2)
}

pub fn auth_mode_label(mode: i32) -> &'static str {
    match coerce_auth_mode(mode) {
        1 => "legacy",
        2 => "safety",
        _ => "auto",
    }
}

// ---------------------------------------------------------------------------
// 设备模型与协议枚举
// ---------------------------------------------------------------------------

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum DeviceKind {
    ThisDevice,
    Speaker,
    Tv,
}

impl DeviceKind {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::ThisDevice => "THIS_DEVICE",
            Self::Speaker => "SPEAKER",
            Self::Tv => "TV",
        }
    }

    pub fn from_str(raw: &str) -> Self {
        match raw.trim().to_ascii_uppercase().as_str() {
            "THIS_DEVICE" => Self::ThisDevice,
            "TV" => Self::Tv,
            _ => Self::Speaker,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CastProtocol {
    MiPlay,
    Dlna,
    AirPlay,
    GoogleCast,
}

impl CastProtocol {
    pub fn id(self) -> &'static str {
        match self {
            Self::MiPlay => "miplay",
            Self::Dlna => "dlna",
            Self::AirPlay => "airplay",
            Self::GoogleCast => "gcast",
        }
    }

    pub fn wire_name(self) -> &'static str {
        match self {
            Self::MiPlay => "MIPLAY",
            Self::Dlna => "DLNA",
            Self::AirPlay => "AIRPLAY",
            Self::GoogleCast => "GOOGLE_CAST",
        }
    }

    pub fn label_zh(self) -> &'static str {
        match self {
            Self::MiPlay => "MiPlay",
            Self::Dlna => "DLNA",
            Self::AirPlay => "AirPlay",
            Self::GoogleCast => "Google Cast",
        }
    }

    pub fn cast_implemented(self) -> bool {
        matches!(self, Self::MiPlay)
    }

    pub fn from_str(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "miplay" => Some(Self::MiPlay),
            "dlna" => Some(Self::Dlna),
            "airplay" => Some(Self::AirPlay),
            "gcast" | "google_cast" | "googlecast" => Some(Self::GoogleCast),
            _ => None,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Device {
    pub id: String,
    pub name: String,
    pub kind: DeviceKind,
    pub castable: bool,
    pub selected: bool,
    pub detail: String,
    pub protocol: Option<CastProtocol>,
    /// `true` 表示 `name` 来自 TCP 8899 `GET_DEVICE_INFO` 的 `miName`；
    /// `false` 表示来自 mDNS 广播老名字或未区分来源的旧版缓存。
    pub name_from_device_info: bool,
    /// 来自 TCP 8899 `GET_DEVICE_INFO` 的米家房间名（`roomName`）；空串表示未知或未配置，UI 隐藏。
    pub room_name: String,
    /// `true` 表示已完成包含 `roomName` 的只读 8899 `GET_DEVICE_INFO` 查询（即使 `roomName` 为空）；
    /// 旧版缓存缺少该字段时为 `false`，触发升级后首次冷启动补查一次。
    pub room_info_queried: bool,
}

impl Device {
    pub fn this_device(selected: bool) -> Self {
        Self {
            id: "this".into(),
            name: "This device".into(),
            kind: DeviceKind::ThisDevice,
            castable: true,
            selected,
            detail: String::new(),
            protocol: None,
            name_from_device_info: false,
            room_name: String::new(),
            room_info_queried: false,
        }
    }

    pub fn is_cast_sink(&self) -> bool {
        matches!(self.kind, DeviceKind::Speaker | DeviceKind::Tv)
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DiscoveredRow {
    pub device: Device,
    pub advertises_miplay: bool,
    pub service: String,
    pub apps: String,
    pub visible_by_default: bool,
    pub log_line: String,
}

// ---------------------------------------------------------------------------
// 发现行分类、过滤与历史缓存合并
// ---------------------------------------------------------------------------

/// 从名称/型号推断 UI 形态（音箱 vs 电视/显示器）；不影响可投性。
pub fn looks_like_tv(name: &str, model: &str) -> bool {
    let combined = format!("{name} {model}");
    let lower = combined.to_ascii_lowercase();
    lower.contains("tv")
        || combined.contains("电视")
        || lower.contains("g pro")
        || combined.contains("显示器")
        || lower.contains("redmi g")
        || lower.contains("monitor")
}

pub fn classify_discovered(
    ip: &str,
    name: &str,
    model: &str,
    advertises_miplay: bool,
    service: &str,
    apps: &str,
) -> Option<DiscoveredRow> {
    let ip = ip.trim();
    if ip.is_empty() {
        return None;
    }
    let name = if name.trim().is_empty() { ip } else { name.trim() };
    let model = model.trim();
    let service = service.trim();
    let apps = apps.trim();
    let kind = if looks_like_tv(name, model) {
        DeviceKind::Tv
    } else {
        DeviceKind::Speaker
    };
    let is_mi_connect = service.is_empty() || service.to_ascii_lowercase().contains("_mi-connect");
    let castable = advertises_miplay || (kind == DeviceKind::Tv && is_mi_connect);
    // 只展示纯设备名（不再拼接 ` · {model}`），优先用 mDNS name，空时回退 ip。
    let label = if !name.is_empty() {
        name.to_string()
    } else {
        ip.to_string()
    };
    let svc_log = if service.is_empty() { "unknown" } else { service };
    let apps_log = if apps.is_empty() { "none" } else { apps };
    let detail = if castable {
        String::new()
    } else {
        format!("未声明 MiPlay 投送能力（service={svc_log} apps={apps_log}）")
    };
    let device = Device {
        id: ip.to_string(),
        name: label,
        kind,
        castable,
        selected: false,
        detail,
        protocol: if castable { Some(CastProtocol::MiPlay) } else { None },
        name_from_device_info: false,
        room_name: String::new(),
        room_info_queried: false,
    };
    let log_line = format!(
        "discover_row ip={ip} name={name} model={model} advertises_miplay={advertises_miplay} \
         service={svc_log} apps={apps_log} kind={} castable={castable} visible_default={castable}",
        kind.as_str()
    );
    Some(DiscoveredRow {
        device,
        advertises_miplay,
        service: service.to_string(),
        apps: apps.to_string(),
        visible_by_default: castable,
        log_line,
    })
}

/// 将只读 `GET_DEVICE_INFO` 查到的展示元数据（`miName` + `roomName`）应用到发现行；
/// - `meta = None`（连接失败/超时）：保持原状，交由后续缓存合并兜底；
/// - `meta = Some(m)`：标记 `room_info_queried = true`（即使 `roomName` 为空），有非空 `miName` 时更新设备名。
pub fn apply_resolved_device_info(row: &mut DiscoveredRow, meta: Option<&DeviceInfoMeta>) {
    let Some(m) = meta else {
        return;
    };
    row.device.room_info_queried = true;
    if let Some(clean_name) = m.mi_name.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        row.device.name = clean_name.to_string();
        row.device.name_from_device_info = true;
        row.log_line.push_str(&format!(" mi_name={clean_name}"));
    }
    let clean_room = m.room_name.as_deref().map(str::trim).unwrap_or("");
    row.device.room_name = clean_room.to_string();
    if !clean_room.is_empty() {
        row.log_line.push_str(&format!(" room_name={clean_room}"));
    }
}

/// 将只读 `GET_DEVICE_INFO` 查到的 `miName` 应用到发现行；缺失或空白时保留原 mDNS 兜底名。
pub fn apply_resolved_mi_name(row: &mut DiscoveredRow, mi_name: Option<&str>) {
    let Some(clean) = mi_name.map(str::trim).filter(|s| !s.is_empty()) else {
        return;
    };
    row.device.name = clean.to_string();
    row.device.name_from_device_info = true;
    row.log_line.push_str(&format!(" mi_name={clean}"));
}

/// 判断该发现设备在本次扫描中是否需要主动只读查询 8899 `miName`/`roomName`。
///
/// 规则：
/// - 不可投设备不查；
/// - 当前正在投送中的设备跳过（避免干扰活跃会话）；
/// - 音箱与电视/显示器一视同仁，不做形态跳过；
/// - `force_refresh_names=true`（用户手动刷新）时必查；
/// - 否则仅对「未缓存」、「尚未拿到 `miName`」或「旧版缓存未查过 `roomName`」的设备查一次。
pub fn should_query_mi_name(
    device: &Device,
    cached_by_id: &HashMap<&str, &Device>,
    force_refresh_names: bool,
    active_cast_ids: &HashSet<&str>,
) -> bool {
    if !device.is_cast_sink() || !device.castable {
        return false;
    }
    if active_cast_ids.contains(device.id.as_str()) {
        return false;
    }
    if force_refresh_names {
        return true;
    }
    match cached_by_id.get(device.id.as_str()) {
        Some(prev) => {
            !prev.name_from_device_info || !prev.room_info_queried || prev.name.trim().is_empty()
        }
        None => true,
    }
}

/// 手动刷新时挑选「mDNS 本次漏扫、且未处于活跃投送中」的缓存可投设备，用于只读 TCP 8899 探活。
/// 若设备真实在线（例如路由器丢弃 mDNS 组播或手动添加 IP），探活成功后可刷新元数据并保留；
/// 若设备真实离线，探活超时/失败后照常在后续合并阶段淘汰。
pub fn cached_probe_candidates(
    cached: &[Device],
    seen_ids: &HashSet<String>,
    active_cast_ids: &HashSet<&str>,
) -> Vec<(Device, Ipv4Addr)> {
    extract_cacheable_devices(cached, DEFAULT_CACHE_LIMIT)
        .into_iter()
        .filter(|d| !seen_ids.contains(&d.id) && !active_cast_ids.contains(d.id.as_str()))
        .filter_map(|d| {
            let ip = d.id.parse::<Ipv4Addr>().ok()?;
            if ip.is_unspecified() {
                return None;
            }
            Some((d, ip))
        })
        .collect()
}

/// 将只读 TCP 8899 `GET_DEVICE_INFO` 探活命中的缓存设备还原为本轮在线发现行。
pub fn revive_cached_device_from_probe(
    cached_device: &Device,
    meta: &DeviceInfoMeta,
) -> DiscoveredRow {
    let mut device = cached_device.clone();
    device.selected = false;
    device.castable = true;
    if device.protocol.is_none() {
        device.protocol = Some(CastProtocol::MiPlay);
    }
    let mut row = DiscoveredRow {
        log_line: format!("found (8899 probe): {} {}", device.id, device.name),
        device,
        advertises_miplay: true,
        service: "tcp-8899-probe".to_string(),
        apps: "[5]".to_string(),
        visible_by_default: true,
    };
    apply_resolved_device_info(&mut row, Some(meta));
    row
}

pub fn from_speaker(ip: Ipv4Addr, speaker: &Speaker) -> DiscoveredRow {
    let ip_s = ip.to_string();
    let name = speaker.display_name();
    let model = speaker.model().unwrap_or_default();
    classify_discovered(
        &ip_s,
        &name,
        &model,
        speaker.advertises_miplay(),
        speaker.service_type(),
        speaker.apps_raw(),
    )
    .expect("valid Ipv4Addr always produces a DiscoveredRow")
}

/// 解析 6 列发现 TSV：`ip\tname\tmodel\tadvertises_miplay\tservice\tapps`。
pub fn parse_discovered_line(line: &str) -> Option<DiscoveredRow> {
    let trimmed = line.trim_start();
    if trimmed.is_empty() || trimmed.starts_with("ERROR") {
        return None;
    }
    let parts: Vec<&str> = line.split('\t').collect();
    let ip = parts.first().copied().unwrap_or("").trim();
    if ip.is_empty() {
        return None;
    }
    let name = parts.get(1).copied().unwrap_or(ip);
    let model = parts.get(2).copied().unwrap_or("");
    let advertises_miplay = parts.get(3).copied().unwrap_or("1").trim() == "1";
    let service = parts.get(4).copied().unwrap_or("");
    let apps = parts.get(5).copied().unwrap_or("");
    classify_discovered(ip, name, model, advertises_miplay, service, apps)
}

pub fn filter_visible_devices(devices: &[Device], show_all: bool) -> Vec<Device> {
    if show_all {
        return devices.to_vec();
    }
    devices
        .iter()
        .filter(|d| d.kind == DeviceKind::ThisDevice || d.castable || d.protocol.is_some())
        .cloned()
        .collect()
}

pub fn extract_cacheable_devices(devices: &[Device], limit: usize) -> Vec<Device> {
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    for d in devices {
        if !d.is_cast_sink() || !d.castable {
            continue;
        }
        if seen.insert(d.id.clone()) {
            let mut copy = d.clone();
            copy.selected = false;
            out.push(copy);
            if out.len() >= limit {
                break;
            }
        }
    }
    out
}

pub fn merge_cached_and_discovered(cached: &[Device], discovered: &[Device]) -> Vec<Device> {
    merge_cached_and_discovered_with_options(cached, discovered, true, &HashSet::new())
}

/// 合并历史缓存与本次扫描到的设备列表：
/// - 对于本次扫到的设备：若本次未查到 `miName`/`roomName`（如超时或投送中跳过），沿用缓存中已确认的展示元数据；
/// - `retain_offline_cached == true`（冷启动/后台自动扫描）：保留本次未扫到的历史缓存可投设备，防止瞬时丢包闪隐；
/// - `retain_offline_cached == false`（用户手动刷新）：仅保留本次真实扫到的在线设备，以及仍处于 `active_cast_ids`
///   活跃投送中的缓存设备，避免已断电/离线设备长期滞留在列表与缓存中。
pub fn merge_cached_and_discovered_with_options(
    cached: &[Device],
    discovered: &[Device],
    retain_offline_cached: bool,
    active_cast_ids: &HashSet<&str>,
) -> Vec<Device> {
    let cached_by_id: HashMap<&str, &Device> = cached
        .iter()
        .filter(|d| d.kind != DeviceKind::ThisDevice)
        .map(|d| (d.id.as_str(), d))
        .collect();
    let mut merged: Vec<Device> = discovered
        .iter()
        .filter(|d| d.kind != DeviceKind::ThisDevice)
        .map(|d| {
            let mut copy = d.clone();
            // 若本次未拿到 `miName`（如超时/跳过），保留缓存中已确认的 `miName`，
            // 不被 mDNS 老名字反向覆盖；若缓存是旧格式（name_from_device_info=false）则使用本次新名。
            if let Some(prev) = cached_by_id.get(copy.id.as_str()) {
                if !copy.name_from_device_info
                    && prev.name_from_device_info
                    && !prev.name.trim().is_empty()
                {
                    copy.name = prev.name.clone();
                    copy.name_from_device_info = true;
                }
                if !copy.room_info_queried && prev.room_info_queried {
                    copy.room_name = prev.room_name.clone();
                    copy.room_info_queried = true;
                }
            }
            copy
        })
        .collect();
    let fresh_ids: HashSet<String> = merged.iter().map(|d| d.id.clone()).collect();
    for d in extract_cacheable_devices(cached, DEFAULT_CACHE_LIMIT) {
        if !fresh_ids.contains(&d.id)
            && (retain_offline_cached || active_cast_ids.contains(d.id.as_str()))
        {
            merged.push(d);
        }
    }
    merged
}

// ---------------------------------------------------------------------------
// 路由互斥状态机（This device ↔ 多选音箱/电视）
// ---------------------------------------------------------------------------

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RouteState {
    pub this_device_selected: bool,
    pub selected_speaker_ids: Vec<String>,
    pub devices: Vec<Device>,
}

impl RouteState {
    pub fn casting(&self) -> bool {
        !self.selected_speaker_ids.is_empty()
    }

    pub fn initial(devices: Vec<Device>) -> Self {
        let mut has_this = false;
        let mut normalized: Vec<Device> = devices
            .into_iter()
            .map(|mut d| {
                if d.kind == DeviceKind::ThisDevice {
                    has_this = true;
                    d.selected = true;
                    d.castable = true;
                    d.protocol = None;
                } else {
                    d.selected = false;
                }
                d
            })
            .collect();
        if !has_this {
            normalized.insert(0, Device::this_device(true));
        }
        Self {
            this_device_selected: true,
            selected_speaker_ids: Vec::new(),
            devices: normalized,
        }
    }

    pub fn select_this_device(&self) -> RouteTransition {
        let was_casting = self.casting();
        let devices = self
            .devices
            .iter()
            .map(|d| {
                let mut copy = d.clone();
                copy.selected = d.kind == DeviceKind::ThisDevice;
                copy
            })
            .collect();
        let next = Self {
            this_device_selected: true,
            selected_speaker_ids: Vec::new(),
            devices,
        };
        let effects = if was_casting {
            vec![RouteEffect::StopCastToThisDevice]
        } else {
            Vec::new()
        };
        RouteTransition { state: next, effects }
    }

    pub fn set_speaker_checked(&self, speaker_id: &str, want_selected: bool) -> RouteTransition {
        let Some(target) = self.devices.iter().find(|d| d.id == speaker_id) else {
            return RouteTransition { state: self.clone(), effects: Vec::new() };
        };
        if !target.is_cast_sink() {
            return RouteTransition {
                state: self.clone(),
                effects: vec![RouteEffect::RejectNonCastable {
                    id: speaker_id.to_string(),
                    reason: "不是可投送接收端".into(),
                    reason_code: Some("not_cast_sink".into()),
                    protocol_label: None,
                }],
            };
        }
        if !target.castable {
            let unsupported_proto = target.protocol.filter(|p| !p.cast_implemented());
            let (reason, reason_code, protocol_label) = if !target.detail.trim().is_empty() {
                (
                    target.detail.clone(),
                    Some(
                        if unsupported_proto.is_some() {
                            "protocol_unsupported"
                        } else {
                            "not_castable"
                        }
                        .to_string(),
                    ),
                    unsupported_proto.map(|p| p.label_zh().to_string()),
                )
            } else if let Some(proto) = unsupported_proto {
                (
                    format!("{} 协议尚未在本 App 实现，不能假装投送成功", proto.label_zh()),
                    Some("protocol_unsupported".into()),
                    Some(proto.label_zh().into()),
                )
            } else {
                (
                    "设备不可投送".into(),
                    Some("not_castable".into()),
                    None,
                )
            };
            return RouteTransition {
                state: self.clone(),
                effects: vec![RouteEffect::RejectNonCastable {
                    id: speaker_id.to_string(),
                    reason,
                    reason_code,
                    protocol_label,
                }],
            };
        }
        if let Some(proto) = target.protocol.filter(|p| !p.cast_implemented()) {
            return RouteTransition {
                state: self.clone(),
                effects: vec![RouteEffect::RejectNonCastable {
                    id: speaker_id.to_string(),
                    reason: format!("{} 协议尚未实现，不能假装投送成功", proto.label_zh()),
                    reason_code: Some("protocol_unsupported".into()),
                    protocol_label: Some(proto.label_zh().into()),
                }],
            };
        }
        let currently_selected = self.selected_speaker_ids.iter().any(|id| id == speaker_id);
        if want_selected == currently_selected {
            return RouteTransition { state: self.clone(), effects: Vec::new() };
        }
        let mut next_selected = self.selected_speaker_ids.clone();
        if want_selected {
            next_selected.push(speaker_id.to_string());
        } else {
            next_selected.retain(|id| id != speaker_id);
        }
        if next_selected.is_empty() {
            return self.select_this_device();
        }
        let devices = self
            .devices
            .iter()
            .map(|d| {
                let mut copy = d.clone();
                if d.kind == DeviceKind::ThisDevice {
                    copy.selected = false;
                } else if d.is_cast_sink() {
                    copy.selected = next_selected.iter().any(|id| id == &d.id);
                }
                copy
            })
            .collect();
        let effects = if !self.casting() && want_selected {
            vec![RouteEffect::StartCast { speaker_ids: next_selected.clone() }]
        } else if self.casting() && want_selected {
            vec![RouteEffect::AddSpeaker { id: speaker_id.to_string() }]
        } else if self.casting() && !want_selected {
            vec![RouteEffect::RemoveSpeaker { id: speaker_id.to_string() }]
        } else {
            Vec::new()
        };
        RouteTransition {
            state: Self {
                this_device_selected: false,
                selected_speaker_ids: next_selected,
                devices,
            },
            effects,
        }
    }

    pub fn merge_discovered(&self, discovered: &[Device]) -> Self {
        let mut this_dev = self
            .devices
            .iter()
            .find(|d| d.kind == DeviceKind::ThisDevice)
            .cloned()
            .unwrap_or_else(|| Device::this_device(self.this_device_selected));
        let mut others: Vec<Device> = discovered
            .iter()
            .filter(|d| d.kind != DeviceKind::ThisDevice)
            .map(|d| {
                let mut copy = d.clone();
                copy.selected =
                    d.is_cast_sink() && d.castable && self.selected_speaker_ids.iter().any(|id| id == &d.id);
                copy
            })
            .collect();
        let still_selected: Vec<String> = others
            .iter()
            .filter(|d| d.selected)
            .map(|d| d.id.clone())
            .collect();
        let this_selected = still_selected.is_empty();
        this_dev.selected = this_selected;
        this_dev.protocol = None;
        let mut devices = Vec::with_capacity(1 + others.len());
        devices.push(this_dev);
        devices.append(&mut others);
        Self {
            this_device_selected: this_selected,
            selected_speaker_ids: still_selected,
            devices,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum RouteEffect {
    StopCastToThisDevice,
    StartCast { speaker_ids: Vec<String> },
    AddSpeaker { id: String },
    RemoveSpeaker { id: String },
    RejectNonCastable {
        id: String,
        reason: String,
        reason_code: Option<String>,
        protocol_label: Option<String>,
    },
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RouteTransition {
    pub state: RouteState,
    pub effects: Vec<RouteEffect>,
}

// ---------------------------------------------------------------------------
// 零外部依赖 JSON 编解码（供 Android JNI 与 iOS C ABI 共享结构化契约）
// ---------------------------------------------------------------------------

pub(crate) fn json_escape(s: &str) -> String {
    let mut o = String::with_capacity(s.len() + 2);
    o.push('"');
    for ch in s.chars() {
        match ch {
            '"' => o.push_str("\\\""),
            '\\' => o.push_str("\\\\"),
            '\n' => o.push_str("\\n"),
            '\r' => o.push_str("\\r"),
            '\t' => o.push_str("\\t"),
            c if (c as u32) < 0x20 => o.push_str(&format!("\\u{:04x}", c as u32)),
            c => o.push(c),
        }
    }
    o.push('"');
    o
}

pub fn device_to_json(d: &Device) -> String {
    let proto = d
        .protocol
        .map(|p| json_escape(p.wire_name()))
        .unwrap_or_else(|| "null".into());
    format!(
        "{{\"id\":{},\"name\":{},\"kind\":{},\"castable\":{},\"selected\":{},\"detail\":{},\"protocol\":{},\"name_from_device_info\":{},\"room_name\":{},\"room_info_queried\":{}}}",
        json_escape(&d.id),
        json_escape(&d.name),
        json_escape(d.kind.as_str()),
        d.castable,
        d.selected,
        json_escape(&d.detail),
        proto,
        d.name_from_device_info,
        json_escape(&d.room_name),
        d.room_info_queried,
    )
}

pub fn devices_to_json(devices: &[Device]) -> String {
    let items: Vec<String> = devices.iter().map(device_to_json).collect();
    format!("[{}]", items.join(","))
}

pub fn discovered_result_to_json(
    fresh: &[DiscoveredRow],
    merged: &[Device],
    cacheable: &[Device],
) -> String {
    let castable_count = fresh.iter().filter(|r| r.device.castable).count();
    let hidden_count = fresh.len().saturating_sub(castable_count);
    let rows_json: Vec<String> = fresh
        .iter()
        .map(|r| {
            format!(
                "{{\"device\":{},\"advertises_miplay\":{},\"service\":{},\"apps\":{},\"visible_by_default\":{},\"log_line\":{}}}",
                device_to_json(&r.device),
                r.advertises_miplay,
                json_escape(&r.service),
                json_escape(&r.apps),
                r.visible_by_default,
                json_escape(&r.log_line),
            )
        })
        .collect();
    format!(
        "{{\"fresh_count\":{},\"castable_count\":{},\"hidden_count\":{},\"rows\":[{}],\"merged\":{},\"cacheable\":{}}}",
        fresh.len(),
        castable_count,
        hidden_count,
        rows_json.join(","),
        devices_to_json(merged),
        devices_to_json(cacheable),
    )
}

pub fn route_state_to_json(state: &RouteState) -> String {
    let sel: Vec<String> = state.selected_speaker_ids.iter().map(|s| json_escape(s)).collect();
    format!(
        "{{\"this_device_selected\":{},\"casting\":{},\"selected_speaker_ids\":[{}],\"devices\":{}}}",
        state.this_device_selected,
        state.casting(),
        sel.join(","),
        devices_to_json(&state.devices),
    )
}

pub fn route_transition_to_json(t: &RouteTransition) -> String {
    let effects: Vec<String> = t
        .effects
        .iter()
        .map(|e| match e {
            RouteEffect::StopCastToThisDevice => "{\"type\":\"stop_cast_to_this_device\"}".into(),
            RouteEffect::StartCast { speaker_ids } => {
                let ids: Vec<String> = speaker_ids.iter().map(|s| json_escape(s)).collect();
                format!("{{\"type\":\"start_cast\",\"speaker_ids\":[{}]}}", ids.join(","))
            }
            RouteEffect::AddSpeaker { id } => {
                format!("{{\"type\":\"add_speaker\",\"id\":{}}}", json_escape(id))
            }
            RouteEffect::RemoveSpeaker { id } => {
                format!("{{\"type\":\"remove_speaker\",\"id\":{}}}", json_escape(id))
            }
            RouteEffect::RejectNonCastable {
                id,
                reason,
                reason_code,
                protocol_label,
            } => {
                let mut json = format!(
                    "{{\"type\":\"reject_non_castable\",\"id\":{},\"reason\":{}",
                    json_escape(id),
                    json_escape(reason),
                );
                if let Some(code) = reason_code {
                    json.push_str(&format!(",\"reason_code\":{}", json_escape(code)));
                }
                if let Some(label) = protocol_label {
                    json.push_str(&format!(",\"protocol_label\":{}", json_escape(label)));
                }
                json.push('}');
                json
            }
        })
        .collect();
    format!(
        "{{\"state\":{},\"effects\":[{}]}}",
        route_state_to_json(&t.state),
        effects.join(","),
    )
}

/// 从缓存 JSON 数组解析 `Vec<Device>`（兼容 Android `PrefsDiscoveredDeviceStore` 与未来 iOS `UserDefaults` 格式）。
/// 解析容错：损坏条目跳过，不 panic。
pub fn parse_devices_json(raw: &str) -> Vec<Device> {
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    for obj in split_top_level_json_objects(raw) {
        let id = json_field_str(&obj, "id").unwrap_or_default().trim().to_string();
        if id.is_empty() || !seen.insert(id.clone()) {
            continue;
        }
        let name = json_field_str(&obj, "name")
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| id.clone());
        let kind = json_field_str(&obj, "kind")
            .map(|k| DeviceKind::from_str(&k))
            .unwrap_or(DeviceKind::Speaker);
        let castable = json_field_bool(&obj, "castable").unwrap_or(true);
        let selected = json_field_bool(&obj, "selected").unwrap_or(false);
        let detail = json_field_str(&obj, "detail").unwrap_or_default();
        let name_from_device_info = json_field_bool(&obj, "name_from_device_info").unwrap_or(false);
        let room_name = json_field_str(&obj, "room_name")
            .map(|s| s.trim().to_string())
            .unwrap_or_default();
        let room_info_queried =
            json_field_bool(&obj, "room_info_queried").unwrap_or_else(|| !room_name.is_empty());
        let protocol = if kind == DeviceKind::ThisDevice {
            None
        } else {
            match json_field_str(&obj, "protocol") {
                Some(p) if !p.is_empty() => CastProtocol::from_str(&p),
                Some(_) => Some(CastProtocol::MiPlay),
                None => {
                    // 兼容旧版缓存：若字段显式为 null 则 None，缺字段时对可投设备默认 MiPlay
                    if obj.contains("\"protocol\":null") || obj.contains("\"protocol\": null") {
                        None
                    } else if castable {
                        Some(CastProtocol::MiPlay)
                    } else {
                        None
                    }
                }
            }
        };
        out.push(Device {
            id,
            name,
            kind,
            castable,
            selected,
            detail,
            protocol,
            name_from_device_info,
            room_name,
            room_info_queried,
        });
    }
    out
}

/// 跨端 JSON 路由状态机入口：
/// `devices_json`: 当前设备列表 JSON 数组（含/不含 `this` 均可，含 `selected` 状态）
/// `action`: `"select_this"` | `"check"` | `"uncheck"` | `"merge_discovered"`
/// `target`: `check`/`uncheck` 时为设备 id；`merge_discovered` 时为新发现设备 JSON 数组
pub fn route_apply_json(devices_json: &str, action: &str, target: &str) -> String {
    let parsed = parse_devices_json(devices_json);
    let mut state = RouteState::initial(parsed.clone());
    // 保留调用方传入的已选状态
    let selected_ids: Vec<String> = parsed
        .iter()
        .filter(|d| d.is_cast_sink() && d.castable && d.selected)
        .map(|d| d.id.clone())
        .collect();
    if !selected_ids.is_empty() {
        state.this_device_selected = false;
        state.selected_speaker_ids = selected_ids.clone();
        for d in &mut state.devices {
            if d.kind == DeviceKind::ThisDevice {
                d.selected = false;
            } else {
                d.selected = selected_ids.iter().any(|id| id == &d.id);
            }
        }
    }
    let transition = match action.trim().to_ascii_lowercase().as_str() {
        "select_this" => state.select_this_device(),
        "check" => state.set_speaker_checked(target.trim(), true),
        "uncheck" => state.set_speaker_checked(target.trim(), false),
        "merge_discovered" => {
            let discovered = parse_devices_json(target);
            RouteTransition {
                state: state.merge_discovered(&discovered),
                effects: Vec::new(),
            }
        }
        _ => RouteTransition { state, effects: Vec::new() },
    };
    route_transition_to_json(&transition)
}

fn split_top_level_json_objects(raw: &str) -> Vec<String> {
    let mut objects = Vec::new();
    let mut depth = 0usize;
    let mut in_str = false;
    let mut escape = false;
    let mut start: Option<usize> = None;
    for (idx, ch) in raw.char_indices() {
        if in_str {
            if escape {
                escape = false;
            } else if ch == '\\' {
                escape = true;
            } else if ch == '"' {
                in_str = false;
            }
            continue;
        }
        match ch {
            '"' => in_str = true,
            '{' => {
                if depth == 0 {
                    start = Some(idx);
                }
                depth += 1;
            }
            '}' => {
                if depth > 0 {
                    depth -= 1;
                    if depth == 0 {
                        if let Some(s) = start.take() {
                            objects.push(raw[s..=idx].to_string());
                        }
                    }
                }
            }
            _ => {}
        }
    }
    objects
}

fn find_json_field_value_start(obj: &str, key: &str) -> Option<usize> {
    let needle = format!("\"{key}\"");
    let mut search_from = 0usize;
    while let Some(rel) = obj[search_from..].find(&needle) {
        let after_key = search_from + rel + needle.len();
        let rest = &obj[after_key..];
        let trimmed_len = rest.len() - rest.trim_start().len();
        let colon_pos = after_key + trimmed_len;
        if obj.as_bytes().get(colon_pos) == Some(&b':') {
            let val_rest = &obj[colon_pos + 1..];
            let ws = val_rest.len() - val_rest.trim_start().len();
            return Some(colon_pos + 1 + ws);
        }
        search_from = after_key;
    }
    None
}

fn json_field_str(obj: &str, key: &str) -> Option<String> {
    let start = find_json_field_value_start(obj, key)?;
    let bytes = obj.as_bytes();
    if *bytes.get(start)? != b'"' {
        return None;
    }
    let mut out = String::new();
    let mut chars = obj[start + 1..].chars();
    while let Some(ch) = chars.next() {
        match ch {
            '"' => return Some(out),
            '\\' => {
                let esc = chars.next()?;
                match esc {
                    '"' => out.push('"'),
                    '\\' => out.push('\\'),
                    '/' => out.push('/'),
                    'n' => out.push('\n'),
                    'r' => out.push('\r'),
                    't' => out.push('\t'),
                    'u' => {
                        let hex: String = chars.by_ref().take(4).collect();
                        if let Ok(code) = u32::from_str_radix(&hex, 16) {
                            if let Some(c) = char::from_u32(code) {
                                out.push(c);
                            }
                        }
                    }
                    other => out.push(other),
                }
            }
            c => out.push(c),
        }
    }
    None
}

fn json_field_bool(obj: &str, key: &str) -> Option<bool> {
    let start = find_json_field_value_start(obj, key)?;
    let rest = &obj[start..];
    if rest.starts_with("true") {
        Some(true)
    } else if rest.starts_with("false") {
        Some(false)
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn seed() -> RouteState {
        RouteState::initial(vec![
            Device::this_device(true),
            Device {
                id: "s1".into(),
                name: "Sound Pro".into(),
                kind: DeviceKind::Speaker,
                castable: true,
                selected: false,
                detail: String::new(),
                protocol: Some(CastProtocol::MiPlay),
                name_from_device_info: true,
                room_name: "客厅".into(),
                room_info_queried: true,
            },
            Device {
                id: "s2".into(),
                name: "Bedroom Speaker".into(),
                kind: DeviceKind::Speaker,
                castable: true,
                selected: false,
                detail: String::new(),
                protocol: Some(CastProtocol::MiPlay),
                name_from_device_info: false,
                room_name: String::new(),
                room_info_queried: false,
            },
            Device {
                id: "tv".into(),
                name: "Living Room REDMI G Pro 27U".into(),
                kind: DeviceKind::Tv,
                castable: true,
                selected: false,
                detail: String::new(),
                protocol: Some(CastProtocol::MiPlay),
                name_from_device_info: false,
                room_name: String::new(),
                room_info_queried: false,
            },
        ])
    }

    #[test]
    fn auth_mode_parse_and_coerce() {
        assert_eq!(parse_auth_mode("auto"), Some(0));
        assert_eq!(parse_auth_mode("LEGACY"), Some(1));
        assert_eq!(parse_auth_mode(" safety "), Some(2));
        assert_eq!(parse_auth_mode("unknown"), None);
        assert_eq!(coerce_auth_mode(-1), 0);
        assert_eq!(coerce_auth_mode(99), 2);
        assert_eq!(auth_mode_label(0), "auto");
        assert_eq!(auth_mode_label(1), "legacy");
        assert_eq!(auth_mode_label(2), "safety");
    }

    #[test]
    fn route_multi_select_and_fallback_to_this_device() {
        let s0 = seed();
        assert!(s0.this_device_selected);
        let t1 = s0.set_speaker_checked("s1", true);
        assert!(!t1.state.this_device_selected);
        assert_eq!(t1.state.selected_speaker_ids, vec!["s1"]);
        assert_eq!(t1.effects, vec![RouteEffect::StartCast { speaker_ids: vec!["s1".into()] }]);

        let t2 = t1.state.set_speaker_checked("tv", true);
        assert_eq!(t2.state.selected_speaker_ids, vec!["s1", "tv"]);
        assert_eq!(t2.effects, vec![RouteEffect::AddSpeaker { id: "tv".into() }]);

        let t3 = t2.state.set_speaker_checked("s1", false);
        assert_eq!(t3.state.selected_speaker_ids, vec!["tv"]);
        assert_eq!(t3.effects, vec![RouteEffect::RemoveSpeaker { id: "s1".into() }]);

        let t4 = t3.state.set_speaker_checked("tv", false);
        assert!(t4.state.this_device_selected);
        assert!(t4.state.selected_speaker_ids.is_empty());
        assert_eq!(t4.effects, vec![RouteEffect::StopCastToThisDevice]);
    }

    #[test]
    fn non_miplay_lyra_hidden_by_default_and_rejected() {
        let row = parse_discovered_line("192.0.2.182\tA1B2C3D4\tA1B2C3D4\t0\t_lyra-mdns._udp.local\t")
            .expect("row");
        assert!(!row.device.castable);
        assert_eq!(row.device.protocol, None);
        assert!(!row.visible_by_default);

        let st = RouteState::initial(vec![Device::this_device(true), row.device.clone()]);
        assert_eq!(filter_visible_devices(&st.devices, false).len(), 1);
        assert_eq!(filter_visible_devices(&st.devices, true).len(), 2);

        let rej = st.set_speaker_checked("192.0.2.182", true);
        assert!(matches!(rej.effects.as_slice(), [RouteEffect::RejectNonCastable { .. }]));
    }

    #[test]
    fn legitimate_tv_and_hex_miplay_speaker_visible_and_castable() {
        let tv = parse_discovered_line("192.0.2.50\tLiving Room TV\tLiving Room TV\t0\t_mi-connect._udp.local\t")
            .expect("tv");
        assert_eq!(tv.device.kind, DeviceKind::Tv);
        assert!(tv.device.castable);
        assert_eq!(tv.device.protocol, Some(CastProtocol::MiPlay));
        assert_eq!(tv.device.name, "Living Room TV");

        let mut spk = parse_discovered_line("192.0.2.34\tA1B2C3D4\tL17A\t1\t_mi-connect._udp.local\t[5]")
            .expect("spk");
        assert!(spk.device.castable);
        // 仅展示纯名字，不再拼接 ` · L17A`
        assert_eq!(spk.device.name, "A1B2C3D4");
        assert!(!spk.device.name_from_device_info);

        apply_resolved_device_info(
            &mut spk,
            Some(&DeviceInfoMeta {
                mi_name: Some("Sound Pro-0001".into()),
                room_name: Some("客厅".into()),
            }),
        );
        assert_eq!(spk.device.name, "Sound Pro-0001");
        assert!(spk.device.name_from_device_info);
        assert_eq!(spk.device.room_name, "客厅");
        assert!(spk.device.room_info_queried);
    }

    #[test]
    fn cache_merge_preserves_mi_name_and_room_name_on_fallback_and_cleans_legacy_cache() {
        let cached = vec![
            Device {
                id: "192.0.2.34".into(),
                name: "Sound Pro-0001".into(),
                kind: DeviceKind::Speaker,
                castable: true,
                selected: false,
                detail: String::new(),
                protocol: Some(CastProtocol::MiPlay),
                name_from_device_info: true,
                room_name: "客厅".into(),
                room_info_queried: true,
            },
            Device {
                id: "192.0.2.35".into(),
                name: "Speaker B · LX06".into(),
                kind: DeviceKind::Speaker,
                castable: true,
                selected: false,
                detail: String::new(),
                protocol: Some(CastProtocol::MiPlay),
                name_from_device_info: false,
                room_name: String::new(),
                room_info_queried: false,
            },
            Device {
                id: "192.0.2.36".into(),
                name: "Offline Speaker".into(),
                kind: DeviceKind::Speaker,
                castable: true,
                selected: false,
                detail: String::new(),
                protocol: Some(CastProtocol::MiPlay),
                name_from_device_info: true,
                room_name: "书房".into(),
                room_info_queried: true,
            },
        ];
        let json = devices_to_json(&cached);
        let parsed = parse_devices_json(&json);
        assert_eq!(parsed, cached);

        // 本次扫描：.34 查 8899 超时退回 mDNS 老名字；.35 也只拿到纯 mDNS 名
        let fresh = vec![
            Device {
                id: "192.0.2.34".into(),
                name: "小爱音箱-0001".into(),
                kind: DeviceKind::Speaker,
                castable: true,
                selected: false,
                detail: String::new(),
                protocol: Some(CastProtocol::MiPlay),
                name_from_device_info: false,
                room_name: String::new(),
                room_info_queried: false,
            },
            Device {
                id: "192.0.2.35".into(),
                name: "小爱音箱-0002".into(),
                kind: DeviceKind::Speaker,
                castable: true,
                selected: false,
                detail: String::new(),
                protocol: Some(CastProtocol::MiPlay),
                name_from_device_info: false,
                room_name: String::new(),
                room_info_queried: false,
            },
        ];
        let merged = merge_cached_and_discovered(&parsed, &fresh);
        assert_eq!(merged.len(), 3);
        // .34 保留已确认的 miName 与 room_name，不被 mDNS 老名字反向覆写
        assert_eq!(merged[0].id, "192.0.2.34");
        assert_eq!(merged[0].name, "Sound Pro-0001");
        assert!(merged[0].name_from_device_info);
        assert_eq!(merged[0].room_name, "客厅");
        assert!(merged[0].room_info_queried);
        // .35 旧缓存非 miName（带 ` · LX06`）会被洗成新的纯名字
        assert_eq!(merged[1].id, "192.0.2.35");
        assert_eq!(merged[1].name, "小爱音箱-0002");
        assert!(!merged[1].name_from_device_info);
        // .36 未在线，保留历史缓存（含房间名）
        assert_eq!(merged[2].id, "192.0.2.36");
        assert_eq!(merged[2].name, "Offline Speaker");
        assert_eq!(merged[2].room_name, "书房");

        // 手动刷新查到房间被清空（room_info_queried=true, room_name=""）时不回填旧房间名
        let fresh_cleared = vec![Device {
            id: "192.0.2.34".into(),
            name: "Sound Pro-0001".into(),
            kind: DeviceKind::Speaker,
            castable: true,
            selected: false,
            detail: String::new(),
            protocol: Some(CastProtocol::MiPlay),
            name_from_device_info: true,
            room_name: String::new(),
            room_info_queried: true,
        }];
        let merged_cleared = merge_cached_and_discovered(&parsed, &fresh_cleared);
        assert_eq!(merged_cleared[0].room_name, "");
        assert!(merged_cleared[0].room_info_queried);
    }

    #[test]
    fn should_query_mi_name_treats_tv_and_speaker_equally_and_upgrades_legacy_cache() {
        let spk = Device {
            id: "192.0.2.34".into(),
            name: "小爱音箱-0001".into(),
            kind: DeviceKind::Speaker,
            castable: true,
            selected: false,
            detail: String::new(),
            protocol: Some(CastProtocol::MiPlay),
            name_from_device_info: false,
            room_name: String::new(),
            room_info_queried: false,
        };
        let tv = Device {
            id: "192.0.2.50".into(),
            name: "客厅显示器".into(),
            kind: DeviceKind::Tv,
            castable: true,
            selected: false,
            detail: String::new(),
            protocol: Some(CastProtocol::MiPlay),
            name_from_device_info: false,
            room_name: String::new(),
            room_info_queried: false,
        };
        let cached_mi_and_room = Device {
            name: "Sound Pro-0001".into(),
            name_from_device_info: true,
            room_name: String::new(),
            room_info_queried: true,
            ..spk.clone()
        };
        let mut cached_by_id = HashMap::new();
        cached_by_id.insert(cached_mi_and_room.id.as_str(), &cached_mi_and_room);
        let active: HashSet<&str> = HashSet::new();

        // 冷启动：已有 miName 且已查过 roomName 的音箱（即便房间为空）不重复查；无缓存的电视同样需要查
        assert!(!should_query_mi_name(&spk, &cached_by_id, false, &active));
        assert!(should_query_mi_name(&tv, &cached_by_id, false, &active));

        // 升级兼容：旧缓存仅有 name_from_device_info=true 但未查过 roomName → 冷启动自动补查一次
        let legacy_cached = Device {
            name: "Sound Pro-0001".into(),
            name_from_device_info: true,
            room_name: String::new(),
            room_info_queried: false,
            ..spk.clone()
        };
        let mut legacy_map = HashMap::new();
        legacy_map.insert(legacy_cached.id.as_str(), &legacy_cached);
        assert!(should_query_mi_name(&spk, &legacy_map, false, &active));

        // 手动刷新：已缓存的音箱也重新查
        assert!(should_query_mi_name(&spk, &cached_by_id, true, &active));

        // 正在投送中的设备即使手动刷新也跳过，避免干扰活跃会话
        let mut active_with_spk = HashSet::new();
        active_with_spk.insert("192.0.2.34");
        assert!(!should_query_mi_name(&spk, &cached_by_id, true, &active_with_spk));
    }

    #[test]
    fn route_apply_json_drives_check_and_uncheck() {
        let initial_json = devices_to_json(&seed().devices);
        let after_check = route_apply_json(&initial_json, "check", "s1");
        assert!(after_check.contains("\"this_device_selected\":false"));
        assert!(after_check.contains("\"type\":\"start_cast\""));
        assert!(after_check.contains("\"speaker_ids\":[\"s1\"]"));
    }

    #[test]
    fn manual_refresh_evicts_offline_cached_devices_but_keeps_active_casting_and_metadata() {
        let online_cached = Device {
            id: "192.0.2.34".into(),
            name: "客厅小米音箱".into(),
            kind: DeviceKind::Speaker,
            castable: true,
            selected: false,
            detail: String::new(),
            protocol: Some(CastProtocol::MiPlay),
            name_from_device_info: true,
            room_name: "客厅".into(),
            room_info_queried: true,
        };
        let offline_cached = Device {
            id: "192.0.2.234".into(),
            name: "卧室小爱音箱Pro".into(),
            kind: DeviceKind::Speaker,
            castable: true,
            selected: false,
            detail: String::new(),
            protocol: Some(CastProtocol::MiPlay),
            name_from_device_info: true,
            room_name: "卧室".into(),
            room_info_queried: true,
        };
        let casting_cached = Device {
            id: "192.0.2.88".into(),
            name: "书房音箱".into(),
            kind: DeviceKind::Speaker,
            castable: true,
            selected: false,
            detail: String::new(),
            protocol: Some(CastProtocol::MiPlay),
            name_from_device_info: true,
            room_name: "书房".into(),
            room_info_queried: true,
        };
        let cached = vec![online_cached, offline_cached, casting_cached];
        // 本次扫描只扫到了 192.0.2.34（且 8899 查名未命中，需继承缓存里的 miName/roomName）
        let fresh = vec![Device {
            id: "192.0.2.34".into(),
            name: "L17A-0001".into(),
            kind: DeviceKind::Speaker,
            castable: true,
            selected: false,
            detail: String::new(),
            protocol: Some(CastProtocol::MiPlay),
            name_from_device_info: false,
            room_name: String::new(),
            room_info_queried: false,
        }];
        let active: HashSet<&str> = HashSet::from(["192.0.2.88"]);

        // 后台自动扫描（retain_offline_cached=true）：保留全部缓存设备
        let auto_merged = merge_cached_and_discovered_with_options(&cached, &fresh, true, &active);
        assert_eq!(auto_merged.len(), 3);

        // 用户手动刷新（retain_offline_cached=false）：淘汰离线缓存 192.0.2.234，保留在线 192.0.2.34（继承自定义名/房间）与投送中 192.0.2.88
        let manual_merged = merge_cached_and_discovered_with_options(&cached, &fresh, false, &active);
        let ids: Vec<&str> = manual_merged.iter().map(|d| d.id.as_str()).collect();
        assert_eq!(ids, vec!["192.0.2.34", "192.0.2.88"]);
        assert_eq!(manual_merged[0].name, "客厅小米音箱");
        assert_eq!(manual_merged[0].room_name, "客厅");
    }

    #[test]
    fn reject_non_castable_emits_structured_reason_code_and_protocol_label() {
        let state = RouteState::initial(vec![
            Device::this_device(true),
            Device {
                id: "192.0.2.70".into(),
                name: "DLNA Speaker".into(),
                kind: DeviceKind::Speaker,
                castable: false,
                selected: false,
                detail: String::new(),
                protocol: Some(CastProtocol::Dlna),
                name_from_device_info: false,
                room_name: String::new(),
                room_info_queried: false,
            },
            Device {
                id: "192.0.2.71".into(),
                name: "Unknown Speaker".into(),
                kind: DeviceKind::Speaker,
                castable: false,
                selected: false,
                detail: String::new(),
                protocol: None,
                name_from_device_info: false,
                room_name: String::new(),
                room_info_queried: false,
            },
        ]);

        let non_sink = state.set_speaker_checked("this", true);
        let non_sink_json = route_transition_to_json(&non_sink);
        assert!(non_sink_json.contains("\"reason_code\":\"not_cast_sink\""));

        let proto = state.set_speaker_checked("192.0.2.70", true);
        let proto_json = route_transition_to_json(&proto);
        assert!(proto_json.contains("\"reason_code\":\"protocol_unsupported\""));
        assert!(proto_json.contains("\"protocol_label\":\"DLNA\""));

        let generic = state.set_speaker_checked("192.0.2.71", true);
        let generic_json = route_transition_to_json(&generic);
        assert!(generic_json.contains("\"reason_code\":\"not_castable\""));
    }

    #[test]
    fn cached_probe_candidates_skips_seen_active_and_invalid_entries() {
        let cached = vec![
            Device::this_device(false),
            Device {
                id: "192.0.2.10".into(),
                name: "Speaker Seen".into(),
                kind: DeviceKind::Speaker,
                castable: true,
                selected: false,
                detail: String::new(),
                protocol: Some(CastProtocol::MiPlay),
                name_from_device_info: true,
                room_name: String::new(),
                room_info_queried: true,
            },
            Device {
                id: "192.0.2.11".into(),
                name: "Speaker Active".into(),
                kind: DeviceKind::Speaker,
                castable: true,
                selected: true,
                detail: String::new(),
                protocol: Some(CastProtocol::MiPlay),
                name_from_device_info: true,
                room_name: String::new(),
                room_info_queried: true,
            },
            Device {
                id: "192.0.2.12".into(),
                name: "Speaker Missed".into(),
                kind: DeviceKind::Speaker,
                castable: true,
                selected: false,
                detail: String::new(),
                protocol: Some(CastProtocol::MiPlay),
                name_from_device_info: false,
                room_name: String::new(),
                room_info_queried: false,
            },
            Device {
                id: "not-an-ip".into(),
                name: "Bad".into(),
                kind: DeviceKind::Speaker,
                castable: true,
                selected: false,
                detail: String::new(),
                protocol: Some(CastProtocol::MiPlay),
                name_from_device_info: false,
                room_name: String::new(),
                room_info_queried: false,
            },
        ];
        let seen = HashSet::from(["192.0.2.10".to_string()]);
        let active = HashSet::from(["192.0.2.11"]);
        let candidates = cached_probe_candidates(&cached, &seen, &active);
        assert_eq!(candidates.len(), 1);
        assert_eq!(candidates[0].1, Ipv4Addr::new(192, 0, 2, 12));

        let revived = revive_cached_device_from_probe(
            &candidates[0].0,
            &DeviceInfoMeta {
                mi_name: Some("书房音箱".into()),
                room_name: Some("书房".into()),
            },
        );
        assert_eq!(revived.device.name, "书房音箱");
        assert_eq!(revived.device.room_name, "书房");
        assert!(revived.device.name_from_device_info);
        assert!(revived.device.room_info_queried);
        assert!(revived.device.castable);
        assert!(!revived.device.selected);
        assert!(revived.log_line.contains("8899 probe"));
    }

    #[test]
    fn touchscreen_speaker_requires_miplay_apps_and_rejects_unsupported_models() {
        let ip_x08c: Ipv4Addr = "192.0.2.88".parse().unwrap();
        let x08c = Speaker {
            instance: "Redmi-X08C._MI-CONNECT._UDP.LOCAL".into(),
            friendly_name: "Redmi 小爱触屏音箱 8".into(),
            ipv4: Some(ip_x08c),
            srv_port: Some(56666),
            txt: std::collections::BTreeMap::from([
                ("_service".into(), crate::discovery::SERVICE_MI_CONNECT.into()),
                ("Apps".into(), "[5]".into()),
                ("Name".into(), "Redmi 小爱触屏音箱 8".into()),
                ("Model".into(), "X08C".into()),
            ]),
        };
        let row_x08c = from_speaker(ip_x08c, &x08c);
        assert_eq!(row_x08c.device.kind, DeviceKind::Speaker);
        assert!(row_x08c.device.castable);
        assert!(row_x08c.visible_by_default);
        assert_eq!(row_x08c.device.protocol, Some(CastProtocol::MiPlay));

        // Unsupported Play / LX04 or _mi-connect speaker lacking apps=5 must stay hidden & non-castable
        let ip_lx04: Ipv4Addr = "192.0.2.89".parse().unwrap();
        let lx04 = Speaker {
            instance: "LX04._mi-connect._udp.local".into(),
            friendly_name: "小爱触屏音箱".into(),
            ipv4: Some(ip_lx04),
            srv_port: Some(56666),
            txt: std::collections::BTreeMap::from([
                ("_service".into(), crate::discovery::SERVICE_MI_CONNECT.into()),
                ("apps".into(), "[1,2]".into()),
                ("model".into(), "LX04".into()),
            ]),
        };
        let row_lx04 = from_speaker(ip_lx04, &lx04);
        assert!(!row_lx04.device.castable);
        assert!(!row_lx04.visible_by_default);
        assert_eq!(row_lx04.device.protocol, None);

        let ip_play: Ipv4Addr = "192.0.2.90".parse().unwrap();
        let play = Speaker {
            instance: "L05B._lyra-mdns._udp.local".into(),
            friendly_name: "小爱音箱 Play".into(),
            ipv4: Some(ip_play),
            srv_port: Some(5353),
            txt: std::collections::BTreeMap::from([
                ("_service".into(), crate::discovery::SERVICE_LYRA.into()),
                ("model".into(), "L05B".into()),
            ]),
        };
        let row_play = from_speaker(ip_play, &play);
        assert!(!row_play.device.castable);
        assert!(!row_play.visible_by_default);
        assert_eq!(row_play.device.protocol, None);
    }
}
