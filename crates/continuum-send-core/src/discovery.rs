use crate::identity::{device_id_for_public_key, verify_signature, Identity};
use crate::model::{DeviceInfo, ObservedDevice};
use crate::util::{now_unix, random_hex, Result};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};
use std::net::{IpAddr, Ipv4Addr, SocketAddr};

pub const OUR_MULTICAST_GROUP: Ipv4Addr = Ipv4Addr::new(224, 0, 0, 168);
pub const LOCALSEND_MULTICAST_GROUP: Ipv4Addr = Ipv4Addr::new(224, 0, 0, 167);
pub const LOCALSEND_PORT: u16 = 53317;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Announcement {
    pub kind: String,
    pub device: DeviceInfo,
    pub nonce: String,
    pub sent_at_unix: u64,
    pub signature: String,
}

impl Announcement {
    pub fn new(identity: &Identity, tcp_port: u16, kind: &str) -> Result<Self> {
        let device = identity.info(tcp_port);
        let nonce = random_hex(16);
        let sent_at_unix = now_unix();
        let signature = identity.sign(&announcement_transcript(
            &device,
            &nonce,
            sent_at_unix,
            kind,
        ))?;
        Ok(Self {
            kind: kind.to_string(),
            device,
            nonce,
            sent_at_unix,
            signature,
        })
    }

    pub fn verify(&self) -> bool {
        if device_id_for_public_key(&self.device.public_key).as_deref()
            != Some(self.device.device_id.as_str())
        {
            return false;
        }
        verify_signature(
            &self.device.public_key,
            &announcement_transcript(&self.device, &self.nonce, self.sent_at_unix, &self.kind),
            &self.signature,
        )
    }
}

fn announcement_transcript(
    device: &DeviceInfo,
    nonce: &str,
    sent_at_unix: u64,
    kind: &str,
) -> Vec<u8> {
    format!(
        "continuum-share-announce-v1|{}|{}|{}|{}|{}|{}|{}",
        kind,
        device.device_id,
        device.alias,
        device.tcp_port,
        device.tls_fingerprint,
        nonce,
        sent_at_unix
    )
    .into_bytes()
}

/// نتيجة فتح سوكيت واحد — من نظرة واحدة نعرف إذا الطرف مستمع ولا لأ.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SocketStatus {
    /// `tcp` · `udp-discovery` · `mdns` · `localsend`
    pub name: String,
    /// المنفذ اللي طلبناه
    pub port: u16,
    pub ok: bool,
    /// المنفذ اللي اتفتح فعلًا (لو اتفتح)
    pub bound_port: Option<u16>,
    /// الخطأ بالحرف (`EADDRINUSE` وغيره)
    pub error: Option<String>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DiscoveryDiagnostics {
    pub started_at_unix: u64,
    pub finished_at_unix: Option<u64>,
    /// حالة كل سوكيت وقت التشغيل — بتتحط من النواة عند الفتح، مش جزء من المسح
    pub listening: Vec<SocketStatus>,
    pub interfaces: Vec<String>,
    pub interface_changes: Vec<String>,
    pub multicast_sent: usize,
    pub multicast_received: usize,
    pub mdns_queries_sent: usize,
    pub mdns_responses_received: usize,
    pub subnet_probes_sent: usize,
    pub subnet_responses_received: usize,
    pub tcp_probes_sent: usize,
    pub tcp_responses_received: usize,
    pub localsend_announcements_sent: usize,
    pub localsend_announcements_received: usize,
    pub localsend_registers_received: usize,
    pub errors: Vec<String>,
    pub notes: Vec<String>,
    /// آخر طلب استقبال وصل للنواة، ومين بعته، وإيه اللي حصل له.
    /// بيتحط من مسار الاستقبال نفسه، وبيتعرض في تاب الاستقبال في التطبيق.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_inbound: Option<String>,
}

impl DiscoveryDiagnostics {
    pub fn new() -> Self {
        Self {
            started_at_unix: now_unix(),
            ..Default::default()
        }
    }

    pub fn note(&mut self, note: impl Into<String>) {
        let note = note.into();
        if !self.notes.contains(&note) {
            self.notes.push(note);
        }
    }

