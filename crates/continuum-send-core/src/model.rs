use crate::util::now_unix;
use serde::{Deserialize, Serialize};
use std::net::SocketAddr;

pub const PROTOCOL_VERSION: u32 = 1;
pub const DEFAULT_TCP_PORT: u16 = 53317;
pub const DISCOVERY_PORT: u16 = 53318;
pub const MDNS_PORT: u16 = 5353;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct DeviceInfo {
    pub device_id: String,
    pub alias: String,
    pub public_key: String,
    pub tls_fingerprint: String,
    pub device_model: Option<String>,
    pub device_type: String,
    pub protocol_version: u32,
    pub tcp_port: u16,
    pub capabilities: Vec<String>,
}

impl DeviceInfo {
    pub fn endpoint(&self, ip: std::net::IpAddr) -> SocketAddr {
        SocketAddr::new(ip, self.tcp_port)
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "kebab-case")]
pub enum PresenceState {
    OnlineNearby,
    OnlineRemote,
    OfflineLastSeen,
    NearbyUnpaired,
}

impl PresenceState {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::OnlineNearby => "online-nearby",
            Self::OnlineRemote => "online-remote",
            Self::OfflineLastSeen => "offline-last-seen",
            Self::NearbyUnpaired => "nearby-unpaired",
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KnownDevice {
    pub info: DeviceInfo,
    pub endpoints: Vec<SocketAddr>,
    pub paired_at_unix: u64,
    pub last_seen_unix: Option<u64>,
    pub last_remote_heartbeat_unix: Option<u64>,
    pub last_discovery_via: Option<String>,
}

impl KnownDevice {
    pub fn new(info: DeviceInfo, endpoint: Option<SocketAddr>) -> Self {
        Self {
            info,
            endpoints: endpoint.into_iter().collect(),
            paired_at_unix: now_unix(),
            last_seen_unix: endpoint.map(|_| now_unix()),
            last_remote_heartbeat_unix: None,
            last_discovery_via: endpoint.map(|_| "pairing".to_string()),
        }
    }

    pub fn observe(&mut self, endpoint: SocketAddr, via: &str) {
        if !self.endpoints.contains(&endpoint) {
            self.endpoints.insert(0, endpoint);
            self.endpoints.truncate(8);
        } else {
            self.endpoints.retain(|e| *e != endpoint);
            self.endpoints.insert(0, endpoint);
        }
        self.last_seen_unix = Some(now_unix());
        self.last_discovery_via = Some(via.to_string());
    }

    pub fn presence(&self, nearby_ttl_secs: u64, remote_ttl_secs: u64) -> PresenceState {
        let now = now_unix();
        if self
            .last_seen_unix
            .map(|t| now.saturating_sub(t) <= nearby_ttl_secs)
            .unwrap_or(false)
        {
            PresenceState::OnlineNearby
        } else if self
            .last_remote_heartbeat_unix
            .map(|t| now.saturating_sub(t) <= remote_ttl_secs)
            .unwrap_or(false)
        {
            PresenceState::OnlineRemote
        } else {
            PresenceState::OfflineLastSeen
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ObservedDevice {
    pub info: DeviceInfo,
    pub endpoint: SocketAddr,
    pub via: String,
    pub observed_at_unix: u64,
    pub paired: bool,
    pub localsend_compatible: bool,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "kebab-case")]
pub enum PayloadKind {
    Image,
    File,
    Clipboard,
    Text,
    Folder,
}

impl PayloadKind {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Image => "image",
            Self::File => "file",
            Self::Clipboard => "clipboard",
            Self::Text => "text",
            Self::Folder => "folder",
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PayloadDescriptor {
    pub kind: PayloadKind,
    pub name: String,
    pub mime_type: String,
    pub size: u64,
    pub sha256: String,
    /// Extra slot-specific metadata, e.g. clipboard formats or text encoding.
    #[serde(default)]
    pub metadata: serde_json::Value,
}
