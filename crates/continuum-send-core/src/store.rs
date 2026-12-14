use crate::model::{KnownDevice, ObservedDevice, PresenceState};
use crate::util::{atomic_write, now_unix, Result};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::fs;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::Mutex;

#[derive(Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct StoreFile {
    known_devices: BTreeMap<String, KnownDevice>,
}

pub struct Store {
    path: PathBuf,
    inner: Mutex<StoreFile>,
}

impl Store {
    pub fn open(data_dir: &std::path::Path) -> Result<Self> {
        fs::create_dir_all(data_dir)?;
        let path = data_dir.join("known-devices.json");
        let inner = if path.exists() {
            serde_json::from_slice(&fs::read(&path)?).unwrap_or_default()
        } else {
            StoreFile::default()
        };
        Ok(Self {
            path,
            inner: Mutex::new(inner),
        })
    }

    fn persist_locked(&self, inner: &StoreFile) -> Result<()> {
        atomic_write(&self.path, &serde_json::to_vec_pretty(inner)?)?;
        Ok(())
    }

    pub fn upsert_known(&self, mut device: KnownDevice) -> Result<()> {
        let mut inner = self.inner.lock().unwrap();
        if let Some(existing) = inner.known_devices.get(&device.info.device_id) {
            device.paired_at_unix = existing.paired_at_unix;
            for endpoint in &existing.endpoints {
                if !device.endpoints.contains(endpoint) {
                    device.endpoints.push(*endpoint);
                }
            }
            if device.last_remote_heartbeat_unix.is_none() {
                device.last_remote_heartbeat_unix = existing.last_remote_heartbeat_unix;
            }
        }
        inner
            .known_devices
            .insert(device.info.device_id.clone(), device);
        self.persist_locked(&inner)
    }

    pub fn known(&self, device_id: &str) -> Option<KnownDevice> {
        self.inner
            .lock()
            .unwrap()
            .known_devices
            .get(device_id)
            .cloned()
    }

    pub fn is_known(&self, device_id: &str) -> bool {
        self.inner
            .lock()
            .unwrap()
            .known_devices
            .contains_key(device_id)
    }

    pub fn known_devices(&self) -> Vec<KnownDevice> {
        self.inner
            .lock()
            .unwrap()
            .known_devices
            .values()
            .cloned()
            .collect()
    }

    pub fn observe_known(&self, device_id: &str, endpoint: SocketAddr, via: &str) -> Result<bool> {
        let mut inner = self.inner.lock().unwrap();
        let Some(device) = inner.known_devices.get_mut(device_id) else {
            return Ok(false);
        };
        device.observe(endpoint, via);
        self.persist_locked(&inner)?;
        Ok(true)
    }

    /// شيل جهاز من المخزن نهائيًا.
    /// بيتنادى لما نكتشف إن جهاز مخزّن هو **نفسنا** (زوجة قديمة أو إصدار قديم حفظنا
    /// غلط) — الجهاز ما ينفعش يظهر في قايمة الأجهزة بتاعته.
    pub fn forget_known(&self, device_id: &str) -> Result<bool> {
        let mut inner = self.inner.lock().unwrap();
        if inner.known_devices.remove(device_id).is_none() {
            return Ok(false);
        }
        self.persist_locked(&inner)?;
        Ok(true)
    }

    pub fn mark_remote_heartbeat(&self, device_id: &str) -> Result<bool> {
        let mut inner = self.inner.lock().unwrap();
        let Some(device) = inner.known_devices.get_mut(device_id) else {
            return Ok(false);
        };
        device.last_remote_heartbeat_unix = Some(now_unix());
        self.persist_locked(&inner)?;
        Ok(true)
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DeviceListEntry {
    pub device_id: String,
    pub alias: String,
    pub presence: PresenceState,
    pub paired: bool,
    pub endpoints: Vec<SocketAddr>,
    pub last_seen_unix: Option<u64>,
    pub last_discovery_via: Option<String>,
    pub localsend_compatible: bool,
}

pub fn merge_device_list(
    known: Vec<KnownDevice>,
    observed: Vec<ObservedDevice>,
    nearby_ttl_secs: u64,
    remote_ttl_secs: u64,
) -> Vec<DeviceListEntry> {
    let mut out = Vec::new();
    let mut seen = std::collections::HashSet::new();
    for device in known {
        seen.insert(device.info.device_id.clone());
        let presence = device.presence(nearby_ttl_secs, remote_ttl_secs);
        out.push(DeviceListEntry {
            device_id: device.info.device_id,
            alias: device.info.alias,
            presence,
            paired: true,
            endpoints: device.endpoints,
            last_seen_unix: device.last_seen_unix,
            last_discovery_via: device.last_discovery_via,
            localsend_compatible: true,
        });
    }
    for device in observed {
        if seen.contains(&device.info.device_id) {
            continue;
        }
        seen.insert(device.info.device_id.clone());
        out.push(DeviceListEntry {
            device_id: device.info.device_id,
            alias: device.info.alias,
            presence: PresenceState::NearbyUnpaired,
            paired: device.paired,
            endpoints: vec![device.endpoint],
            last_seen_unix: Some(device.observed_at_unix),
            last_discovery_via: Some(device.via),
            localsend_compatible: device.localsend_compatible,
        });
    }
    out.sort_by_key(|a| a.alias.to_lowercase());
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::identity::Identity;

    #[test]
    fn known_device_persists_with_presence() {
        let dir = tempfile::tempdir().unwrap();
        let identity = Identity::load_or_create(dir.path(), "peer").unwrap();
        let store = Store::open(dir.path()).unwrap();
        let endpoint: SocketAddr = "127.0.0.1:53317".parse().unwrap();
        store
            .upsert_known(KnownDevice::new(identity.info(53317), Some(endpoint)))
            .unwrap();
        let reopened = Store::open(dir.path()).unwrap();
        let devices = reopened.known_devices();
        assert_eq!(devices.len(), 1);
        assert_eq!(devices[0].presence(60, 60), PresenceState::OnlineNearby);
    }
}
