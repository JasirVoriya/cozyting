//! mDNS 设备发现（发送端浏览局域网服务）。
//!
//! 协议规范：
//! - 服务类型：`_mi-connect._udp.local`（SRV 端口 56666）与 `_lyra-mdns._udp.local`（SRV 端口 5353）；
//! - 临时端口发出的单发查询按 RFC 6762 §6.7 使用标准 `qclass=0x0001`（IN），并尽量同时在
//!   `0.0.0.0:5353` 加入组播组 `224.0.0.251` 接收组播响应，兼容仅回组播或严格校验 legacy
//!   `qclass` 的 Android 触屏音箱（如 `X08C`）mDNS 协议栈；
//! - 收到仅含 `PTR` 的两步式响应时，自动补发去重后的 `SRV` / `TXT`（以及缺 A 记录时的 `A`）
//!   查询，并跨包增量合并同一实例的记录；
//! - 控制通道端口固定为 **TCP 8899**；
//! - `_mi-connect` TXT 常见键：`name` / `apps=[5]` / `sec=2` / `appsData` / `flags` / `dev` / `idHash` / `version` / `mac`。

use std::collections::{BTreeMap, BTreeSet, HashSet};
use std::net::Ipv4Addr;

pub const MDNS_ADDR: Ipv4Addr = Ipv4Addr::new(224, 0, 0, 251);
pub const MDNS_PORT: u16 = 5353;
pub const SERVICE_MI_CONNECT: &str = "_mi-connect._udp.local";
pub const SERVICE_LYRA: &str = "_lyra-mdns._udp.local";
pub const CONTROL_PORT: u16 = 8899;

pub const QTYPE_A: u16 = 1;
pub const QTYPE_PTR: u16 = 12;
pub const QTYPE_TXT: u16 = 16;
pub const QTYPE_SRV: u16 = 33;

const SERVICES: [&str; 2] = [SERVICE_MI_CONNECT, SERVICE_LYRA];
const MAX_FOLLOWUP_QUERIES: usize = 64;

fn ends_with_ignore_ascii_case(haystack: &str, suffix: &str) -> bool {
    haystack.len() >= suffix.len()
        && haystack
            .get(haystack.len() - suffix.len()..)
            .map(|tail| tail.eq_ignore_ascii_case(suffix))
            .unwrap_or(false)
}

fn strip_suffix_ignore_ascii_case<'a>(haystack: &'a str, suffix: &str) -> &'a str {
    if ends_with_ignore_ascii_case(haystack, suffix) {
        &haystack[..haystack.len() - suffix.len()]
    } else {
        haystack
    }
}

fn match_known_service_suffix(owner: &str) -> Option<&'static str> {
    for svc in SERVICES {
        let suffix = format!(".{svc}");
        if ends_with_ignore_ascii_case(owner, &suffix) {
            return Some(svc);
        }
    }
    None
}

fn match_known_service_exact(owner: &str) -> Option<&'static str> {
    SERVICES
        .into_iter()
        .find(|svc| owner.eq_ignore_ascii_case(svc))
}

fn redact_model_for_log(model: Option<String>) -> String {
    let Some(m) = model else {
        return "none".into();
    };
    let trimmed = m.trim();
    if trimmed.is_empty() {
        return "none".into();
    }
    let looks_like_hex_id =
        trimmed.len() >= 8 && trimmed.bytes().all(|b| b.is_ascii_hexdigit() || b == b':');
    if looks_like_hex_id {
        "<redacted>".into()
    } else {
        trimmed.chars().take(24).collect()
    }
}

