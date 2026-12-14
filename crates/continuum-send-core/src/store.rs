use crate::model::{DeviceInfo, KnownDevice, ObservedDevice, PresenceState};
use crate::util::{atomic_write, now_unix, Result};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, HashMap};
use std::fs;
use std::net::{IpAddr, SocketAddr};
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
            // العنوان الجديد هو الأول (KnownDevice::new بيبدأ بيه) والقديم وراه،
            // فالقايمة جديدة-الأول. بنحافظ على سقف observe() بعد الدمج.
            device.endpoints.truncate(8);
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

/// مفتاح الهوية اللي اللهجتين بيتفقوا عليه: بصمة شهادة TLS.
/// نفس الجهاز بيوصلنا باسمين: `sha256(pubkey)` في لهجتنا و`localsend:<fingerprint>`
/// في لهجة LocalSend. الدمج بالـdevice_id بس كان بيخلّي الجهاز الواحد صفّين.
fn identity_key(info: &DeviceInfo) -> String {
    let fingerprint = info.tls_fingerprint.trim();
    if fingerprint.is_empty() {
        info.device_id.clone()
    } else {
        fingerprint.to_ascii_lowercase()
    }
}

/// نفس شبكة /24؟ عنوان على شبكة تانية مش العنوان اللي الجهاز بيتشاف بيه دلوقتي.
fn same_subnet(a: SocketAddr, b: SocketAddr) -> bool {
    match (a.ip(), b.ip()) {
        (IpAddr::V4(a), IpAddr::V4(b)) => {
            let (a, b) = (a.octets(), b.octets());
            a[0] == b[0] && a[1] == b[1] && a[2] == b[2]
        }
        _ => false,
    }
}

/// دمج صفّين مخزّنين لنفس البصمة (زوجة قديمة اتحفظت باللهجة التانية).
/// الصف الأول (المربوط) بيفضل بهويته: معرّفه هو مفتاح الزوجة والمفتاح المخزّن،
/// فمفيش زوجة ولا سر بيتضيّع من الدمج — التاني بيضيف عناوينه بس.
fn absorb_entry(entry: &mut DeviceListEntry, other: DeviceListEntry) {
    entry.paired |= other.paired;
    for endpoint in other.endpoints {
        if !entry.endpoints.contains(&endpoint) {
            entry.endpoints.push(endpoint);
        }
    }
    entry.localsend_compatible |= other.localsend_compatible;
    if other.last_seen_unix > entry.last_seen_unix {
        entry.last_seen_unix = other.last_seen_unix;
    }
    if entry.last_discovery_via.is_none() {
        entry.last_discovery_via = other.last_discovery_via;
    }
    if entry.presence != PresenceState::OnlineNearby && other.presence == PresenceState::OnlineNearby {
        entry.presence = PresenceState::OnlineNearby;
    }
    if entry.alias.trim().is_empty() {
        entry.alias = other.alias;
    }
}

/// دمج جهاز شفناه دلوقتي على صف موجود.
/// العنوان اللي وصلت منه الشوفة هو العنوان الحي، فبيتقدم القايمة كلها، وأي عنوان
/// على شبكة تانية بيتشال من القايمة (مش من المخزن) طول ما الشوفة لسه طازة.
fn absorb_observation(entry: &mut DeviceListEntry, device: &ObservedDevice, nearby_ttl_secs: u64) {
    let fresh = now_unix().saturating_sub(device.observed_at_unix) <= nearby_ttl_secs;
    let mut endpoints = Vec::with_capacity(entry.endpoints.len() + 1);
    endpoints.push(device.endpoint);
    for endpoint in &entry.endpoints {
        if *endpoint == device.endpoint || endpoints.contains(endpoint) {
            continue;
        }
        if fresh && !same_subnet(*endpoint, device.endpoint) {
            continue;
        }
        endpoints.push(*endpoint);
    }
    entry.endpoints = endpoints;
    entry.localsend_compatible |= device.localsend_compatible;
    let seen = entry.last_seen_unix.unwrap_or(0).max(device.observed_at_unix);
    entry.last_seen_unix = Some(seen);
    if entry.last_discovery_via.is_none() {
        entry.last_discovery_via = Some(device.via.clone());
    }
    if now_unix().saturating_sub(seen) <= nearby_ttl_secs {
        entry.presence = PresenceState::OnlineNearby;
    }
}