    pub fn error(&mut self, error: impl Into<String>) {
        let error = error.into();
        if !self.errors.contains(&error) {
            self.errors.push(error);
        }
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RefreshReport {
    pub devices: Vec<ObservedDevice>,
    pub diagnostics: DiscoveryDiagnostics,
}

#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord)]
pub struct InterfaceSnapshot {
    pub name: String,
    pub addr: IpAddr,
    pub netmask: Option<IpAddr>,
    pub is_loopback: bool,
}

impl InterfaceSnapshot {
    pub fn label(&self) -> String {
        match self.netmask {
            Some(mask) => format!("{} {}/{}", self.name, self.addr, mask),
            None => format!("{} {}", self.name, self.addr),
        }
    }
}

pub fn list_interfaces() -> Vec<InterfaceSnapshot> {
    let mut out = Vec::new();
    if let Ok(interfaces) = if_addrs::get_if_addrs() {
        for iface in interfaces {
            let netmask = match &iface.addr {
                if_addrs::IfAddr::V4(v4) => Some(IpAddr::V4(v4.netmask)),
                if_addrs::IfAddr::V6(v6) => Some(IpAddr::V6(v6.netmask)),
            };
            out.push(InterfaceSnapshot {
                name: iface.name.clone(),
                addr: iface.addr.ip(),
                netmask,
                is_loopback: iface.is_loopback(),
            });
        }
    }
    if !out
        .iter()
        .any(|i| i.addr == IpAddr::V4(Ipv4Addr::LOCALHOST))
    {
        out.push(InterfaceSnapshot {
            name: "lo".to_string(),
            addr: IpAddr::V4(Ipv4Addr::LOCALHOST),
            netmask: Some(IpAddr::V4(Ipv4Addr::new(255, 0, 0, 0))),
            is_loopback: true,
        });
    }
    out.sort();
    out.dedup();
    out
}

pub fn subnet_probe_targets(interfaces: &[InterfaceSnapshot], cap: usize) -> Vec<Ipv4Addr> {
    let mut targets = BTreeSet::new();
    targets.insert(Ipv4Addr::LOCALHOST);
    for iface in interfaces {
        let IpAddr::V4(ip) = iface.addr else { continue };
        if ip.is_loopback() {
            continue;
        }
        let mask = match iface.netmask {
            Some(IpAddr::V4(mask)) => u32::from(mask),
            _ => 0xffff_ff00,
        };
        let ip_u32 = u32::from(ip);
        let network = ip_u32 & mask;
        let broadcast = network | !mask;
        let host_count = broadcast.saturating_sub(network).saturating_sub(1);
        if host_count == 0 || host_count > 1024 {
            // For large networks, probe the local /24 only. This keeps refresh
            // bounded on weak hardware and avoids scanning corporate ranges.
            let base = ip_u32 & 0xffff_ff00;
            for host in 1..=254u32 {
                targets.insert(Ipv4Addr::from(base | host));
                if targets.len() >= cap {
                    return targets.into_iter().collect();
                }
            }
        } else {
            for addr in (network + 1)..broadcast {
                targets.insert(Ipv4Addr::from(addr));
                if targets.len() >= cap {
                    return targets.into_iter().collect();
                }
            }
        }
    }
    targets.into_iter().collect()
}

// ---------- Minimal mDNS / DNS-SD codec ----------

pub const MDNS_SERVICE: &str = "_continuum-share._tcp.local";

fn encode_dns_name(out: &mut Vec<u8>, name: &str) {
    for label in name.trim_end_matches('.').split('.') {
        out.push(label.len() as u8);
        out.extend_from_slice(label.as_bytes());
    }
    out.push(0);
}

fn decode_dns_name(packet: &[u8], mut offset: usize) -> Result<(String, usize)> {
    let mut labels = Vec::new();
    let mut jumped = false;
    let mut next_offset = offset;
    let mut guard = 0;
    loop {
        guard += 1;
        if guard > 64 || offset >= packet.len() {
            return Err("invalid DNS name".into());
        }
        let len = packet[offset] as usize;
        if len == 0 {
            if !jumped {
                next_offset = offset + 1;
            }
            break;
        }
        if len & 0xc0 == 0xc0 {
            if offset + 1 >= packet.len() {
                return Err("invalid DNS compression pointer".into());
            }
            let pointer = ((len & 0x3f) << 8) | packet[offset + 1] as usize;
            if !jumped {
                next_offset = offset + 2;
            }
            offset = pointer;
            jumped = true;
            continue;
        }
        if len & 0xc0 != 0 || offset + 1 + len > packet.len() {
            return Err("invalid DNS label".into());
        }
        labels.push(String::from_utf8_lossy(&packet[offset + 1..offset + 1 + len]).into_owned());
        offset += 1 + len;
    }
    Ok((labels.join("."), next_offset))
}

pub fn mdns_query_packet() -> Vec<u8> {
    let mut packet = Vec::new();
    packet.extend_from_slice(&0u16.to_be_bytes()); // id
    packet.extend_from_slice(&0u16.to_be_bytes()); // flags: query
    packet.extend_from_slice(&1u16.to_be_bytes()); // qdcount
    packet.extend_from_slice(&0u16.to_be_bytes());
    packet.extend_from_slice(&0u16.to_be_bytes());
    packet.extend_from_slice(&0u16.to_be_bytes());
    encode_dns_name(&mut packet, MDNS_SERVICE);
    packet.extend_from_slice(&12u16.to_be_bytes()); // PTR
    packet.extend_from_slice(&1u16.to_be_bytes()); // IN
    packet
}

#[derive(Debug, Clone)]
pub struct MdnsAdvertisement {
    pub instance: String,
    pub host: String,
    pub port: u16,
    pub txt: BTreeMap<String, String>,
    pub addresses: Vec<Ipv4Addr>,
}

pub fn mdns_response_packet(advertisement: &MdnsAdvertisement) -> Vec<u8> {
    let mut packet = Vec::new();
    packet.extend_from_slice(&0u16.to_be_bytes());
    packet.extend_from_slice(&0x8400u16.to_be_bytes()); // response + authoritative
    packet.extend_from_slice(&0u16.to_be_bytes());
    let answer_count = 1 + 1 + 1 + advertisement.addresses.len();
    packet.extend_from_slice(&(answer_count as u16).to_be_bytes());
    packet.extend_from_slice(&0u16.to_be_bytes());
    packet.extend_from_slice(&0u16.to_be_bytes());

    // PTR service -> instance
    encode_dns_name(&mut packet, MDNS_SERVICE);
    packet.extend_from_slice(&12u16.to_be_bytes());
    packet.extend_from_slice(&1u16.to_be_bytes());
    packet.extend_from_slice(&120u32.to_be_bytes());
    let mut rdata = Vec::new();
    encode_dns_name(&mut rdata, &advertisement.instance);
    packet.extend_from_slice(&(rdata.len() as u16).to_be_bytes());
    packet.extend_from_slice(&rdata);

    // SRV instance -> host:port
    encode_dns_name(&mut packet, &advertisement.instance);
    packet.extend_from_slice(&33u16.to_be_bytes());
    packet.extend_from_slice(&0x8001u16.to_be_bytes()); // cache-flush + IN
    packet.extend_from_slice(&120u32.to_be_bytes());
    let mut rdata = Vec::new();
    rdata.extend_from_slice(&0u16.to_be_bytes());
    rdata.extend_from_slice(&0u16.to_be_bytes());
    rdata.extend_from_slice(&advertisement.port.to_be_bytes());
    encode_dns_name(&mut rdata, &advertisement.host);
    packet.extend_from_slice(&(rdata.len() as u16).to_be_bytes());
    packet.extend_from_slice(&rdata);

    // TXT instance -> key=value strings
    encode_dns_name(&mut packet, &advertisement.instance);
    packet.extend_from_slice(&16u16.to_be_bytes());
    packet.extend_from_slice(&0x8001u16.to_be_bytes());
    packet.extend_from_slice(&120u32.to_be_bytes());
    let mut rdata = Vec::new();
    for (key, value) in &advertisement.txt {
        let item = format!("{key}={value}");
        rdata.push(item.len().min(255) as u8);
        rdata.extend_from_slice(&item.as_bytes()[..item.len().min(255)]);
    }
    if rdata.is_empty() {
        rdata.push(0);
    }
    packet.extend_from_slice(&(rdata.len() as u16).to_be_bytes());
    packet.extend_from_slice(&rdata);

    // A host -> addresses
    for addr in &advertisement.addresses {
        encode_dns_name(&mut packet, &advertisement.host);
        packet.extend_from_slice(&1u16.to_be_bytes());
        packet.extend_from_slice(&0x8001u16.to_be_bytes());
        packet.extend_from_slice(&120u32.to_be_bytes());
        packet.extend_from_slice(&4u16.to_be_bytes());
        packet.extend_from_slice(&addr.octets());
    }
    packet
}

pub fn parse_mdns_packet(packet: &[u8]) -> Result<Option<MdnsAdvertisement>> {
    if packet.len() < 12 {
        return Ok(None);
    }
    let flags = u16::from_be_bytes(packet[2..4].try_into().unwrap());
    let qd = u16::from_be_bytes(packet[4..6].try_into().unwrap()) as usize;
    let an = u16::from_be_bytes(packet[6..8].try_into().unwrap()) as usize;
    let ns = u16::from_be_bytes(packet[8..10].try_into().unwrap()) as usize;
    let ar = u16::from_be_bytes(packet[10..12].try_into().unwrap()) as usize;
    let is_response = flags & 0x8000 != 0;
    let mut offset = 12usize;
    for _ in 0..qd {
        let (_, next) = decode_dns_name(packet, offset)?;
        offset = next + 4;
        if offset > packet.len() {
            return Err("short mDNS question".into());
        }
    }
    if !is_response {
        return Ok(None);
    }
    let mut instance = String::new();
    let mut host = String::new();
    let mut port = 0u16;
    let mut txt = BTreeMap::new();
    let mut addresses = Vec::new();
    for _ in 0..(an + ns + ar) {
        let (name, next) = decode_dns_name(packet, offset)?;
        offset = next;
        if offset + 10 > packet.len() {
            return Err("short mDNS record".into());
        }
        let rtype = u16::from_be_bytes(packet[offset..offset + 2].try_into().unwrap());
        let rdlen =
            u16::from_be_bytes(packet[offset + 8..offset + 10].try_into().unwrap()) as usize;
        offset += 10;
        if offset + rdlen > packet.len() {
            return Err("short mDNS rdata".into());
        }
        let rdata_start = offset;
        match rtype {
            12 if same_service(&name) => {
                let (target, _) = decode_dns_name(packet, rdata_start)?;
                instance = target;
            }
            33 => {
                if rdlen >= 7 {
                    port = u16::from_be_bytes(
                        packet[rdata_start + 4..rdata_start + 6].try_into().unwrap(),
                    );
                    let (target, _) = decode_dns_name(packet, rdata_start + 6)?;
                    host = target;
                    if instance.is_empty() {
                        instance = name.clone();
                    }
                }
            }
            16 => {
                let mut pos = rdata_start;
                while pos < rdata_start + rdlen {
                    let len = packet[pos] as usize;
                    pos += 1;
                    if pos + len > rdata_start + rdlen {
                        break;
                    }
                    let item = String::from_utf8_lossy(&packet[pos..pos + len]).into_owned();
                    if let Some((k, v)) = item.split_once('=') {
                        txt.insert(k.to_string(), v.to_string());
                    }
                    pos += len;
                }
                if instance.is_empty() {
                    instance = name.clone();
                }
            }
            1 if rdlen == 4 => {
                addresses.push(Ipv4Addr::new(
                    packet[rdata_start],
                    packet[rdata_start + 1],
                    packet[rdata_start + 2],
                    packet[rdata_start + 3],
                ));
                if host.is_empty() {
                    host = name.clone();
                }
            }
            _ => {}
        }
        offset += rdlen;
    }
    if port == 0 && txt.is_empty() {
        return Ok(None);
    }
    Ok(Some(MdnsAdvertisement {
        instance,
        host,
        port,
        txt,
        addresses,
    }))
}

/// أسماء DNS-SD مش حساسة لحالة الأحرف، وساعات بتيجي بنقطة في الآخر —
/// المقارنة الحرفية كانت بترمي إعلانات سليمة بصمت.
pub fn same_service(name: &str) -> bool {
    name.trim_end_matches('.')
        .eq_ignore_ascii_case(MDNS_SERVICE.trim_end_matches('.'))
}

pub fn is_mdns_query_for_us(packet: &[u8]) -> bool {
    if packet.len() < 12 {
        return false;
    }
    let flags = u16::from_be_bytes(packet[2..4].try_into().unwrap());
    if flags & 0x8000 != 0 {
        return false;
    }
    decode_dns_name(packet, 12)
        .map(|(name, _)| same_service(&name))
        .unwrap_or(false)
}

pub fn observed_from_announcement(
    announcement: Announcement,
    source: SocketAddr,
    via: &str,
    paired: bool,
) -> ObservedDevice {
    let endpoint = SocketAddr::new(source.ip(), announcement.device.tcp_port);
    ObservedDevice {
        info: announcement.device,
        endpoint,
        via: via.to_string(),
        observed_at_unix: now_unix(),
        paired,
        localsend_compatible: true,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mdns_round_trip() {
        let mut txt = BTreeMap::new();
        txt.insert("id".into(), "abc".into());
        txt.insert("alias".into(), "PC".into());
        let ad = MdnsAdvertisement {
            instance: "PC._continuum-share._tcp.local".into(),
            host: "pc.local".into(),
            port: 53317,
            txt,
            addresses: vec![Ipv4Addr::new(192, 168, 1, 5)],
        };
        let packet = mdns_response_packet(&ad);
        let parsed = parse_mdns_packet(&packet).unwrap().unwrap();
        assert_eq!(parsed.port, 53317);
        assert_eq!(parsed.txt.get("id").unwrap(), "abc");
        assert_eq!(parsed.addresses[0], Ipv4Addr::new(192, 168, 1, 5));
        assert!(is_mdns_query_for_us(&mdns_query_packet()));
    }

    #[test]
    fn subnet_targets_are_bounded() {
        let interfaces = vec![InterfaceSnapshot {
            name: "eth0".into(),
            addr: "10.0.0.5".parse().unwrap(),
            netmask: Some("255.0.0.0".parse().unwrap()),
            is_loopback: false,
        }];
        let targets = subnet_probe_targets(&interfaces, 300);
        assert!(targets.len() <= 300);
        assert!(targets.contains(&Ipv4Addr::LOCALHOST));
    }
}