fn redact_apps_for_log(apps: &str) -> String {
    let trimmed = apps.trim();
    if trimmed.is_empty() {
        return "none".into();
    }
    if trimmed.len() <= 24
        && trimmed
            .bytes()
            .all(|b| b.is_ascii_digit() || matches!(b, b'[' | b']' | b',' | b' ' | b';'))
    {
        trimmed.to_string()
    } else {
        "<redacted>".into()
    }
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Speaker {
    /// mDNS 实例全名（稳定身份优先用 TXT/appsData 中的 device id，IP 会因 DHCP 变化）
    pub instance: String,
    pub friendly_name: String,
    pub ipv4: Option<Ipv4Addr>,
    pub srv_port: Option<u16>,
    pub txt: BTreeMap<String, String>,
}

impl Speaker {
    fn txt_get_ci(&self, key: &str) -> Option<&str> {
        self.txt
            .get(key)
            .or_else(|| {
                self.txt
                    .iter()
                    .find(|(k, _)| k.eq_ignore_ascii_case(key))
                    .map(|(_, v)| v)
            })
            .map(String::as_str)
    }

    pub fn display_name(&self) -> String {
        self.txt_get_ci("name")
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .unwrap_or_else(|| self.friendly_name.clone())
    }
    /// 型号：优先 TXT `model`，否则取 SRV 目标主机名（如 LX06.local / L17A-1915.local / X08C-1234.local）的前缀。
    pub fn model(&self) -> Option<String> {
        self.txt_get_ci("model")
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .or_else(|| {
                self.txt_get_ci("_host")
                    .map(|h| h.split(['.', '-']).next().unwrap_or("").to_string())
                    .filter(|s| !s.is_empty())
            })
    }
    /// 是否声明了 MiPlay 应用 5（`apps` 键名不区分大小写，值含 `5`）。
    pub fn advertises_miplay(&self) -> bool {
        self.txt_get_ci("apps")
            .map(|v| v.contains('5'))
            .unwrap_or(false)
    }
    /// 发现来源服务类型（`_mi-connect._udp.local` 或 `_lyra-mdns._udp.local`）。
    pub fn service_type(&self) -> &str {
        self.txt_get_ci("_service").unwrap_or("")
    }
    /// TXT `apps` 原始字段（如 `[5]`）；缺失为空串。
    pub fn apps_raw(&self) -> &str {
        self.txt_get_ci("apps").unwrap_or("")
    }
    pub fn is_mi_connect(&self) -> bool {
        self.service_type().eq_ignore_ascii_case(SERVICE_MI_CONNECT)
            || ends_with_ignore_ascii_case(&self.instance, &format!(".{SERVICE_MI_CONNECT}"))
    }
    /// 仅返回脱敏后的 TXT 键名列表（不含任何值、MAC、id/idHash 或内部合成键），供核心诊断日志使用。
    pub fn safe_txt_key_names(&self) -> Vec<String> {
        let mut keys = BTreeSet::new();
        for k in self.txt.keys() {
            if k.starts_with('_') {
                continue;
            }
            let lower = k.to_ascii_lowercase();
            let valid_key = !lower.is_empty()
                && lower.len() <= 24
                && lower
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-');
            if valid_key {
                keys.insert(lower);
            } else {
                keys.insert("<other>".into());
            }
        }
        keys.into_iter().collect()
    }
    /// JNI 发现行格式：`ip\tname\tmodel\tadvertises_miplay\tservice\tapps`
    pub fn format_discover_line(&self, ip: Ipv4Addr) -> String {
        format!(
            "{ip}\t{}\t{}\t{}\t{}\t{}",
            self.display_name(),
            self.model().unwrap_or_default(),
            self.advertises_miplay() as u8,
            self.service_type(),
            self.apps_raw()
        )
    }
}

fn speaker_rank(s: &Speaker) -> (bool, bool, bool, bool, bool) {
    (
        s.advertises_miplay(),
        s.is_mi_connect(),
        s.txt_get_ci("name").map(|v| !v.is_empty()).unwrap_or(false),
        s.srv_port.is_some(),
        s.txt.keys().any(|k| !k.starts_with('_')),
    )
}

fn txt_insert_ci(map: &mut BTreeMap<String, String>, key: String, val: String, overwrite: bool) {
    let lower = key.to_ascii_lowercase();
    let existing_key = map
        .keys()
        .find(|k| k.eq_ignore_ascii_case(&lower))
        .cloned();
    match existing_key {
        Some(ek) => {
            let cur_empty = map.get(&ek).map(|v| v.is_empty()).unwrap_or(true);
            if overwrite || (cur_empty && !val.is_empty()) {
                if ek != lower {
                    map.remove(&ek);
                }
                map.insert(lower, val);
            }
        }
        None => {
            map.insert(lower, val);
        }
    }
}

/// 同一 IP 收到多条 mDNS 记录时：
/// - 优先以声明 `apps=[5]` / `_mi-connect` / 有明确 `name` 的记录为主；
/// - 同服务拆包到达（如先收 `PTR`/`SRV`，后收 `TXT`/`A`）时增量合并 `txt`、`srv_port`、`_host`、`name`、`model`、`ipv4`，不丢失前包字段；
/// - 跨服务（如 `_mi-connect` 与 `_lyra-mdns`）合并时保留高优服务的身份、`_service`、`_host` 与 `srv_port`，不让 `_lyra-mdns` 覆盖 `_mi-connect`。
pub fn merge_speaker(existing: &mut Speaker, incoming: Speaker) {
    let svc_a = existing.service_type().to_ascii_lowercase();
    let svc_b = incoming.service_type().to_ascii_lowercase();
    let same_service = svc_a.is_empty() || svc_b.is_empty() || svc_a == svc_b;

    let (mut primary, secondary) = if speaker_rank(&incoming) > speaker_rank(existing) {
        (incoming, existing.clone())
    } else {
        (existing.clone(), incoming)
    };

    if primary.ipv4.is_none() {
        primary.ipv4 = secondary.ipv4;
    }

    if same_service {
        if primary.instance.is_empty() {
            primary.instance = secondary.instance;
        }
        if primary.srv_port.is_none() {
            primary.srv_port = secondary.srv_port;
        }
        for (k, v) in secondary.txt {
            txt_insert_ci(&mut primary.txt, k, v, false);
        }
        if let Some(name) = primary
            .txt_get_ci("name")
            .filter(|v| !v.is_empty())
            .map(str::to_string)
        {
            primary.friendly_name = name;
        } else if primary.friendly_name.is_empty() && !secondary.friendly_name.is_empty() {
            primary.friendly_name = secondary.friendly_name;
        }
    } else {
        // 跨服务仅补充主记录缺失的非内部元数据（例如 model / name），不污染主服务的 _service / _host / srv_port / instance
        for (k, v) in secondary.txt {
            if k.starts_with('_') || v.is_empty() {
                continue;
            }
            if k.eq_ignore_ascii_case("model") || k.eq_ignore_ascii_case("name") {
                txt_insert_ci(&mut primary.txt, k, v, false);
            }
        }
        if let Some(name) = primary
            .txt_get_ci("name")
            .filter(|v| !v.is_empty())
            .map(str::to_string)
        {
            primary.friendly_name = name;
        }
    }

    *existing = primary;
}

/// 构造标准 legacy 单发 mDNS 查询（RFC 6762 §6.7：`qclass=0x0001` IN，适用于临时端口 `<local>:0`）。
pub fn build_query(name: &str, qtype: u16) -> Vec<u8> {
    let mut p = vec![0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0];
    for label in name.trim_end_matches('.').split('.') {
        if label.is_empty() {
            continue;
        }
        let bytes = label.as_bytes();
        let len = bytes.len().min(63);
        p.push(len as u8);
        p.extend_from_slice(&bytes[..len]);
    }
    p.push(0);
    p.extend_from_slice(&qtype.to_be_bytes());
    p.extend_from_slice(&[0x00, 0x01]);
    p
}

/// 构造 PTR 查询（RFC 6762 §6.7 legacy unicast `qclass=0x0001`）。
pub fn build_ptr_query(service: &str) -> Vec<u8> {
    build_query(service, QTYPE_PTR)
}

fn read_u16(p: &[u8], o: usize) -> Option<u16> {
    Some(u16::from_be_bytes([*p.get(o)?, *p.get(o + 1)?]))
}

/// 读取（可能压缩的）域名，返回 (name, 下一个偏移)。
fn read_name(p: &[u8], start: usize) -> Option<(String, usize)> {
    let mut labels = Vec::new();
    let mut cur = start;
    let mut resume = None;
    for _ in 0..64 {
        let len = *p.get(cur)? as usize;
        cur += 1;
        if len == 0 {
            return Some((labels.join("."), resume.unwrap_or(cur)));
        }
        if len & 0xc0 == 0xc0 {
            let ptr = ((len & 0x3f) << 8) | *p.get(cur)? as usize;
            cur += 1;
            resume.get_or_insert(cur);
            cur = ptr;
        } else {
            labels.push(String::from_utf8_lossy(p.get(cur..cur + len)?).into_owned());
            cur += len;
        }
    }
    None
}

fn parse_txt(p: &[u8]) -> BTreeMap<String, String> {
    let mut out = BTreeMap::new();
    let mut o = 0;
    while o < p.len() {
        let n = p[o] as usize;
        o += 1;
        let Some(s) = p.get(o..o + n) else { break };
        if n > 0 {
            let s = String::from_utf8_lossy(s);
            match s.split_once('=') {
                Some((k, v)) => out.insert(k.to_ascii_lowercase(), v.to_string()),
                None => out.insert(s.to_ascii_lowercase(), String::new()),
            };
        }
        o += n;
    }
    out
}

/// 解析单个 mDNS 响应包中属于 `service` 的实例（域名与 TXT 键名均 ASCII 大小写不敏感）。
/// `src` 为 UDP 源地址（缺 A 记录时回退）。
pub fn parse_response(packet: &[u8], service: &str, src: Option<Ipv4Addr>) -> Vec<Speaker> {
    let mut out: BTreeMap<String, Speaker> = BTreeMap::new();
    let mut addrs: BTreeMap<String, Ipv4Addr> = BTreeMap::new();
    let mut srv_target: BTreeMap<String, String> = BTreeMap::new();
    let Some(qd) = read_u16(packet, 4) else { return vec![] };
    let rr = [6, 8, 10]
        .iter()
        .filter_map(|o| read_u16(packet, *o))
        .map(|v| v as usize)
        .sum::<usize>();
    let mut o = 12;
    for _ in 0..qd {
        let Some((_, n)) = read_name(packet, o) else { return vec![] };
        o = n + 4;
    }
    let suffix = format!(".{service}");
    for _ in 0..rr {
        let Some((owner, n)) = read_name(packet, o) else { break };
        o = n;
        let (Some(t), Some(len)) = (read_u16(packet, o), read_u16(packet, o + 8)) else { break };
        o += 10;
        let end = o + len as usize;
        let Some(rdata) = packet.get(o..end) else { break };
        match t {
            QTYPE_A if rdata.len() == 4 => {
                addrs.insert(
                    owner.to_ascii_lowercase(),
                    Ipv4Addr::new(rdata[0], rdata[1], rdata[2], rdata[3]),
                );
            }
            QTYPE_PTR if owner.eq_ignore_ascii_case(service) => {
                if let Some((inst, _)) = read_name(packet, o) {
                    let key = inst.to_ascii_lowercase();
                    let e = out.entry(key).or_default();
                    if e.instance.is_empty() {
                        e.instance = inst;
                    }
                }
            }
            QTYPE_TXT if ends_with_ignore_ascii_case(&owner, &suffix) => {
                let key = owner.to_ascii_lowercase();
                let e = out.entry(key).or_default();
                if e.instance.is_empty() {
                    e.instance = owner.clone();
                }
                for (k, v) in parse_txt(rdata) {
                    txt_insert_ci(&mut e.txt, k, v, true);
                }
            }
            QTYPE_SRV if ends_with_ignore_ascii_case(&owner, &suffix) && rdata.len() >= 6 => {
                let key = owner.to_ascii_lowercase();
                let e = out.entry(key.clone()).or_default();
                if e.instance.is_empty() {
                    e.instance = owner.clone();
                }
                e.srv_port = read_u16(rdata, 4);
                if let Some((target, _)) = read_name(packet, o + 6) {
                    srv_target.insert(key, target);
                }
            }
            _ => {}
        }
        o = end;
    }
    let canonical_service = service.to_ascii_lowercase();
    out.into_iter()
        .filter(|(_, s)| ends_with_ignore_ascii_case(&s.instance, &suffix))
        .map(|(key, mut s)| {
            s.txt.insert("_service".into(), canonical_service.clone());
            s.ipv4 = srv_target
                .get(&key)
                .and_then(|t| addrs.get(&t.to_ascii_lowercase()))
                .copied()
                .or(src);
            if let Some(t) = srv_target.get(&key) {
                s.txt.insert("_host".into(), t.clone());
            }
            s.friendly_name = s
                .txt_get_ci("name")
                .filter(|v| !v.is_empty())
                .map(str::to_string)
                .unwrap_or_else(|| strip_suffix_ignore_ascii_case(&s.instance, &suffix).to_string());
            s
        })
        .collect()
}

#[derive(Default)]
struct InstanceState {
    instance: String,
    service: String,
    srv_target: Option<String>,
    srv_port: Option<u16>,
    txt: BTreeMap<String, String>,
    has_txt: bool,
    has_srv: bool,
    src_ipv4: Option<Ipv4Addr>,
}

/// 跨包 mDNS 响应汇编与两步式查询跟踪器（纯内存状态机，零 I/O，便于单测）。
///
/// 处理 Android `mdnsd` / JmDNS 常见的拆包响应：
/// - 收到仅含 `PTR` 的包时生成去重后的 `SRV` + `TXT` 追问；
/// - 收到 `SRV` 且尚无对应 `A` 记录时生成去重后的 `A` 追问；
/// - 跨包增量合并同一实例的 `SRV`/`TXT`/`A` 记录，最后按 IPv4 合并输出。
#[derive(Default)]
pub struct DiscoveryCollector {
    instances: BTreeMap<String, InstanceState>,
    host_addrs: BTreeMap<String, Ipv4Addr>,
    queried_srv: HashSet<String>,
    queried_txt: HashSet<String>,
    queried_a: HashSet<String>,
}

fn is_response_packet(packet: &[u8]) -> bool {
    packet.len() >= 12 && (packet[2] & 0x80) != 0
}

impl DiscoveryCollector {
    pub fn new() -> Self {
        Self::default()
    }

    /// 吸收一个 mDNS UDP 响应包，返回需要立即补发的去重 `SRV`/`TXT`/`A` 查询包列表。
    pub fn ingest_packet(&mut self, packet: &[u8], src: Option<Ipv4Addr>) -> Vec<Vec<u8>> {
        // 忽略长度不足或 QR=0 的查询包（例如在 0.0.0.0:5353 组播口回环收到的自身/他人查询）
        if !is_response_packet(packet) {
            return Vec::new();
        }
        let Some(qd) = read_u16(packet, 4) else {
            return Vec::new();
        };
        let rr = [6, 8, 10]
            .iter()
            .filter_map(|o| read_u16(packet, *o))
            .map(|v| v as usize)
            .sum::<usize>();
        let mut o = 12;
        for _ in 0..qd {
            let Some((_, n)) = read_name(packet, o) else {
                return Vec::new();
            };
            o = n + 4;
        }

        let mut touched: BTreeSet<String> = BTreeSet::new();

        for _ in 0..rr {
            let Some((owner, n)) = read_name(packet, o) else {
                break;
            };
            o = n;
            let (Some(t), Some(len)) = (read_u16(packet, o), read_u16(packet, o + 8)) else {
                break;
            };
            o += 10;
            let end = o + len as usize;
            let Some(rdata) = packet.get(o..end) else {
                break;
            };

            match t {
                QTYPE_A if rdata.len() == 4 => {
                    self.host_addrs.insert(
                        owner.to_ascii_lowercase(),
                        Ipv4Addr::new(rdata[0], rdata[1], rdata[2], rdata[3]),
                    );
                }
                QTYPE_PTR => {
                    if let Some(svc) = match_known_service_exact(&owner) {
                        if let Some((inst, _)) = read_name(packet, o) {
                            let suffix = format!(".{svc}");
                            if ends_with_ignore_ascii_case(&inst, &suffix) {
                                let key = inst.to_ascii_lowercase();
                                let entry = self.instances.entry(key.clone()).or_default();
                                if entry.instance.is_empty() {
                                    entry.instance = inst;
                                }
                                if entry.service.is_empty() {
                                    entry.service = svc.to_string();
                                }
                                if entry.src_ipv4.is_none() {
                                    entry.src_ipv4 = src;
                                }
                                touched.insert(key);
                            }
                        }
                    }
                }
                QTYPE_TXT => {
                    if let Some(svc) = match_known_service_suffix(&owner) {
                        let key = owner.to_ascii_lowercase();
                        let entry = self.instances.entry(key.clone()).or_default();
                        if entry.instance.is_empty() {
                            entry.instance = owner.clone();
                        }
                        if entry.service.is_empty() {
                            entry.service = svc.to_string();
                        }
                        if entry.src_ipv4.is_none() {
                            entry.src_ipv4 = src;
                        }
                        for (k, v) in parse_txt(rdata) {
                            txt_insert_ci(&mut entry.txt, k, v, true);
                        }
                        entry.has_txt = true;
                        touched.insert(key);
                    }
                }
                QTYPE_SRV if rdata.len() >= 6 => {
                    if let Some(svc) = match_known_service_suffix(&owner) {
                        let key = owner.to_ascii_lowercase();
                        let entry = self.instances.entry(key.clone()).or_default();
                        if entry.instance.is_empty() {
                            entry.instance = owner.clone();
                        }
                        if entry.service.is_empty() {
                            entry.service = svc.to_string();
                        }
                        if entry.src_ipv4.is_none() {
                            entry.src_ipv4 = src;
                        }
                        entry.srv_port = read_u16(rdata, 4);
                        if let Some((target, _)) = read_name(packet, o + 6) {
                            entry.srv_target = Some(target);
                        }
                        entry.has_srv = true;
                        touched.insert(key);
                    }
                }
                _ => {}
            }
            o = end;
        }

        let mut followups = Vec::new();
        for key in touched {
            let Some(entry) = self.instances.get(&key) else {
                continue;
            };
            if !entry.has_srv && self.queried_srv.insert(key.clone()) {
                followups.push(build_query(&entry.instance, QTYPE_SRV));
            }
            if !entry.has_txt && self.queried_txt.insert(key.clone()) {
                followups.push(build_query(&entry.instance, QTYPE_TXT));
            }
            if let Some(ref target) = entry.srv_target {
                let target_key = target.to_ascii_lowercase();
                if !self.host_addrs.contains_key(&target_key) && self.queried_a.insert(target_key) {
                    followups.push(build_query(target, QTYPE_A));
                }
            }
        }
        followups
    }

    /// 汇总全部实例并按 IPv4 增量合并，产出最终 `Vec<Speaker>`。
    pub fn finish(self) -> Vec<Speaker> {
        let mut found: BTreeMap<Ipv4Addr, Speaker> = BTreeMap::new();
        for entry in self.instances.into_values() {
            let suffix = format!(".{}", entry.service);
            let mut txt = entry.txt;
            txt.insert("_service".into(), entry.service.clone());
            if let Some(ref target) = entry.srv_target {
                txt.insert("_host".into(), target.clone());
            }
            let ipv4 = entry
                .srv_target
                .as_deref()
                .and_then(|t| self.host_addrs.get(&t.to_ascii_lowercase()))
                .copied()
                .or(entry.src_ipv4);
            let mut speaker = Speaker {
                instance: entry.instance,
                friendly_name: String::new(),
                ipv4,
                srv_port: entry.srv_port,
                txt,
            };
            speaker.friendly_name = speaker
                .txt_get_ci("name")
                .filter(|v| !v.is_empty())
                .map(str::to_string)
                .unwrap_or_else(|| {
                    strip_suffix_ignore_ascii_case(&speaker.instance, &suffix).to_string()
                });
            if let Some(ip) = speaker.ipv4 {
                found
                    .entry(ip)
                    .and_modify(|e| merge_speaker(e, speaker.clone()))
                    .or_insert(speaker);
            }
        }
        found.into_values().collect()
    }
}

#[cfg(any(
    target_os = "linux",
    target_os = "android",
    target_os = "macos",
    target_os = "ios"
))]
mod multicast_if {
    use std::ffi::{c_int, c_void};
    use std::net::{Ipv4Addr, UdpSocket};
    use std::os::fd::{AsRawFd, FromRawFd};