pub fn merge_device_list(
    known: Vec<KnownDevice>,
    observed: Vec<ObservedDevice>,
    nearby_ttl_secs: u64,
    remote_ttl_secs: u64,
) -> Vec<DeviceListEntry> {
    let mut out: Vec<DeviceListEntry> = Vec::new();
    let mut index: HashMap<String, usize> = HashMap::new();
    for device in known {
        let key = identity_key(&device.info);
        let presence = device.presence(nearby_ttl_secs, remote_ttl_secs);
        let entry = DeviceListEntry {
            device_id: device.info.device_id,
            alias: device.info.alias,
            presence,
            paired: true,
            endpoints: device.endpoints,
            last_seen_unix: device.last_seen_unix,
            last_discovery_via: device.last_discovery_via,
            localsend_compatible: true,
        };
        match index.get(&key) {
            Some(&existing) => absorb_entry(&mut out[existing], entry),
            None => {
                index.insert(key, out.len());
                out.push(entry);
            }
        }
    }
    let mut observed = observed;
    // الصف اللي معاه مفتاح عام (لهجتنا) هو الأصل: بيتحقق وبيتربط. صف LocalSend
    // بيضيف عنوانه وعلامة التوافق بس، فبيتجمّع تحته.
    observed.sort_by_key(|device| device.info.public_key.trim().is_empty());
    for device in observed {
        let key = identity_key(&device.info);
        match index.get(&key) {
            Some(&existing) => absorb_observation(&mut out[existing], &device, nearby_ttl_secs),
            None => {
                let entry = DeviceListEntry {
                    device_id: device.info.device_id.clone(),
                    alias: device.info.alias.clone(),
                    presence: PresenceState::NearbyUnpaired,
                    paired: device.paired,
                    endpoints: vec![device.endpoint],
                    last_seen_unix: Some(device.observed_at_unix),
                    last_discovery_via: Some(device.via.clone()),
                    localsend_compatible: device.localsend_compatible,
                };
                index.insert(key, out.len());
                out.push(entry);
            }
        }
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

    fn localsend_sibling(info: &crate::model::DeviceInfo) -> crate::model::DeviceInfo {
        let mut sibling = info.clone();
        sibling.device_id = format!(
            "localsend:{}",
            info.tls_fingerprint.to_ascii_lowercase()
        );
        sibling.public_key = String::new();
        sibling
    }

    #[test]
    fn paired_row_absorbs_localsend_row_of_the_same_fingerprint() {
        let dir = tempfile::tempdir().unwrap();
        let identity = Identity::load_or_create(dir.path(), "peer").unwrap();
        let info = identity.info(53317);
        let mut known = KnownDevice::new(info.clone(), Some("192.168.1.10:53317".parse().unwrap()));
        // زوجة اتحفظت على شبكة قديمة: العنوان ده مش العنوان اللي بنشوفه بيه دلوقتي
        known.endpoints.push("10.0.0.5:53317".parse().unwrap());
        let live: SocketAddr = "192.168.49.1:53317".parse().unwrap();
        let row = ObservedDevice {
            info: localsend_sibling(&info),
            endpoint: live,
            via: "localsend-mdns".to_string(),
            observed_at_unix: now_unix(),
            paired: false,
            localsend_compatible: true,
        };
        let list = merge_device_list(vec![known], vec![row], 90, 180);
        assert_eq!(list.len(), 1, "الجهاز الواحد لازم يطلع صف واحد");
        assert_eq!(list[0].device_id, info.device_id, "هوية الزوجة هي اللي تفضل");
        assert!(list[0].paired);
        assert_eq!(list[0].endpoints[0], live, "العنوان الحي هو الأول");
        assert!(
            !list[0].endpoints.contains(&"10.0.0.5:53317".parse().unwrap()),
            "عنوان على شبكة تانية يتشال طول ما الشوفة طازة"
        );
        assert_eq!(list[0].presence, PresenceState::OnlineNearby);
        assert!(list[0].localsend_compatible);
    }

    #[test]
    fn both_dialects_collapse_for_an_unpaired_device() {
        let dir = tempfile::tempdir().unwrap();
        let identity = Identity::load_or_create(dir.path(), "peer").unwrap();
        let info = identity.info(53317);
        let endpoint: SocketAddr = "192.168.1.20:53317".parse().unwrap();
        let ours = ObservedDevice {
            info: info.clone(),
            endpoint,
            via: "multicast".to_string(),
            observed_at_unix: now_unix(),
            paired: false,
            localsend_compatible: true,
        };
        let theirs = ObservedDevice {
            info: localsend_sibling(&info),
            endpoint,
            via: "localsend-mdns".to_string(),
            observed_at_unix: now_unix(),
            paired: false,
            localsend_compatible: true,
        };
        let list = merge_device_list(Vec::new(), vec![theirs, ours], 90, 180);
        assert_eq!(list.len(), 1);
        assert_eq!(list[0].device_id, info.device_id, "اللي معاه مفتاح عام هو الأصل");
        assert!(!list[0].paired);
        assert_eq!(list[0].endpoints, vec![endpoint]);
    }

    #[test]
    fn stale_observation_keeps_the_other_networks_endpoint() {
        let dir = tempfile::tempdir().unwrap();
        let identity = Identity::load_or_create(dir.path(), "peer").unwrap();
        let info = identity.info(53317);
        let known = KnownDevice::new(info.clone(), Some("192.168.1.10:53317".parse().unwrap()));
        let other: SocketAddr = "10.0.0.5:53317".parse().unwrap();
        let old = ObservedDevice {
            info: localsend_sibling(&info),
            endpoint: other,
            via: "localsend-mdns".to_string(),
            observed_at_unix: now_unix().saturating_sub(3600),
            paired: false,
            localsend_compatible: true,
        };
        let list = merge_device_list(vec![known], vec![old], 90, 180);
        assert_eq!(list.len(), 1);
        assert_eq!(list[0].endpoints[0], other, "العنوان المتشاف لسه الأول");
        assert!(
            list[0].endpoints.contains(&"192.168.1.10:53317".parse().unwrap()),
            "شوفة قديمة مش دليل موت، فالعنوان القديم بيفضل"
        );
    }
}