    const AF_INET: c_int = 2;
    const SOCK_DGRAM: c_int = 2;
    const IPPROTO_IP: c_int = 0;

    #[cfg(any(target_os = "linux", target_os = "android"))]
    const SOL_SOCKET: c_int = 1;
    #[cfg(any(target_os = "linux", target_os = "android"))]
    const SO_REUSEADDR: c_int = 2;
    #[cfg(any(target_os = "linux", target_os = "android"))]
    const SO_REUSEPORT: c_int = 15;
    #[cfg(any(target_os = "linux", target_os = "android"))]
    const IP_MULTICAST_IF: c_int = 32;

    #[cfg(any(target_os = "macos", target_os = "ios"))]
    const SOL_SOCKET: c_int = 0xffff;
    #[cfg(any(target_os = "macos", target_os = "ios"))]
    const SO_REUSEADDR: c_int = 0x0004;
    #[cfg(any(target_os = "macos", target_os = "ios"))]
    const SO_REUSEPORT: c_int = 0x0200;
    #[cfg(any(target_os = "macos", target_os = "ios"))]
    const IP_MULTICAST_IF: c_int = 9;

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[repr(C)]
    struct SockAddrIn {
        sin_family: u16,
        sin_port: u16,
        sin_addr: u32,
        sin_zero: [u8; 8],
    }

    #[cfg(any(target_os = "macos", target_os = "ios"))]
    #[repr(C)]
    struct SockAddrIn {
        sin_len: u8,
        sin_family: u8,
        sin_port: u16,
        sin_addr: u32,
        sin_zero: [u8; 8],
    }

    extern "C" {
        fn socket(domain: c_int, ty: c_int, protocol: c_int) -> c_int;
        fn bind(socket: c_int, address: *const c_void, address_len: u32) -> c_int;
        fn close(fd: c_int) -> c_int;
        fn setsockopt(
            socket: c_int,
            level: c_int,
            option_name: c_int,
            option_value: *const c_void,
            option_len: u32,
        ) -> c_int;

        #[cfg(test)]
        fn getsockopt(
            socket: c_int,
            level: c_int,
            option_name: c_int,
            option_value: *mut c_void,
            option_len: *mut u32,
        ) -> c_int;
    }

    pub fn set_multicast_if_v4(sock: &UdpSocket, iface: Ipv4Addr) -> std::io::Result<()> {
        let octets = iface.octets();
        let rc = unsafe {
            setsockopt(
                sock.as_raw_fd(),
                IPPROTO_IP,
                IP_MULTICAST_IF,
                octets.as_ptr() as *const c_void,
                octets.len() as u32,
            )
        };
        if rc == 0 {
            Ok(())
        } else {
            Err(std::io::Error::last_os_error())
        }
    }

    /// 绑定支持 `SO_REUSEADDR`（及尽力启用 `SO_REUSEPORT`）的 `0.0.0.0:<port>` IPv4 UDP 套接字，
    /// 供 mDNS 组播接收（`224.0.0.251:5353`）与系统 `mdnsd`/`avahi` 共存。
    pub fn bind_reusable_udp_v4(port: u16) -> std::io::Result<UdpSocket> {
        let fd = unsafe { socket(AF_INET, SOCK_DGRAM, 0) };
        if fd < 0 {
            return Err(std::io::Error::last_os_error());
        }
        let one: c_int = 1;
        let rc_reuse = unsafe {
            setsockopt(
                fd,
                SOL_SOCKET,
                SO_REUSEADDR,
                (&one as *const c_int) as *const c_void,
                std::mem::size_of::<c_int>() as u32,
            )
        };
        if rc_reuse != 0 {
            let err = std::io::Error::last_os_error();
            unsafe { close(fd) };
            return Err(err);
        }
        let _ = unsafe {
            setsockopt(
                fd,
                SOL_SOCKET,
                SO_REUSEPORT,
                (&one as *const c_int) as *const c_void,
                std::mem::size_of::<c_int>() as u32,
            )
        };

        #[cfg(any(target_os = "linux", target_os = "android"))]
        let addr = SockAddrIn {
            sin_family: AF_INET as u16,
            sin_port: port.to_be(),
            sin_addr: 0,
            sin_zero: [0; 8],
        };
        #[cfg(any(target_os = "macos", target_os = "ios"))]
        let addr = SockAddrIn {
            sin_len: std::mem::size_of::<SockAddrIn>() as u8,
            sin_family: AF_INET as u8,
            sin_port: port.to_be(),
            sin_addr: 0,
            sin_zero: [0; 8],
        };

        let rc_bind = unsafe {
            bind(
                fd,
                (&addr as *const SockAddrIn) as *const c_void,
                std::mem::size_of::<SockAddrIn>() as u32,
            )
        };
        if rc_bind != 0 {
            let err = std::io::Error::last_os_error();
            unsafe { close(fd) };
            return Err(err);
        }

        // SAFETY: `fd` is a valid, freshly bound UDP socket exclusively owned here.
        Ok(unsafe { UdpSocket::from_raw_fd(fd) })
    }

    #[cfg(test)]
    pub fn get_multicast_if_v4(sock: &UdpSocket) -> std::io::Result<Ipv4Addr> {
        let mut octets = [0u8; 4];
        let mut len = octets.len() as u32;
        let rc = unsafe {
            getsockopt(
                sock.as_raw_fd(),
                IPPROTO_IP,
                IP_MULTICAST_IF,
                octets.as_mut_ptr() as *mut c_void,
                &mut len,
            )
        };
        if rc == 0 && len == 4 {
            Ok(Ipv4Addr::from(octets))
        } else {
            Err(std::io::Error::last_os_error())
        }
    }
}

#[cfg(not(any(
    target_os = "linux",
    target_os = "android",
    target_os = "macos",
    target_os = "ios"
)))]
mod multicast_if {
    use std::net::{Ipv4Addr, UdpSocket};

    pub fn set_multicast_if_v4(_sock: &UdpSocket, _iface: Ipv4Addr) -> std::io::Result<()> {
        Ok(())
    }

    pub fn bind_reusable_udp_v4(_port: u16) -> std::io::Result<UdpSocket> {
        Err(std::io::Error::new(
            std::io::ErrorKind::Unsupported,
            "reusable multicast UDP bind not implemented on this target",
        ))
    }
}

/// 创建并配置 mDNS 浏览用临时端口单播收发套接字：
/// - 优先绑定传入的局域网本地 IPv4；若该地址因切网刚失效导致 `bind` 失败，自动回退 `0.0.0.0:0`；
/// - 当绑定到具体本地 IPv4（非 `0.0.0.0`）时，显式设置 `IP_MULTICAST_IF`，避免 Wi-Fi + 蜂窝/VPN
///   多网卡环境下组播查询包（`224.0.0.251:5353`）按系统默认路由走错出口接口；
/// - 按 RFC 6762 §11 尽力将组播 TTL 设为 `255`。
fn configure_browse_socket(local: Ipv4Addr) -> std::io::Result<(std::net::UdpSocket, Ipv4Addr)> {
    use std::net::{SocketAddrV4, UdpSocket};
    let (sock, bound_ip) = if !local.is_unspecified() {
        match UdpSocket::bind(SocketAddrV4::new(local, 0)) {
            Ok(s) => (s, local),
            Err(e) => {
                log::warn!("mDNS browse bind({local}) failed ({e}); falling back to 0.0.0.0");
                (
                    UdpSocket::bind(SocketAddrV4::new(Ipv4Addr::UNSPECIFIED, 0))?,
                    Ipv4Addr::UNSPECIFIED,
                )
            }
        }
    } else {
        (
            UdpSocket::bind(SocketAddrV4::new(Ipv4Addr::UNSPECIFIED, 0))?,
            Ipv4Addr::UNSPECIFIED,
        )
    };
    if !bound_ip.is_unspecified() {
        if let Err(e) = multicast_if::set_multicast_if_v4(&sock, bound_ip) {
            log::warn!("mDNS set_multicast_if_v4({bound_ip}) failed: {e}");
        }
    }
    let _ = sock.set_multicast_ttl_v4(255);
    sock.set_read_timeout(Some(std::time::Duration::from_millis(300)))?;
    Ok((sock, bound_ip))
}

/// 尽力创建并加入 `224.0.0.251:5353` 的组播监听套接字；在受限环境下失败时降级返回 `None`，不影响单播通道。
fn configure_multicast_socket(local: Ipv4Addr) -> Option<std::net::UdpSocket> {
    let sock = match multicast_if::bind_reusable_udp_v4(MDNS_PORT) {
        Ok(s) => s,
        Err(e) => {
            log::warn!(
                "mDNS multicast bind(0.0.0.0:{MDNS_PORT}) failed ({e}); falling back to unicast-only"
            );
            return None;
        }
    };
    let joined = if !local.is_unspecified() {
        sock.join_multicast_v4(&MDNS_ADDR, &local)
            .or_else(|e| {
                log::debug!(
                    "mDNS join_multicast_v4({MDNS_ADDR}, {local}) failed ({e}); retrying on 0.0.0.0"
                );
                sock.join_multicast_v4(&MDNS_ADDR, &Ipv4Addr::UNSPECIFIED)
            })
    } else {
        sock.join_multicast_v4(&MDNS_ADDR, &Ipv4Addr::UNSPECIFIED)
    };
    if let Err(e) = joined {
        log::warn!(
            "mDNS join_multicast_v4({MDNS_ADDR}) failed ({e}); falling back to unicast-only"
        );
        return None;
    }
    if let Err(e) = sock.set_nonblocking(true) {
        log::warn!("mDNS multicast set_nonblocking failed ({e}); falling back to unicast-only");
        return None;
    }
    Some(sock)
}

/// 阻塞式浏览：在指定本地 IPv4 接口上发两轮 legacy PTR 查询（`qclass=0x0001`），同时轮询
/// 单播临时端口与 `224.0.0.251:5353` 组播监听口，对拆包 PTR 响应自动补发 `SRV`/`TXT`/`A` 查询并跨包合并。
/// Android 上调用前必须持有 `WifiManager.MulticastLock`（Kotlin 侧负责）。
pub fn browse(local: Ipv4Addr, timeout: std::time::Duration) -> crate::Result<Vec<Speaker>> {
    use std::net::SocketAddrV4;
    use std::time::{Duration, Instant};

    let (unicast_sock, bound_ip) = configure_browse_socket(local)?;
    let mcast_sock = configure_multicast_socket(bound_ip);
    let multicast_bound = mcast_sock.is_some();

    let mdns_dest = SocketAddrV4::new(MDNS_ADDR, MDNS_PORT);
    for svc in SERVICES {
        unicast_sock.send_to(&build_ptr_query(svc), mdns_dest)?;
    }
    unicast_sock.set_nonblocking(true)?;

    let start = Instant::now();
    let second_round_at = start + Duration::from_millis(160);
    let deadline = start + timeout;
    let mut second_round_sent = false;
    let mut collector = DiscoveryCollector::new();
    let mut unicast_pkts: usize = 0;
    let mut mcast_pkts: usize = 0;
    let mut followups_sent: usize = 0;
    let mut buf = vec![0u8; 16 * 1024];

    while Instant::now() < deadline {
        if !second_round_sent && Instant::now() >= second_round_at {
            for svc in SERVICES {
                if let Err(e) = unicast_sock.send_to(&build_ptr_query(svc), mdns_dest) {
                    log::debug!("mDNS round-2 PTR send failed: {e}");
                }
            }
            second_round_sent = true;
        }

        let mut drained_any = false;

        // 1) Drain unicast ephemeral socket
        loop {
            match unicast_sock.recv_from(&mut buf) {
                Ok((n, std::net::SocketAddr::V4(from))) => {
                    drained_any = true;
                    unicast_pkts += 1;
                    let followups = collector.ingest_packet(&buf[..n], Some(*from.ip()));
                    for q in followups {
                        if followups_sent >= MAX_FOLLOWUP_QUERIES {
                            break;
                        }
                        if unicast_sock.send_to(&q, mdns_dest).is_ok() {
                            followups_sent += 1;
                        }
                    }
                }
                Ok(_) => {
                    drained_any = true;
                }
                Err(e)
                    if matches!(
                        e.kind(),
                        std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut
                    ) =>
                {
                    break;
                }
                Err(e) => return Err(e.into()),
            }
        }

        // 2) Drain multicast 224.0.0.251:5353 socket (if bound)
        if let Some(ref msock) = mcast_sock {
            loop {
                match msock.recv_from(&mut buf) {
                    Ok((n, std::net::SocketAddr::V4(from))) => {
                        drained_any = true;
                        if !is_response_packet(&buf[..n]) {
                            continue;
                        }
                        mcast_pkts += 1;
                        let followups = collector.ingest_packet(&buf[..n], Some(*from.ip()));
                        for q in followups {
                            if followups_sent >= MAX_FOLLOWUP_QUERIES {
                                break;
                            }
                            if unicast_sock.send_to(&q, mdns_dest).is_ok() {
                                followups_sent += 1;
                            }
                        }
                    }
                    Ok(_) => {
                        drained_any = true;
                    }
                    Err(e)
                        if matches!(
                            e.kind(),
                            std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut
                        ) =>
                    {
                        break;
                    }
                    Err(e) => {
                        log::debug!("mDNS multicast recv error: {e}");
                        break;
                    }
                }
            }
        }

        if !drained_any {
            let now = Instant::now();
            if now >= deadline {
                break;
            }
            let remaining = deadline.saturating_duration_since(now);
            std::thread::sleep(remaining.min(Duration::from_millis(15)));
        }
    }

    let speakers = collector.finish();
    log::info!(
        "mDNS browse done: multicast_bound={} unicast_pkts={} mcast_pkts={} followups_sent={} speakers={}",
        multicast_bound,
        unicast_pkts,
        mcast_pkts,
        followups_sent,
        speakers.len(),
    );
    for s in &speakers {
        if s.is_mi_connect() && !s.advertises_miplay() {
            let keys = s.safe_txt_key_names();
            log::info!(
                "mDNS _mi-connect speaker without apps=5: model={} srv_port={:?} apps={} txt_keys=[{}]",
                redact_model_for_log(s.model()),
                s.srv_port,
                redact_apps_for_log(s.apps_raw()),
                keys.join(","),
            );
        }
    }

    Ok(speakers)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn encode_dns_name(out: &mut Vec<u8>, name: &str) {
        for label in name.trim_end_matches('.').split('.') {
            if label.is_empty() {
                continue;
            }
            out.push(label.len() as u8);
            out.extend_from_slice(label.as_bytes());
        }
        out.push(0);
    }

    fn push_rr(out: &mut Vec<u8>, owner: &str, rtype: u16, rdata: &[u8]) {
        encode_dns_name(out, owner);
        out.extend_from_slice(&rtype.to_be_bytes());
        out.extend_from_slice(&1u16.to_be_bytes()); // CLASS IN
        out.extend_from_slice(&120u32.to_be_bytes()); // TTL
        out.extend_from_slice(&(rdata.len() as u16).to_be_bytes());
        out.extend_from_slice(rdata);
    }

    fn build_response_packet(records: &[(&str, u16, Vec<u8>)]) -> Vec<u8> {
        let mut p = Vec::new();
        p.extend_from_slice(&0u16.to_be_bytes()); // ID
        p.extend_from_slice(&0x8400u16.to_be_bytes()); // QR=1, AA=1
        p.extend_from_slice(&0u16.to_be_bytes()); // QDCOUNT
        p.extend_from_slice(&(records.len() as u16).to_be_bytes()); // ANCOUNT
        p.extend_from_slice(&0u16.to_be_bytes()); // NSCOUNT
        p.extend_from_slice(&0u16.to_be_bytes()); // ARCOUNT
        for (owner, rtype, rdata) in records {
            push_rr(&mut p, owner, *rtype, rdata);
        }
        p
    }

    fn txt_rdata(entries: &[&str]) -> Vec<u8> {
        let mut out = Vec::new();
        for e in entries {
            out.push(e.len() as u8);
            out.extend_from_slice(e.as_bytes());
        }
        out
    }

    fn srv_rdata(port: u16, target: &str) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(&0u16.to_be_bytes()); // priority
        out.extend_from_slice(&0u16.to_be_bytes()); // weight
        out.extend_from_slice(&port.to_be_bytes());
        encode_dns_name(&mut out, target);
        out
    }

    fn ptr_rdata(instance: &str) -> Vec<u8> {
        let mut out = Vec::new();
        encode_dns_name(&mut out, instance);
        out
    }

    fn query_qtype_and_qclass(packet: &[u8]) -> (String, u16, u16) {
        let (name, next) = read_name(packet, 12).expect("valid question name");
        let qtype = read_u16(packet, next).expect("qtype");
        let qclass = read_u16(packet, next + 2).expect("qclass");
        (name, qtype, qclass)
    }

    #[test]
    fn query_shape_uses_rfc6762_legacy_qclass_0x0001() {
        let q = build_ptr_query(SERVICE_MI_CONNECT);
        assert_eq!(&q[12..24], b"\x0b_mi-connect");
        assert_eq!(&q[q.len() - 4..], &[0, 12, 0x00, 1]);
        let (name, qtype, qclass) = query_qtype_and_qclass(&q);
        assert_eq!(name, SERVICE_MI_CONNECT);
        assert_eq!(qtype, QTYPE_PTR);
        assert_eq!(qclass, 0x0001);
    }

    #[test]
    fn split_packet_ptr_then_srv_txt_a_triggers_followups_and_merges_cleanly() {
        let src_ip: Ipv4Addr = "192.0.2.88".parse().unwrap();
        let instance = "Redmi-X08C._mi-connect._udp.local";
        let host = "X08C-1234.local";
        let mut collector = DiscoveryCollector::new();

        // Packet 1: PTR-only response (classic Android mdnsd/JmDNS two-step reply)
        let pkt1 = build_response_packet(&[(SERVICE_MI_CONNECT, QTYPE_PTR, ptr_rdata(instance))]);
        let followups1 = collector.ingest_packet(&pkt1, Some(src_ip));
        assert_eq!(followups1.len(), 2);
        let parsed_f1: Vec<_> = followups1.iter().map(|q| query_qtype_and_qclass(q)).collect();
        assert!(parsed_f1.contains(&(instance.to_string(), QTYPE_SRV, 0x0001)));
        assert!(parsed_f1.contains(&(instance.to_string(), QTYPE_TXT, 0x0001)));

        // Re-ingesting duplicate PTR must not spam follow-up queries
        assert!(collector.ingest_packet(&pkt1, Some(src_ip)).is_empty());

        // Packet 2: SRV + TXT (without A record yet) -> should trigger A query for target host
        let pkt2 = build_response_packet(&[
            (instance, QTYPE_SRV, srv_rdata(56666, host)),
            (
                instance,
                QTYPE_TXT,
                txt_rdata(&["name=Redmi 小爱触屏音箱 8", "apps=[5]", "model=X08C"]),
            ),
        ]);
        let followups2 = collector.ingest_packet(&pkt2, Some(src_ip));
        assert_eq!(followups2.len(), 1);
        assert_eq!(
            query_qtype_and_qclass(&followups2[0]),
            (host.to_string(), QTYPE_A, 0x0001)
        );

        // Packet 3: A record arrives with final IPv4
        let resolved_ip: Ipv4Addr = "192.0.2.89".parse().unwrap();
        let pkt3 = build_response_packet(&[(host, QTYPE_A, resolved_ip.octets().to_vec())]);
        assert!(collector.ingest_packet(&pkt3, Some(src_ip)).is_empty());

        let speakers = collector.finish();
        assert_eq!(speakers.len(), 1);
        let s = &speakers[0];
        assert_eq!(s.ipv4, Some(resolved_ip));
        assert_eq!(s.srv_port, Some(56666));
        assert_eq!(s.display_name(), "Redmi 小爱触屏音箱 8");
        assert_eq!(s.model().as_deref(), Some("X08C"));
        assert!(s.advertises_miplay());
        assert!(s.is_mi_connect());
        assert_eq!(s.service_type(), SERVICE_MI_CONNECT);
        assert_eq!(s.apps_raw(), "[5]");

        // Verify device_catalog marks the merged X08C as castable & visible_by_default
        let row = crate::device_catalog::from_speaker(resolved_ip, s);
        assert!(row.device.castable);
        assert!(row.visible_by_default);
        assert_eq!(row.device.kind, crate::device_catalog::DeviceKind::Speaker);
    }

    #[test]
    fn case_insensitive_dns_labels_and_mixed_case_txt_keys_parse_and_classify() {
        let ip: Ipv4Addr = "192.0.2.90".parse().unwrap();
        let pkt = build_response_packet(&[
            (
                "_MI-CONNECT._UDP.LOCAL",
                QTYPE_PTR,
                ptr_rdata("Redmi-Touch8._MI-CONNECT._UDP.LOCAL"),
            ),
            (
                "REDMI-TOUCH8._mi-connect._udp.LOCAL",
                QTYPE_SRV,
                srv_rdata(56666, "X08C-ABCD.LOCAL"),
            ),
            (
                "redmi-touch8._MI-CONNECT._UDP.local",
                QTYPE_TXT,
                txt_rdata(&[
                    "Apps=[5]",
                    "Name=Redmi 小爱触屏音箱 8",
                    "Model=X08C",
                    "Mac=AA:BB:CC:DD:EE:FF",
                    "idHash=deadbeef",
                ]),
            ),
            ("x08c-abcd.local", QTYPE_A, ip.octets().to_vec()),
        ]);

        // Both single-packet parse_response and DiscoveryCollector must handle mixed case cleanly
        let parsed = parse_response(&pkt, SERVICE_MI_CONNECT, None);
        assert_eq!(parsed.len(), 1);
        assert_eq!(parsed[0].ipv4, Some(ip));
        assert_eq!(parsed[0].display_name(), "Redmi 小爱触屏音箱 8");
        assert_eq!(parsed[0].model().as_deref(), Some("X08C"));
        assert!(parsed[0].advertises_miplay());
        assert_eq!(parsed[0].service_type(), SERVICE_MI_CONNECT);

        let mut collector = DiscoveryCollector::new();
        assert!(collector.ingest_packet(&pkt, None).is_empty());
        let speakers = collector.finish();
        assert_eq!(speakers.len(), 1);
        assert_eq!(speakers[0].ipv4, Some(ip));
        assert!(speakers[0].advertises_miplay());
        assert_eq!(speakers[0].display_name(), "Redmi 小爱触屏音箱 8");
        assert_eq!(speakers[0].model().as_deref(), Some("X08C"));

        // Safe TXT key names expose only lowercase key names, never values (no MAC/idHash payload)
        let keys = speakers[0].safe_txt_key_names();
        assert_eq!(keys, vec!["apps", "idhash", "mac", "model", "name"]);
        assert!(!keys.iter().any(|k| k.contains("AA:BB") || k.contains("deadbeef")));
    }

    #[test]
    fn collector_ignores_query_packets_with_qr_zero() {
        let mut collector = DiscoveryCollector::new();
        let q = build_ptr_query(SERVICE_MI_CONNECT);
        assert!(collector
            .ingest_packet(&q, Some("192.0.2.10".parse().unwrap()))
            .is_empty());
        assert!(collector.finish().is_empty());
    }

    #[test]
    fn merge_speaker_same_service_is_additive_across_split_packets() {
        let ip: Ipv4Addr = "192.0.2.77".parse().unwrap();
        let mut pkt1_srv = Speaker {
            instance: "Redmi-X08C._mi-connect._udp.local".into(),
            friendly_name: "Redmi-X08C".into(),
            ipv4: Some(ip),
            srv_port: Some(56666),
            txt: BTreeMap::from([
                ("_service".into(), SERVICE_MI_CONNECT.into()),
                ("_host".into(), "X08C-1234.local".into()),
            ]),
        };
        let pkt2_txt = Speaker {
            instance: "Redmi-X08C._mi-connect._udp.local".into(),
            friendly_name: "Redmi 小爱触屏音箱 8".into(),
            ipv4: Some(ip),
            srv_port: None,
            txt: BTreeMap::from([
                ("_service".into(), SERVICE_MI_CONNECT.into()),
                ("apps".into(), "[5]".into()),
                ("name".into(), "Redmi 小爱触屏音箱 8".into()),
            ]),
        };
        merge_speaker(&mut pkt1_srv, pkt2_txt);
        assert!(pkt1_srv.advertises_miplay());
        assert_eq!(pkt1_srv.srv_port, Some(56666));
        assert_eq!(pkt1_srv.model().as_deref(), Some("X08C"));
        assert_eq!(pkt1_srv.display_name(), "Redmi 小爱触屏音箱 8");
    }

    #[test]
    fn merge_speaker_prefers_mi_connect_over_lyra() {
        let ip: Ipv4Addr = "192.0.2.34".parse().unwrap();
        let mut lyra = Speaker {
            instance: "A1B2C3D4._lyra-mdns._udp.local".into(),
            friendly_name: "A1B2C3D4".into(),
            ipv4: Some(ip),
            srv_port: Some(5353),
            txt: BTreeMap::from([("_service".into(), SERVICE_LYRA.into()), ("_host".into(), "A1B2C3D4.local".into())]),
        };
        let mi = Speaker {
            instance: "小爱音箱-0001._mi-connect._udp.local".into(),
            friendly_name: "小爱音箱-0001".into(),
            ipv4: Some(ip),
            srv_port: Some(56666),
            txt: BTreeMap::from([
                ("_service".into(), SERVICE_MI_CONNECT.into()),
                ("_host".into(), "L17A-1915.local".into()),
                ("apps".into(), "[5]".into()),
                ("name".into(), "小爱音箱-0001".into()),
            ]),
        };
        merge_speaker(&mut lyra, mi.clone());
        assert!(lyra.advertises_miplay());
        assert_eq!(lyra.display_name(), "小爱音箱-0001");
        assert_eq!(lyra.service_type(), SERVICE_MI_CONNECT);
        assert_eq!(lyra.model().as_deref(), Some("L17A"));

        let mut mi_first = mi;
        let lyra_late = Speaker {
            instance: "A1B2C3D4._lyra-mdns._udp.local".into(),
            friendly_name: "A1B2C3D4".into(),
            ipv4: Some(ip),
            srv_port: Some(5353),
            txt: BTreeMap::from([("_service".into(), SERVICE_LYRA.into())]),
        };
        merge_speaker(&mut mi_first, lyra_late);
        assert!(mi_first.advertises_miplay());
        assert_eq!(mi_first.display_name(), "小爱音箱-0001");
        assert_eq!(mi_first.model().as_deref(), Some("L17A"));
    }

    #[test]
    fn format_discover_line_includes_service_and_apps() {
        let ip: Ipv4Addr = "192.0.2.182".parse().unwrap();
        let lyra = Speaker {
            instance: "A1B2C3D4._lyra-mdns._udp.local".into(),
            friendly_name: "A1B2C3D4".into(),
            ipv4: Some(ip),
            srv_port: Some(5353),
            txt: BTreeMap::from([
                ("_service".into(), SERVICE_LYRA.into()),
                ("_host".into(), "A1B2C3D4.local".into()),
            ]),
        };
        assert_eq!(
            lyra.format_discover_line(ip),
            "192.0.2.182\tA1B2C3D4\tA1B2C3D4\t0\t_lyra-mdns._udp.local\t"
        );
    }

    #[test]
    fn redact_helpers_hide_hex_ids_and_unexpected_apps_values() {
        assert_eq!(redact_model_for_log(Some("X08C".into())), "X08C");
        assert_eq!(redact_model_for_log(Some("L17A".into())), "L17A");
        assert_eq!(redact_model_for_log(Some("AABBCCDDEEFF".into())), "<redacted>");
        assert_eq!(redact_model_for_log(Some("AA:BB:CC:DD:EE:FF".into())), "<redacted>");
        assert_eq!(redact_apps_for_log("[1, 2]"), "[1, 2]");
        assert_eq!(redact_apps_for_log(""), "none");
        assert_eq!(redact_apps_for_log("secret=token"), "<redacted>");
    }

    #[test]
    fn configure_browse_socket_sets_multicast_if_and_ttl_for_specific_local_ip() {
        let (sock, bound_ip) = configure_browse_socket(Ipv4Addr::LOCALHOST).unwrap();
        assert_eq!(bound_ip, Ipv4Addr::LOCALHOST);
        #[cfg(any(
            target_os = "linux",
            target_os = "android",
            target_os = "macos",
            target_os = "ios"
        ))]
        assert_eq!(
            multicast_if::get_multicast_if_v4(&sock).unwrap(),
            Ipv4Addr::LOCALHOST
        );
        assert_eq!(sock.multicast_ttl_v4().unwrap(), 255);
    }

    #[test]
    fn configure_browse_socket_falls_back_when_local_ip_unavailable() {
        // RFC 5737 TEST-NET-1 address not assigned to host falls back cleanly to 0.0.0.0
        let unreachable_local = Ipv4Addr::new(192, 0, 2, 254);
        let (sock, bound_ip) = configure_browse_socket(unreachable_local).unwrap();
        assert_eq!(bound_ip, Ipv4Addr::UNSPECIFIED);
        assert_eq!(sock.multicast_ttl_v4().unwrap(), 255);
    }

    #[cfg(any(
        target_os = "linux",
        target_os = "android",
        target_os = "macos",
        target_os = "ios"
    ))]
    #[test]
    fn bind_reusable_udp_v4_binds_ephemeral_port_cleanly() {
        let sock = multicast_if::bind_reusable_udp_v4(0).expect("reusable UDP bind");
        let addr = sock.local_addr().expect("local_addr");
        assert_eq!(addr.ip(), std::net::IpAddr::V4(Ipv4Addr::UNSPECIFIED));
        assert_ne!(addr.port(), 0);
    }
}
