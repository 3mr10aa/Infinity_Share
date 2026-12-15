use crate::discovery::*;
use crate::identity::{device_id_for_public_key, verify_signature, Identity};
use crate::localsend::*;
use crate::model::*;
use crate::protocol::*;
use crate::store::{merge_device_list, DeviceListEntry, Store};
use crate::tls::{accept_tls, connect_tls, server_config, HTTP_ALPN, OUR_ALPN};
use crate::transfer::*;
use crate::util::{
    constant_time_eq, now_unix, random_hex, sanitize_filename, sanitize_relative_path, Result,
};
use crate::webdrop::{WebDropConfig, WebDropInfo, WebDropServer};
use serde::Serialize;
use std::collections::{BTreeMap, HashMap};
use std::fs::{self, File};
use std::io::{BufReader, Read, Write};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

#[derive(Debug, Clone)]
pub struct NodeConfig {
    pub data_dir: PathBuf,
    pub alias: String,
    pub bind_addr: IpAddr,
    pub tcp_port: u16,
    pub inbox: PathBuf,
    pub pair_code: Option<String>,
    pub accept_localsend: bool,
    pub localsend_pin: Option<String>,
    pub discovery_tcp_ports: Vec<u16>,
    /// لو المنفذ المطلوب مشغول، نجرّب اللي بعده بدل ما نفشل؟
    ///
    /// `false` افتراضيًا و`true` بس في مسار المنفذ الافتراضي (المستخدم ماختارش
    /// منفذ). منفذ المستخدم المختار **لازم** يفشل بصوت عالي: عليه مبني مسار
    /// الرجوع في `PortController` ورسالة «المنفذ مشغول».
    pub allow_port_fallback: bool,
    /// إعلان mDNS عبر خدمة NSD بتاعة النظام بدل سوكيت المحرك (وضع التعايش مع Quick Share).
    pub mdns_advertise_via_nsd: bool,
}

impl NodeConfig {
    pub fn new(data_dir: PathBuf, alias: impl Into<String>) -> Self {
        let inbox = data_dir.join("inbox");
        Self {
            data_dir,
            alias: alias.into(),
            bind_addr: IpAddr::V4(Ipv4Addr::UNSPECIFIED),
            tcp_port: DEFAULT_TCP_PORT,
            inbox,
            pair_code: None,
            accept_localsend: true,
            localsend_pin: None,
            discovery_tcp_ports: vec![DEFAULT_TCP_PORT],
            allow_port_fallback: false,
            mdns_advertise_via_nsd: true,
        }
    }
}

#[derive(Debug, Clone)]
pub struct SendOptions {
    pub parallel_streams: usize,
    pub chunk_delay_ms: u64,
    pub fail_after_chunks: Option<usize>,
}

impl Default for SendOptions {
    fn default() -> Self {
        Self {
            parallel_streams: DEFAULT_PARALLEL_STREAMS,
            chunk_delay_ms: 0,
            fail_after_chunks: None,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TransferReceipt {
    pub transfer_id: String,
    pub payload_name: String,
    pub payload_size: u64,
    pub total_chunks: usize,
    pub resumed_chunks: usize,
    pub sent_chunks: usize,
    pub sent_bytes: u64,
    pub elapsed_ms: u128,
    pub throughput_bytes_per_sec: f64,
    pub received_path: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PairOutcome {
    pub known: KnownDevice,
    /// 6-digit Short Authentication String; compare with the code shown on
    /// the other device before trusting the pairing.
    pub sas_code: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PairingSas {
    pub sas_code: String,
    pub peer_alias: String,
    pub peer_device_id: String,
    pub at_unix: u64,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FolderProgress {
    pub relative_path: String,
    pub file_index: usize,
    pub total_files: usize,
    pub file_bytes: u64,
    pub sent_bytes: u64,
    pub total_bytes: u64,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FolderReceipt {
    pub folder: String,
    pub total_files: usize,
    pub total_bytes: u64,
    pub sent_bytes: u64,
    pub resumed_chunks: usize,
    pub skipped_symlinks: usize,
    pub files: Vec<TransferReceipt>,
}

struct ActiveSession {
    sender_device_id: String,
    token: String,
    expires_at_unix: u64,
    session: Arc<Mutex<ReceiveSession>>,
}

struct LocalSendPendingFile {
    dto: LocalSendFile,
    token: String,
    done: bool,
    attempts: usize,
}

struct LocalSendSession {
    id: String,
    peer_ip: IpAddr,
    files: HashMap<String, LocalSendPendingFile>,
}

/// أقصى عدد منافذ بنتعلّمها من إعلانات الأجهزة التانية (الفحص مش بيتوسّع أكتر).
const MAX_LEARNED_PORTS: usize = 4;

pub struct Node {
    config: NodeConfig,
    identity: Identity,
    store: Store,
    transfers: TransferStore,
    actual_port: Mutex<u16>,
    /// آخر طلب استقبال (نص جاهز للعرض). منفصل عن `diagnostics` لأن العدادات
    /// بتتصفّر مع كل مسح، وده لازم يفضل.
    last_inbound: Mutex<Option<String>>,
    observations: Mutex<HashMap<String, ObservedDevice>>,
    localsend_observations: Mutex<HashMap<String, (LocalSendDevice, SocketAddr, u64)>>,
    diagnostics: Mutex<DiscoveryDiagnostics>,
    /// حالة فتح السوكيتات — بتتحط مرة عند التشغيل وبتتحط في كل لقطة تشخيص
    bind_status: Mutex<Vec<SocketStatus>>,
    /// مسح واحد في المرة: مسحين متزامنين بيصفّروا لقطة التشخيص على بعض
    refresh_lock: Mutex<()>,
    pair_code: Mutex<Option<String>>,
    sessions: Mutex<HashMap<String, ActiveSession>>,
    localsend_session: Mutex<Option<LocalSendSession>>,
    discovery_socket: Mutex<Option<Arc<UdpSocket>>>,
    localsend_socket: Mutex<Option<Arc<UdpSocket>>>,
    mdns_socket: Mutex<Option<Arc<UdpSocket>>>,
    last_register_at: Mutex<HashMap<String, u64>>,
    last_pairing_sas: Mutex<Option<PairingSas>>,
    webdrop: Mutex<Option<WebDropServer>>,
    accept_localsend: AtomicBool,
    /// رمز PIN لحماية الاستلام (لاستخدام بروتوكول LocalSend)
    pin: Mutex<Option<String>>,
    /// إخفاء الجهاز: مش بنعلن وجودنا ولا بنرد على الاستكشاف
    hidden: AtomicBool,
    shutdown: AtomicBool,
    started: AtomicBool,
    /// منافذ اتعلّمت من إعلانات الأجهزة التانية: جهاز نواته على منفذ احتياطي
    /// (53318) كان بيتشاف بالإعلان ويفضل برّه الفحص، فالتشخيص يقول صفر ردود
    /// وهو موجود. سقف صغير عن قصد: الفحص مش بيوسّع شبكة المنافذ.
    learned_ports: Mutex<Vec<u16>>,
}

impl Node {
    pub fn open(config: NodeConfig) -> Result<Arc<Self>> {
        fs::create_dir_all(&config.data_dir)?;
        fs::create_dir_all(&config.inbox)?;
        let identity = Identity::load_or_create(&config.data_dir, &config.alias)?;
        let store = Store::open(&config.data_dir)?;
        let transfers = TransferStore::open(&config.data_dir, &config.inbox)?;
        let accept_localsend = config.accept_localsend;
        let pin = config.localsend_pin.clone();
        let mut diagnostics = DiscoveryDiagnostics::new();
        diagnostics.interfaces = list_interfaces().iter().map(|i| i.label()).collect();
        Ok(Arc::new(Self {
            actual_port: Mutex::new(config.tcp_port),
            last_inbound: Mutex::new(None),
            pair_code: Mutex::new(config.pair_code.clone()),
            config,
            identity,
            store,
            transfers,
            observations: Mutex::new(HashMap::new()),
            localsend_observations: Mutex::new(HashMap::new()),
            diagnostics: Mutex::new(diagnostics),
            bind_status: Mutex::new(Vec::new()),
            refresh_lock: Mutex::new(()),
            sessions: Mutex::new(HashMap::new()),
            localsend_session: Mutex::new(None),
            discovery_socket: Mutex::new(None),
            localsend_socket: Mutex::new(None),
            mdns_socket: Mutex::new(None),
            last_register_at: Mutex::new(HashMap::new()),
            last_pairing_sas: Mutex::new(None),
            webdrop: Mutex::new(None),
            accept_localsend: AtomicBool::new(accept_localsend),
            pin: Mutex::new(pin),
            hidden: AtomicBool::new(false),
            shutdown: AtomicBool::new(false),
            started: AtomicBool::new(false),
            learned_ports: Mutex::new(Vec::new()),
        }))
    }

    pub fn identity(&self) -> &Identity {
        &self.identity
    }

    pub fn tcp_port(&self) -> u16 {
        *self.actual_port.lock().unwrap()
    }

    pub fn info(&self) -> DeviceInfo {
        self.identity.info(self.tcp_port())
    }

    pub fn alias(&self) -> String {
        self.identity.alias()
    }

    /// Rename at runtime (persisted; pairings survive) and re-announce.
    pub fn set_alias(&self, alias: &str) -> Result<()> {
        self.identity.set_alias(&self.config.data_dir, alias)?;
        let _ = self.announce_all();
        Ok(())
    }

    pub fn inbox(&self) -> PathBuf {
        self.transfers.inbox()
    }

    /// Change download location at runtime. Any live WebDrop portal is
    /// stopped so uploads cannot keep landing in the old folder.
    pub fn set_inbox(&self, inbox: &std::path::Path) -> Result<()> {
        self.transfers.set_inbox(inbox)?;
        self.webdrop_stop();
        Ok(())
    }

    pub fn accept_localsend(&self) -> bool {
        self.accept_localsend.load(Ordering::SeqCst)
    }

    pub fn set_accept_localsend(&self, accept: bool) {
        self.accept_localsend.store(accept, Ordering::SeqCst);
        if accept {
            let _ = self.announce_all();
        }
    }

    /// تعيين رمز PIN للاستلام (None = مقفول، وده الافتراضي الآمن). بيتخزن كبصمة.
    pub fn set_pin(&self, pin: Option<String>) {
        let digest = pin
            .map(|p| p.trim().to_string())
            .filter(|p| !p.is_empty())
            .map(|p| pin_digest(&p));
        *self.pin.lock().unwrap() = digest;
    }

    /// تعيين البصمة جاهزة (التطبيق بيحفظ البصمة بس، مش الرمز).
    pub fn set_pin_digest(&self, digest: Option<String>) {
        let clean = digest.map(|d| d.trim().to_lowercase()).filter(|d| !d.is_empty());
        *self.pin.lock().unwrap() = clean;
    }

    pub fn pin_digest_value(&self) -> Option<String> {
        self.pin.lock().unwrap().clone()
    }

    pub fn set_pair_code(&self, code: Option<String>) {
        *self.pair_code.lock().unwrap() = code;
    }

    /// SAS code from the most recent pairing on this device (either role),
    /// for display next to the other device's code.
    pub fn last_pairing_sas(&self) -> Option<PairingSas> {
        self.last_pairing_sas.lock().unwrap().clone()
    }

    /// Explicitly start a WebDrop browser portal session (off by default).
    pub fn webdrop_start(
        &self,
        shared_files: Vec<PathBuf>,
        ttl: Duration,
        port: u16,
    ) -> Result<WebDropInfo> {
        let mut config = WebDropConfig::new(self.inbox());
        config.bind_addr = self.config.bind_addr;
        config.port = port;
        config.shared_files = shared_files;
        config.ttl = ttl;
        let server = WebDropServer::start(config)?;
        let info = server.info().clone();
        *self.webdrop.lock().unwrap() = Some(server);
        self.diag_note("WebDrop portal started (token session, explicit enable)");
        Ok(info)
    }

    pub fn webdrop_stop(&self) {
        if let Some(server) = self.webdrop.lock().unwrap().take() {
            server.stop();
            self.diag_note("WebDrop portal stopped");
        }
    }

    pub fn webdrop_status(&self) -> Option<WebDropInfo> {
        let guard = self.webdrop.lock().unwrap();
        guard.as_ref().and_then(|server| {
            if server.is_expired() {
                None
            } else {
                Some(server.info().clone())
            }
        })
    }

    pub fn set_discovery_tcp_ports(&mut self, ports: Vec<u16>) {
        self.config.discovery_tcp_ports = ports;
    }

    pub fn diagnostics(&self) -> DiscoveryDiagnostics {
        let mut diag = self.diagnostics.lock().unwrap().clone();
        // حالة السوكيتات مش جزء من المسح، فبتتحط في كل لقطة من مكانها
        diag.listening = self.bind_status.lock().unwrap().clone();
        diag.last_inbound = self.last_inbound.lock().unwrap().clone();
        diag
    }

    /// تسجيل نتيجة فتح سوكيت (نجاح أو خطأ بالحرف) للقطة التشخيص.
    fn record_bind(&self, name: &str, port: u16, bound: Option<u16>, error: Option<String>) {
        let mut status = self.bind_status.lock().unwrap();
        status.retain(|entry| entry.name != name);
        status.push(SocketStatus {
            name: name.to_string(),
            port,
            ok: error.is_none(),
            bound_port: bound,
            error,
        });
    }

    pub fn shutdown(&self) {
        self.shutdown.store(true, Ordering::SeqCst);
    }

    /// كام منفذ بنجرّبهم بعد المطلوب قبل ما نسيب للنظام يدينا منفذ عابر.
    const PORT_FALLBACK_RANGE: u16 = 20;

    /// فتح مستمع TCP.
    ///
    /// المنفذ المطلوب الأول. لو كان مشغول **والمنفذ افتراضي** (المستخدم ماختارش)،
    /// بنجرّب اللي بعده (٢٠ منفذ) وبعدين منفذ عابر من النظام — عشان نسخة تانية
    /// شغالة على نفس المنفذ ما تمنعش التطبيق من إنه يقوم. منفذ المستخدم المختار
    /// بيرجع خطأ زي ما هو، والمنفذ اللي اتفتح فعلًا بيتسجّل في التشخيص
    /// (requested مقابل bound) وفي الملاحظات.
    fn bind_listener(&self) -> Result<TcpListener> {
        let requested = self.config.tcp_port;
        match TcpListener::bind(SocketAddr::new(self.config.bind_addr, requested)) {
            Ok(listener) => {
                let bound = listener.local_addr()?.port();
                *self.actual_port.lock().unwrap() = bound;
                self.record_bind("tcp", requested, Some(bound), None);
                Ok(listener)
            }
            Err(error)
                if error.kind() == std::io::ErrorKind::AddrInUse
                    && self.config.allow_port_fallback =>
            {
                // نفس النسخة اللي كانت شغالة قبل ثانية ممكن تكون لسه بتقفل
                // المستمع بتاعها (الخدمة بتقف وتقوم من جديد). قبل كده كنا
                // بنروح على المنفذ اللي بعده فورًا، فالجهاز يفتح 53318 ويفضل
                // عليه، والطرف التاني بيدوّر عليه في 53317. بنستنى المنفذ شوية
                // الأول — ده اللي بيمنع النظام من إنه يقاتل نفسه على نفس المنفذ.
                for _ in 0..20 {
                    std::thread::sleep(std::time::Duration::from_millis(100));
                    if let Ok(listener) =
                        TcpListener::bind(SocketAddr::new(self.config.bind_addr, requested))
                    {
                        let bound = listener.local_addr()?.port();
                        *self.actual_port.lock().unwrap() = bound;
                        self.record_bind("tcp", requested, Some(bound), None);
                        return Ok(listener);
                    }
                }
                for offset in 1..=Self::PORT_FALLBACK_RANGE {
                    let port = match requested.checked_add(offset) {
                        Some(port) if port != 0 => port,
                        _ => break,
                    };
                    if let Ok(listener) =
                        TcpListener::bind(SocketAddr::new(self.config.bind_addr, port))
                    {
                        let bound = listener.local_addr()?.port();
                        *self.actual_port.lock().unwrap() = bound;
                        self.record_bind("tcp", requested, Some(bound), None);
                        self.diag_note(format!(
                            "المنفذ {requested} كان مشغول — فتحنا {bound}"
                        ));
                        return Ok(listener);
                    }
                }
                // آخر حل: منفذ عابر من النظام.
                let listener = TcpListener::bind(SocketAddr::new(self.config.bind_addr, 0))?;
                let bound = listener.local_addr()?.port();
                *self.actual_port.lock().unwrap() = bound;
                self.record_bind("tcp", requested, Some(bound), None);
                self.diag_note(format!(
                    "المنفذ {requested} كان مشغول — فتحنا منفذ عابر {bound}"
                ));
                Ok(listener)
            }
            Err(error) => {
                self.record_bind("tcp", requested, None, Some(error.to_string()));
                Err(error.into())
            }
        }
    }

    pub fn start(self: &Arc<Self>) -> Result<()> {
        if self.started.swap(true, Ordering::SeqCst) {
            return Ok(());
        }
        let listener = self.bind_listener()?;
        listener.set_nonblocking(true)?;
        let tls_config = server_config(&self.identity)?;
        {
            let node = self.clone();
            thread::spawn(move || loop {
                if node.shutdown.load(Ordering::SeqCst) {
                    break;
                }
                match listener.accept() {
                    Ok((tcp, peer_addr)) => {
                        let node = node.clone();
                        let tls_config = tls_config.clone();
                        thread::spawn(move || {
                            if let Err(error) = node.handle_tcp(tls_config, tcp, peer_addr) {
                                node.diag_error(format!("connection from {peer_addr}: {error}"));
                            }
                        });
                    }
                    Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(50));
                    }
                    Err(error) => {
                        node.diag_error(format!("TCP accept failed: {error}"));
                        thread::sleep(Duration::from_millis(250));
                    }
                }
            });
        }
        self.start_discovery();
        self.start_interface_watcher();
        let _ = self.announce_all();
        Ok(())
    }

    /// يسجّل آخر طلب استقبال: مين، وإيه اللي حصل له. بيتنادى من مسار
    /// الاستقبال نفسه، فيبان على شاشة الاستقبال حتى لو التطبيق كان مقفول.
    fn note_inbound(&self, text: impl Into<String>) {
        let stamp = {
            let secs = now_unix();
            format!("{:02}:{:02}", (secs / 3600) % 24, (secs / 60) % 60)
        };
        *self.last_inbound.lock().unwrap() = Some(format!("{stamp} · {}", text.into()));
    }

    fn diag_error(&self, error: String) {
        self.diagnostics.lock().unwrap().error(error);
    }

    fn diag_note(&self, note: impl Into<String>) {
        self.diagnostics.lock().unwrap().note(note.into());
    }

    fn observe(&self, observed: ObservedDevice) {
        if observed.info.device_id == self.identity.device_id() {
            return;
        }
        if let Some(known) = self.store.known(&observed.info.device_id) {
            if known.info.public_key != observed.info.public_key
                || !known
                    .info
                    .tls_fingerprint
                    .eq_ignore_ascii_case(&observed.info.tls_fingerprint)
            {
                self.diag_error(format!(
                    "ignored announcement for {}: identity key/fingerprint differs from paired device",
                    observed.info.alias
                ));
                return;
            }
            let _ = self.store.observe_known(
                &observed.info.device_id,
                observed.endpoint,
                &observed.via,
            );
        }
        let endpoint = observed.endpoint;
        self.observations
            .lock()
            .unwrap()
            .insert(observed.info.device_id.clone(), observed);
        // المنفذ اللي الطرف التاني فتحه فعلًا بيدخل قايمة الفحص من اللحظة دي،
        // وبنفحص عنوانه على طول بدل ما نستنى الدورة الجاية.
        if let IpAddr::V4(ip) = endpoint.ip() {
            if self.learn_port(endpoint) {
                self.tcp_subnet_probe(&[ip]);
            }
        }
    }

    /// بيسجّل منفذ جهاز شفناه (بحد أقصى [MAX_LEARNED_PORTS]) وبيرجّع true لو
    /// ده منفذ جديد محتاج فحص فوري.
    fn learn_port(&self, endpoint: SocketAddr) -> bool {
        let port = endpoint.port();
        if port == 0 || port == self.tcp_port() {
            return false;
        }
        if self.config.discovery_tcp_ports.contains(&port) {
            return false;
        }
        let mut ports = self.learned_ports.lock().unwrap();
        if ports.contains(&port) {
            return false;
        }
        if ports.len() >= MAX_LEARNED_PORTS {
            return false;
        }
        ports.push(port);
        true
    }

    fn observe_localsend(&self, device: LocalSendDevice, endpoint: SocketAddr, via: &str) {
        if device
            .fingerprint
            .eq_ignore_ascii_case(self.identity.tls_fingerprint())
        {
            return;
        }
        let key = device.fingerprint.to_ascii_lowercase();
        self.localsend_observations
            .lock()
            .unwrap()
            .insert(key, (device.clone(), endpoint, now_unix()));
        let info = DeviceInfo {
            device_id: format!("localsend:{}", device.fingerprint.to_ascii_lowercase()),
            alias: device.alias.clone(),
            public_key: String::new(),
            tls_fingerprint: device.fingerprint.to_ascii_lowercase(),
            device_model: device.device_model.clone(),
            device_type: device
                .device_type
                .clone()
                .unwrap_or_else(|| "desktop".to_string()),
            protocol_version: 2,
            tcp_port: endpoint.port(),
            capabilities: vec!["localsend-v2".to_string()],
        };
        self.observations.lock().unwrap().insert(
            info.device_id.clone(),
            ObservedDevice {
                info,
                endpoint,
                via: via.to_string(),
                observed_at_unix: now_unix(),
                paired: false,
                localsend_compatible: true,
            },
        );
    }

    pub fn devices(&self) -> Vec<DeviceListEntry> {
        let own_id = self.identity.device_id().to_string();
        let own_fingerprint = self.identity.tls_fingerprint().to_ascii_lowercase();
        // استثناء صريح لنفسنا بالمعرّف والبصمة — مش بالـIP.
        // المخزن (`known-devices.json`) بيفضل للأبد ومفيش حاجة بتنضّفه، فلو اتخزّن
        // فينا سطر مرة (زوجة قديمة أو إصدار قديم) كنا بنظهر في قايمة الأجهزة بتاعتنا
        // حتى والفحص بيرجع صفر. هنا بنستثنيه وبنشيله من المخزن نهائيًا.
        let known: Vec<KnownDevice> = self
            .store
            .known_devices()
            .into_iter()
            .filter(|known| {
                let is_self = known.info.device_id == own_id
                    || known
                        .info
                        .tls_fingerprint
                        .eq_ignore_ascii_case(&own_fingerprint);
                if is_self {
                    let _ = self.store.forget_known(&known.info.device_id);
                }
                !is_self
            })
            .collect();
        let observed: Vec<ObservedDevice> = self
            .observations
            .lock()
            .unwrap()
            .values()
            .cloned()
            .filter(|observed| {
                observed.info.device_id != own_id
                    && !observed
                        .info
                        .tls_fingerprint
                        .eq_ignore_ascii_case(&own_fingerprint)
            })
            .collect();
        merge_device_list(known, observed, 90, 180)
    }

    pub fn known_devices(&self) -> Vec<KnownDevice> {
        self.store.known_devices()
    }

    pub fn mark_remote_heartbeat(&self, device_id: &str) -> Result<bool> {
        self.store.mark_remote_heartbeat(device_id)
    }
}

fn bind_udp_reuse(port: u16) -> Result<UdpSocket> {
    let socket = socket2::Socket::new(
        socket2::Domain::IPV4,
        socket2::Type::DGRAM,
        Some(socket2::Protocol::UDP),
    )?;
    socket.set_reuse_address(true)?;
    // مش بنستخدم set_reuse_port على 5353: بيخلي النظام يوزّع الردود المفردة
    // بين السوكيتات، فيمكن ياخد ردود مستجيب النظام.
    #[cfg(unix)]
    if port != MDNS_PORT {
        socket.set_reuse_port(true)?;
    }
    socket.bind(&SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), port).into())?;
    let socket: UdpSocket = socket.into();
    socket.set_read_timeout(Some(Duration::from_millis(500)))?;
    socket.set_multicast_loop_v4(true)?;
    socket.set_multicast_ttl_v4(1)?;
    Ok(socket)
}

/// إرسال مالتيكاست من **كل** واجهة IPv4 حقيقية، واحدة واحدة.
///
/// سوكيتات الاستكشاف مربوطة بـ`0.0.0.0`، وواجهة إرسال المالتيكاست بتختارها جداول
/// التوجيه. على أندرويد لما الواجهة الافتراضية بتتحوّل لشبكة Wi-Fi Direct (`swlan0`)
/// الإرسال بيرجع `ENETUNREACH` (os error 101) وكل حاجة بتقف — حتى لو فيه واجهة
/// LAN شغالة. هنا بنثبّت واجهة الإرسال على كل واجهة IPv4 حقيقية ونبعت من كل واحدة،
/// فالإعلان بيوصل للشبكة الصح مهما كانت الافتراضية. السوكيت نفسه ما بيتغيّرش،
/// فالاستقبال بيفضل على نفس المنفذ (5353 / 53317 / منفذ الاستكشاف).
fn multicast_send(
    socket: &UdpSocket,
    bytes: &[u8],
    dest: SocketAddr,
    interfaces: &[InterfaceSnapshot],
) -> std::io::Result<usize> {
    let mut sent = 0usize;
    let mut last: Option<std::io::Error> = None;
    let mut only_loopback = false;
    let mut candidates: Vec<Ipv4Addr> = interfaces
        .iter()
        .filter_map(|iface| match iface.addr {
            IpAddr::V4(ip) if !ip.is_loopback() => Some(ip),
            _ => None,
        })
        .collect();
    if candidates.is_empty() {
        // بيئة من غير شبكة حقيقية (حاوية/CI، أو واي فاي مقفول): بنبعت على
        // الـloopback عشان ما نسيبش محاولة، بس **مش بنعتبرها نجاح**: اللي بيقرا
        // الخطأ ده بيعرف إن مفيش شبكة، بدل ما يشوف قايمة فاضية من غير سبب.
        only_loopback = true;
        candidates.extend(interfaces.iter().filter_map(|iface| match iface.addr {
            IpAddr::V4(ip) if ip.is_loopback() => Some(ip),
            _ => None,
        }));
    }
    for ip in candidates {
        if let Err(error) = socket2::SockRef::from(socket).set_multicast_if_v4(&ip) {
            last = Some(error);
            continue;
        }
        match socket.send_to(bytes, dest) {
            Ok(_) => sent += 1,
            Err(error) => last = Some(error),
        }
    }
    if sent > 0 && !only_loopback {
        Ok(sent)
    } else if only_loopback {
        Err(std::io::Error::new(
            std::io::ErrorKind::AddrNotAvailable,
            "no non-loopback IPv4 interface: multicast went out on loopback only",
        ))
    } else {
        Err(last.unwrap_or_else(|| {
            std::io::Error::new(
                std::io::ErrorKind::AddrNotAvailable,
                "no IPv4 interface available for multicast",
            )
        }))
    }
}

fn join_group(
    socket: &UdpSocket,
    group: Ipv4Addr,
    interfaces: &[InterfaceSnapshot],
) -> Vec<String> {
    let mut errors = Vec::new();
    let mut joined = false;
    for iface in interfaces {
        if let IpAddr::V4(ip) = iface.addr {
            match socket.join_multicast_v4(&group, &ip) {
                Ok(()) => joined = true,
                Err(error) => errors.push(format!(
                    "join {group} on {} ({ip}) failed: {error}",
                    iface.name
                )),
            }
        }
    }
    if !joined {
        if let Err(error) = socket.join_multicast_v4(&group, &Ipv4Addr::UNSPECIFIED) {
            errors.push(format!("join {group} on default interface failed: {error}"));
        }
    }
    errors
}

impl Node {
    fn start_discovery(self: &Arc<Self>) {
        let interfaces = list_interfaces();
        // Our discovery socket.
        match bind_udp_reuse(DISCOVERY_PORT) {
            Ok(socket) => {
                let bound = socket.local_addr().ok().map(|addr| addr.port());
                self.record_bind("udp-discovery", DISCOVERY_PORT, bound, None);
                for error in join_group(&socket, OUR_MULTICAST_GROUP, &interfaces) {
                    self.diag_error(error);
                }
                let socket = Arc::new(socket);
                *self.discovery_socket.lock().unwrap() = Some(socket.clone());
                let node = self.clone();
                thread::spawn(move || node.discovery_recv_loop(socket));
            }
            Err(error) => {
                self.record_bind("udp-discovery", DISCOVERY_PORT, None, Some(error.to_string()));
                self.diag_error(format!("discovery UDP bind failed: {error}"));
            }
        }
        // LocalSend compatibility discovery socket.
        match bind_udp_reuse(LOCALSEND_PORT) {
            Ok(socket) => {
                let bound = socket.local_addr().ok().map(|addr| addr.port());
                self.record_bind("localsend", LOCALSEND_PORT, bound, None);
                for error in join_group(&socket, LOCALSEND_MULTICAST_GROUP, &interfaces) {
                    self.diag_error(error);
                }
                let socket = Arc::new(socket);
                *self.localsend_socket.lock().unwrap() = Some(socket.clone());
                let node = self.clone();
                thread::spawn(move || node.localsend_recv_loop(socket));
            }
            Err(error) => {
                self.record_bind("localsend", LOCALSEND_PORT, None, Some(error.to_string()));
                self.diag_error(format!("LocalSend UDP bind failed: {error}"));
            }
        }
        // mDNS socket: بيتفتح ويتسمع عليه **دايمًا**.
        //
        // وضع التعايش (`mdns_advertise_via_nsd`) بيمنع الردود على الاستعلامات بس،
        // لأن مستجيب النظام ممكن يكون هو اللي بيرد. لكن السوكيت نفسه لازم يفضل
        // موجود: `mdns_recv_loop` هو اللي بيقرا إعلانات الأجهزة التانية، وبدونه
        // لهجة كاملة من الاكتشاف بتختفي — وده اللي كان بيخلي القايمة فاضية على
        // شبكة المالتيكاست بتاعها مقفول وmDNS شغال عليها.
        match bind_udp_reuse(MDNS_PORT) {
            Ok(socket) => {
                let bound = socket.local_addr().ok().map(|addr| addr.port());
                self.record_bind("mdns", MDNS_PORT, bound, None);
                for error in join_group(&socket, Ipv4Addr::new(224, 0, 0, 251), &interfaces) {
                    self.diag_error(error);
                }
                let respond = !self.config.mdns_advertise_via_nsd;
                if !respond {
                    self.diag_note(
                        "mDNS: بنسمع وبنعلن، والردود على الاستعلامات معطّلة (وضع التعايش)",
                    );
                }
                let socket = Arc::new(socket);
                *self.mdns_socket.lock().unwrap() = Some(socket.clone());
                let node = self.clone();
                thread::spawn(move || node.mdns_recv_loop(socket, respond));
            }
            Err(error) => {
                self.record_bind("mdns", MDNS_PORT, None, Some(error.to_string()));
                self.diag_error(format!(
                    "mDNS UDP bind failed (another mDNS responder may own 5353): {error}"
                ));
            }
        }
        if !interfaces
            .iter()
            .any(|i| matches!(i.addr, IpAddr::V4(ip) if !ip.is_loopback()))
        {
            self.diag_error(
                "no IPv4 network interface: discovery can only see this device until Wi-Fi or a direct link is up".to_string(),
            );
        }
    }

    fn start_interface_watcher(self: &Arc<Self>) {
        let node = self.clone();
        thread::spawn(move || {
            let mut previous: Vec<String> = list_interfaces().iter().map(|i| i.label()).collect();
            while !node.shutdown.load(Ordering::SeqCst) {
                thread::sleep(Duration::from_secs(2));
                let interfaces = list_interfaces();
                let current: Vec<String> = interfaces.iter().map(|i| i.label()).collect();
                if current != previous {
                    {
                        let mut diag = node.diagnostics.lock().unwrap();
                        diag.interfaces = current.clone();
                        diag.interface_changes.push(format!(
                            "{}: interfaces changed; rejoining multicast and re-announcing",
                            now_unix()
                        ));
                    }
                    if let Some(socket) = node.discovery_socket.lock().unwrap().clone() {
                        for error in join_group(&socket, OUR_MULTICAST_GROUP, &interfaces) {
                            node.diag_error(error);
                        }
                    }
                    if let Some(socket) = node.localsend_socket.lock().unwrap().clone() {
                        for error in join_group(&socket, LOCALSEND_MULTICAST_GROUP, &interfaces) {
                            node.diag_error(error);
                        }
                    }
                    if let Some(socket) = node.mdns_socket.lock().unwrap().clone() {
                        for error in join_group(&socket, Ipv4Addr::new(224, 0, 0, 251), &interfaces)
                        {
                            node.diag_error(error);
                        }
                    }
                    let _ = node.announce_all();
                    previous = current;
                }
            }
        });
    }

    fn discovery_recv_loop(self: Arc<Self>, socket: Arc<UdpSocket>) {
        let mut buf = vec![0u8; 65535];
        while !self.shutdown.load(Ordering::SeqCst) {
            match socket.recv_from(&mut buf) {
                Ok((len, source)) => {
                    let Ok(announcement) = serde_json::from_slice::<Announcement>(&buf[..len])
                    else {
                        continue;
                    };
                    if announcement.device.device_id == self.identity.device_id()
                        || !announcement.verify()
                    {
                        continue;
                    }
                    {
                        let mut diag = self.diagnostics.lock().unwrap();
                        diag.multicast_received += 1;
                        if announcement.kind == "probe" {
                            diag.subnet_responses_received += 1;
                        }
                    }
                    let paired = self.store.is_known(&announcement.device.device_id);
                    let kind = announcement.kind.clone();
                    self.observe(observed_from_announcement(
                        announcement,
                        source,
                        if kind == "probe" {
                            "subnet-probe"
                        } else {
                            "multicast"
                        },
                        paired,
                    ));
                    if (kind == "announce" || kind == "probe") && !self.hidden() {
                        if let Ok(response) =
                            Announcement::new(&self.identity, self.tcp_port(), "response")
                        {
                            if let Ok(bytes) = serde_json::to_vec(&response) {
                                let _ = socket.send_to(&bytes, source);
                            }
                        }
                    }
                }
                Err(error)
                    if error.kind() == std::io::ErrorKind::WouldBlock
                        || error.kind() == std::io::ErrorKind::TimedOut => {}
                Err(error) => {
                    self.diag_error(format!("discovery receive failed: {error}"));
                    thread::sleep(Duration::from_millis(250));
                }
            }
        }
    }

    fn localsend_recv_loop(self: Arc<Self>, socket: Arc<UdpSocket>) {
        let mut buf = vec![0u8; 65535];
        while !self.shutdown.load(Ordering::SeqCst) {
            match socket.recv_from(&mut buf) {
                Ok((len, source)) => {
                    let Ok(device) = serde_json::from_slice::<LocalSendDevice>(&buf[..len]) else {
                        continue;
                    };
                    if device
                        .fingerprint
                        .eq_ignore_ascii_case(self.identity.tls_fingerprint())
                    {
                        continue;
                    }
                    self.diagnostics
                        .lock()
                        .unwrap()
                        .localsend_announcements_received += 1;
                    let endpoint =
                        SocketAddr::new(source.ip(), device.port.unwrap_or(LOCALSEND_PORT));
                    let announce = device.announce.unwrap_or(true);
                    self.observe_localsend(device.clone(), endpoint, "localsend-multicast");
                    if announce && !self.hidden() {
                        let key = device.fingerprint.to_ascii_lowercase();
                        let now = now_unix();
                        let should_register = {
                            let mut last = self.last_register_at.lock().unwrap();
                            let previous = last.get(&key).copied().unwrap_or(0);
                            if now.saturating_sub(previous) >= 5 {
                                last.insert(key, now);
                                true
                            } else {
                                false
                            }
                        };
                        if should_register {
                            let node = self.clone();
                            thread::spawn(move || {
                                let _ = node.localsend_register(endpoint, &device);
                            });
                        }
                    }
                }
                Err(error)
                    if error.kind() == std::io::ErrorKind::WouldBlock
                        || error.kind() == std::io::ErrorKind::TimedOut => {}
                Err(error) => {
                    self.diag_error(format!("LocalSend discovery receive failed: {error}"));
                    thread::sleep(Duration::from_millis(250));
                }
            }
        }
    }

    fn mdns_advertisement(&self) -> MdnsAdvertisement {
        let short_id = &self.identity.device_id()[..12];
        let mut txt = BTreeMap::new();
        txt.insert("id".to_string(), self.identity.device_id().to_string());
        txt.insert("alias".to_string(), self.identity.alias());
        txt.insert("pk".to_string(), self.identity.public_key_b64());
        txt.insert(
            "fp".to_string(),
            self.identity.tls_fingerprint().to_string(),
        );
        txt.insert("proto".to_string(), PROTOCOL_VERSION.to_string());
        // مفيش loopback ولا 0.0.0.0 في الإعلان: لو الطرف التاني خد أول عنوان
        // كان بياخد 127.0.0.1 (list_interfaces بتحطها الأول بعد الترتيب).
        let addresses = list_interfaces()
            .into_iter()
            .filter_map(|iface| match iface.addr {
                IpAddr::V4(ip) if !ip.is_loopback() && !ip.is_unspecified() => Some(ip),
                _ => None,
            })
            .collect();
        MdnsAdvertisement {
            instance: format!(
                "{}-{}.{}",
                sanitize_filename(&self.identity.alias()),
                short_id,
                MDNS_SERVICE
            ),
            host: format!("continuum-share-{short_id}.local"),
            port: self.tcp_port(),
            txt,
            addresses,
        }
    }

    fn mdns_recv_loop(self: Arc<Self>, socket: Arc<UdpSocket>, respond: bool) {
        let mut buf = vec![0u8; 65535];
        while !self.shutdown.load(Ordering::SeqCst) {
            match socket.recv_from(&mut buf) {
                Ok((len, source)) => {
                    let packet = &buf[..len];
                    if respond && is_mdns_query_for_us(packet) {
                        let response = mdns_response_packet(&self.mdns_advertisement());
                        let _ = socket.send_to(&response, source);
                        let _ = socket.send_to(
                            &response,
                            SocketAddr::new(IpAddr::V4(Ipv4Addr::new(224, 0, 0, 251)), MDNS_PORT),
                        );
                        continue;
                    }
                    let Ok(Some(ad)) = parse_mdns_packet(packet) else {
                        continue;
                    };
                    let Some(device_id) = ad.txt.get("id").cloned() else {
                        continue;
                    };
                    if ad.port == 0 {
                        self.diag_note(format!(
                            "ignored mDNS answer for {device_id}: SRV port is 0"
                        ));
                        continue;
                    }
                    if device_id == self.identity.device_id() {
                        // نفس الـidentity بتاعتنا: يا إما إحنا، يا إما نسخة تانية من
                        // التطبيق بنفس البيانات. الفلترة زي ما هي، بس بيسيب أثر.
                        self.diag_note(format!(
                            "ignored mDNS answer with our own device id from {}",
                            source.ip()
                        ));
                        continue;
                    }
                    let (Some(public_key), Some(fingerprint)) =
                        (ad.txt.get("pk").cloned(), ad.txt.get("fp").cloned())
                    else {
                        continue;
                    };
                    if device_id_for_public_key(&public_key).as_deref() != Some(device_id.as_str())
                    {
                        continue;
                    }
                    // العنوان بيتفلتر **قبل** الاختيار: مش loopback، مش 0.0.0.0،
                    // ومش عنوان من عناويننا. لو مفيش ولا عنوان صالح، بنشيل الإعلان
                    // بملاحظة بدل ما نسجل جهاز بعنوان غلط.
                    let own: Vec<IpAddr> = list_interfaces().iter().map(|i| i.addr).collect();
                    let usable = ad.addresses.iter().copied().find(|ip| {
                        !ip.is_loopback() && !ip.is_unspecified() && !own.contains(&IpAddr::V4(*ip))
                    });
                    let ip = match usable {
                        Some(ip) => IpAddr::V4(ip),
                        None => {
                            let source_ip = source.ip();
                            if source_ip.is_loopback() || own.contains(&source_ip) {
                                self.diag_note(format!(
                                    "ignored mDNS answer for {device_id}: no usable address (all loopback/own)"
                                ));
                                continue;
                            }
                            source_ip
                        }
                    };
                    self.diagnostics.lock().unwrap().mdns_responses_received += 1;
                    let info = DeviceInfo {
                        device_id: device_id.clone(),
                        alias: ad
                            .txt
                            .get("alias")
                            .cloned()
                            .unwrap_or_else(|| "CONTINUUM Share device".to_string()),
                        public_key,
                        tls_fingerprint: fingerprint,
                        device_model: None,
                        device_type: "desktop".to_string(),
                        protocol_version: PROTOCOL_VERSION,
                        tcp_port: ad.port,
                        capabilities: vec!["mdns".to_string()],
                    };
                    let paired = self.store.is_known(&device_id);
                    self.observe(ObservedDevice {
                        info,
                        endpoint: SocketAddr::new(ip, ad.port),
                        via: "mdns".to_string(),
                        observed_at_unix: now_unix(),
                        paired,
                        localsend_compatible: true,
                    });
                }
                Err(error)
                    if error.kind() == std::io::ErrorKind::WouldBlock
                        || error.kind() == std::io::ErrorKind::TimedOut => {}
                Err(error) => {
                    self.diag_error(format!("mDNS receive failed: {error}"));
                    thread::sleep(Duration::from_millis(250));
                }
            }
        }
    }

    /// إخفاء/إظهار الجهاز على الشبكة. الإخفاء بيوقف الإعلان والردود فورًا.
    pub fn set_hidden(&self, hidden: bool) {
        self.hidden.store(hidden, Ordering::SeqCst);
        if !hidden {
            let _ = self.announce_all();
        }
    }

    pub fn hidden(&self) -> bool {
        self.hidden.load(Ordering::SeqCst)
    }

    pub fn announce_all(&self) -> Result<()> {
        if self.hidden() {
            return Ok(());
        }
        if let Some(socket) = self.discovery_socket.lock().unwrap().clone() {
            let announcement = Announcement::new(&self.identity, self.tcp_port(), "announce")?;
            let bytes = serde_json::to_vec(&announcement)?;
            match multicast_send(
                socket.as_ref(),
                &bytes,
                SocketAddr::new(IpAddr::V4(OUR_MULTICAST_GROUP), DISCOVERY_PORT),
                &list_interfaces(),
            ) {
                Ok(sent) => self.diagnostics.lock().unwrap().multicast_sent += sent,
                Err(error) => self.diag_error(format!("multicast announce failed: {error}")),
            }
        }
        if let Some(socket) = self.localsend_socket.lock().unwrap().clone() {
            let device = LocalSendDevice::ours(&self.identity, self.tcp_port(), Some(true));
            let bytes = serde_json::to_vec(&device)?;
            match multicast_send(
                socket.as_ref(),
                &bytes,
                SocketAddr::new(IpAddr::V4(LOCALSEND_MULTICAST_GROUP), LOCALSEND_PORT),
                &list_interfaces(),
            ) {
                Ok(sent) => {
                    self.diagnostics
                        .lock()
                        .unwrap()
                        .localsend_announcements_sent += sent
                }
                Err(error) => {
                    self.diag_error(format!("LocalSend multicast announce failed: {error}"))
                }
            }
        }
        if let Some(socket) = self.mdns_socket.lock().unwrap().clone() {
            let response = mdns_response_packet(&self.mdns_advertisement());
            if let Err(error) = multicast_send(
                socket.as_ref(),
                &response,
                SocketAddr::new(IpAddr::V4(Ipv4Addr::new(224, 0, 0, 251)), MDNS_PORT),
                &list_interfaces(),
            ) {
                self.diag_error(format!("mDNS announce failed: {error}"));
            }
        }
        Ok(())
    }

    /// Refresh abstraction used by future UI: re-runs every discovery stage
    /// and returns both devices and diagnostics explaining empty results.
    /// آخر عنوان IPv4 لكل جهاز شفناه — بنوسّع بيه فحص الشبكة بدل ما نعتمد على
    /// شبكة الإنترفيس الحالية بس.
    fn last_seen_peer_ips(&self) -> Vec<Ipv4Addr> {
        self.observations
            .lock()
            .unwrap()
            .values()
            .filter_map(|d| match d.endpoint.ip() {
                IpAddr::V4(ip) if !ip.is_loopback() && !ip.is_unspecified() => Some(ip),
                _ => None,
            })
            .collect()
    }

    fn recent_observations(&self, started: u64) -> Vec<ObservedDevice> {
        self.observations
            .lock()
            .unwrap()
            .values()
            .filter(|d| d.observed_at_unix >= started)
            .cloned()
            .collect()
    }

    fn tcp_subnet_probe(&self, targets: &[Ipv4Addr]) {
        // قايمة الواجهات مرة واحدة: نداء النظام ده كان بيتكرر لكل هدف (٥١٢+ مرة) في المسح
        let local_addrs: Vec<IpAddr> = list_interfaces().iter().map(|iface| iface.addr).collect();
        // منفذنا الفعلي جزء من الفحص كمان: لو المنفذ الافتراضي كان مشغول وفتحنا غيره،
        // فالطرف التاني ممكن يكون في نفس الحالة بالظبط، والفحص لازم يجرّب المنفذين.
        // قبل كده كان بيجرّب الافتراضي بس، فجهازين الاتنين على منفذ احتياطي كانوا
        // ما بيتلاقوش أبدًا (tcpResponsesReceived = 0 مع إن الإعلانات واصلة).
        let mut ports: Vec<u16> = self.config.discovery_tcp_ports.clone();
        let own_port = self.tcp_port();
        if !ports.contains(&own_port) {
            ports.push(own_port);
        }
        // منافذ اتعلّمناها من إعلانات الأجهزة: من غيرها جهاز على 53318 بيتشاف
        // بالإعلان وعمره ما بيتفحص.
        for learned in self.learned_ports.lock().unwrap().iter() {
            if !ports.contains(learned) {
                ports.push(*learned);
            }
        }
        let mut endpoints = Vec::new();
        for target in targets {
            for port in &ports {
                let endpoint = SocketAddr::new(IpAddr::V4(*target), *port);
                if endpoint.port() == self.tcp_port()
                    && (target.is_loopback() || local_addrs.contains(&IpAddr::V4(*target)))
                {
                    continue;
                }
                endpoints.push(endpoint);
            }
        }
        for known in self.store.known_devices() {
            for endpoint in known.endpoints {
                if !endpoints.contains(&endpoint) {
                    endpoints.push(endpoint);
                }
            }
        }
        // الأجهزة اللي شفناها إعلان ومش مربوطة بعد: عنوانها في الإعلان هو
        // المنفذ اللي فتحته فعلًا (`tcp_port()` = المنفذ اللي اتربط، مش المطلوب).
        // قبل كده كنا بنفحص المنفذ اللي احنا تخيّلناه بس، فجهاز فتح 53318 بسبب
        // إن منفذه كان مشغول ما كانش بيتلاقى أبدًا — وده بالظبط اللي حصل.
        let observed: Vec<SocketAddr> = self
            .observations
            .lock()
            .unwrap()
            .values()
            .map(|o| o.endpoint)
            .collect();
        for endpoint in observed {
            if !endpoints.contains(&endpoint) {
                endpoints.push(endpoint);
            }
        }
        self.diagnostics.lock().unwrap().tcp_probes_sent += endpoints.len();
        // Bounded parallelism: fast on a /24, modest on weak hardware.
        let workers = 48usize;
        let chunks: Vec<Vec<SocketAddr>> = (0..workers)
            .map(|worker| {
                endpoints
                    .iter()
                    .copied()
                    .enumerate()
                    .filter(|(index, _)| index % workers == worker)
                    .map(|(_, endpoint)| endpoint)
                    .collect()
            })
            .filter(|chunk: &Vec<SocketAddr>| !chunk.is_empty())
            .collect();
        let identity = self.identity.clone();
        let own_port = self.tcp_port();
        let results: Vec<Vec<(SocketAddr, DeviceInfo)>> = thread::scope(|scope| {
            let handles: Vec<_> = chunks
                .into_iter()
                .map(|chunk| {
                    let identity = identity.clone();
                    scope.spawn(move || {
                        let mut found = Vec::new();
                        for endpoint in chunk {
                            // Short connect timeout via the shared HTTP helper's
                            // TLS connect is not configurable per-probe, so use
                            // a raw TCP pre-check first.
                            if TcpStream::connect_timeout(
                                &endpoint,
                                Duration::from_millis(180),
                            )
                            .is_err()
                            {
                                continue;
                            }
                            let body = serde_json::to_vec(&identity.info(own_port))
                                .unwrap_or_default();
                            let head = format!(
                                "POST /api/continuum-share/v1/discover HTTP/1.1\r\nHost: {endpoint}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                                body.len()
                            );
                            let Ok(mut tls) = connect_tls(
                                &identity,
                                endpoint,
                                &[HTTP_ALPN],
                                Duration::from_millis(500),
                            ) else {
                                continue;
                            };
                            if tls.stream.write_all(head.as_bytes()).is_err()
                                || tls.stream.write_all(&body).is_err()
                                || tls.stream.flush().is_err()
                            {
                                continue;
                            }
                            let mut reader =
                                BufReader::with_capacity(16 * 1024, tls.stream);
                            let Ok(response) = read_http_response(&mut reader) else {
                                continue;
                            };
                            if response.status != 200 {
                                continue;
                            }
                            let Ok(info) =
                                serde_json::from_slice::<DeviceInfo>(&response.body)
                            else {
                                continue;
                            };
                            if device_id_for_public_key(&info.public_key).as_deref()
                                == Some(info.device_id.as_str())
                            {
                                found.push((endpoint, info));
                            }
                        }
                        found
                    })
                })
                .collect();
            handles
                .into_iter()
                .filter_map(|handle| handle.join().ok())
                .collect()
        });
        let mut found_count = 0usize;
        for (endpoint, info) in results.into_iter().flatten() {
            if info.device_id == self.identity.device_id() {
                continue;
            }
            found_count += 1;
            let paired = self.store.is_known(&info.device_id);
            self.observe(ObservedDevice {
                endpoint: SocketAddr::new(endpoint.ip(), info.tcp_port),
                info,
                via: "tcp-subnet-probe".to_string(),
                observed_at_unix: now_unix(),
                paired,
                localsend_compatible: true,
            });
        }
        self.diagnostics.lock().unwrap().tcp_responses_received += found_count;
    }

    /// Direct-IP injection: probe one explicit endpoint (the escape hatch
    /// when multicast/mDNS/subnet discovery are filtered, e.g. hotspot AP
    /// isolation). Observes the peer exactly like a discovery hit.
    pub fn add_peer_by_ip(&self, ip: IpAddr, port: Option<u16>) -> Result<ObservedDevice> {
        let endpoint = SocketAddr::new(ip, port.unwrap_or(DEFAULT_TCP_PORT));
        if ip == IpAddr::V4(Ipv4Addr::new(10, 0, 2, 2)) {
            self.diag_note(
                "10.0.2.2 is the Android emulator host bridge: from inside the emulator it reaches the host machine; use the host's LAN IP for a real phone",
            );
        }
        let body = serde_json::to_vec(&self.info())?;
        let head = format!(
            "POST /api/continuum-share/v1/discover HTTP/1.1\r\nHost: {endpoint}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
            body.len()
        );
        let mut tls = connect_tls(
            &self.identity,
            endpoint,
            &[HTTP_ALPN],
            Duration::from_secs(5),
        )
        .map_err(|e| -> crate::util::BoxError {
            format!("direct-IP probe to {endpoint} failed: {e}").into()
        })?;
        tls.stream.write_all(head.as_bytes())?;
        tls.stream.write_all(&body)?;
        tls.stream.flush()?;
        let mut reader = BufReader::with_capacity(16 * 1024, tls.stream);
        let response = read_http_response(&mut reader)?;
        if response.status != 200 {
            return Err(format!(
                "direct-IP probe to {endpoint} returned HTTP {}",
                response.status
            )
            .into());
        }
        let info: DeviceInfo = serde_json::from_slice(&response.body)?;
        if device_id_for_public_key(&info.public_key).as_deref() != Some(info.device_id.as_str()) {
            return Err("direct-IP peer identity does not match its public key".into());
        }
        if info.device_id == self.identity.device_id() {
            return Err("direct-IP probe reached this device itself".into());
        }
        let observed = ObservedDevice {
            endpoint: SocketAddr::new(endpoint.ip(), info.tcp_port),
            info,
            via: "direct-ip".to_string(),
            observed_at_unix: now_unix(),
            paired: false,
            localsend_compatible: true,
        };
        let paired = self.store.is_known(&observed.info.device_id);
        let mut observed = observed;
        observed.paired = paired;
        self.observe(observed.clone());
        self.diag_note(format!(
            "direct-IP probe found {} at {}",
            observed.info.alias, observed.endpoint
        ));
        Ok(observed)
    }

    /// مسح كامل. بيتقفل دايمًا: حتى لو أي مرحلة رجعت بخطأ، `finished_at_unix` بيتحط،
    /// ومسحين متزامنين ما بيصفّروش اللقطة على بعض.
    pub fn refresh(&self, wait: Duration) -> Result<RefreshReport> {
        let _serialized = self.refresh_lock.lock().unwrap();
        let result = self.refresh_inner(wait);
        {
            let mut diag = self.diagnostics.lock().unwrap();
            if diag.finished_at_unix.is_none() {
                diag.finished_at_unix = Some(now_unix());
            }
        }
        result
    }

    fn refresh_inner(&self, wait: Duration) -> Result<RefreshReport> {
        let refresh_started = Instant::now();
        let started = now_unix();
        {
            let mut diag = self.diagnostics.lock().unwrap();
            let interface_changes = diag.interface_changes.clone();
            *diag = DiscoveryDiagnostics::new();
            diag.interface_changes = interface_changes;
            diag.interfaces = list_interfaces().iter().map(|i| i.label()).collect();
        }
        if !list_interfaces()
            .iter()
            .any(|i| matches!(i.addr, IpAddr::V4(ip) if !ip.is_loopback()))
        {
            // مفيش واجهة IPv4 حقيقية: المالتيكاست والفحص على الـ/24 هيرجعوا على
            // الـloopback وخلاص. من غير السطر ده المستخدم بيشوف قايمة فاضية وساكتة.
            self.diag_error(
                "no IPv4 network interface: discovery can only see this device until Wi-Fi or a direct link is up".to_string(),
            );
        }
        self.announce_all()?;
        if let Some(socket) = self.mdns_socket.lock().unwrap().clone() {
            match multicast_send(
                socket.as_ref(),
                &mdns_query_packet(),
                SocketAddr::new(IpAddr::V4(Ipv4Addr::new(224, 0, 0, 251)), MDNS_PORT),
                &list_interfaces(),
            ) {
                Ok(sent) => self.diagnostics.lock().unwrap().mdns_queries_sent += sent,
                Err(error) => self.diag_error(format!("mDNS query failed: {error}")),
            }
        }
        // Stage 1: give multicast/mDNS a brief chance, like LocalSend's
        // staged scan. Stage 2 (below) is the subnet fallback.
        let stage1 = Duration::from_millis(350).min(wait);
        thread::sleep(stage1);
        let mut targets = if self.recent_observations(started).is_empty() {
            subnet_probe_targets(&list_interfaces(), 512)
        } else {
            vec![Ipv4Addr::LOCALHOST]
        };
        // شبكة آخر جهاز شفناه: العنوان بيتغيّر مع الـDHCP، والإنترفيس الحالي ممكن
        // يكون شبكة تانية خالص — فالفحص بيمشي على الـ/24 بتاعه كمان.
        for peer in self.last_seen_peer_ips().into_iter().take(4) {
            let base = u32::from(peer) & 0xffff_ff00;
            for host in 1..=254u32 {
                let ip = Ipv4Addr::from(base | host);
                if !targets.contains(&ip) {
                    targets.push(ip);
                }
            }
        }
        if let Some(socket) = self.discovery_socket.lock().unwrap().clone() {
            let probe = Announcement::new(&self.identity, self.tcp_port(), "probe")?;
            let bytes = serde_json::to_vec(&probe)?;
            let mut sent = 0usize;
            let mut first_error: Option<String> = None;
            for target in &targets {
                match socket.send_to(&bytes, SocketAddr::new(IpAddr::V4(*target), DISCOVERY_PORT)) {
                    Ok(_) => sent += 1,
                    Err(error) => {
                        if first_error.is_none() {
                            first_error = Some(error.to_string());
                        }
                    }
                }
            }
            self.diagnostics.lock().unwrap().subnet_probes_sent += sent;
            if sent == 0 {
                if let Some(error) = first_error {
                    self.diag_error(format!(
                        "UDP subnet probe could not send (environment/network blocks UDP): {error}"
                    ));
                }
            }
        } else {
            self.diag_error("discovery socket unavailable; UDP subnet probe skipped".to_string());
        }
        // TCP fallback: works where multicast/UDP are filtered but unicast
        // TCP is allowed, and lets two instances on one machine discover
        // each other. The probe is reciprocal: the peer observes us too.
        self.tcp_subnet_probe(&targets);
        let elapsed = refresh_started.elapsed();
        if elapsed < wait {
            thread::sleep(wait - elapsed);
        }
        let devices = self.recent_observations(started);
        {
            let mut diag = self.diagnostics.lock().unwrap();
            diag.finished_at_unix = Some(now_unix());
            if devices.is_empty() {
                diag.note(
                    "no peer answered multicast, mDNS, UDP/TCP subnet probe, or LocalSend discovery; likely causes: peer app closed, different network, AP isolation, firewall/public network profile, or VPN routing",
                );
                diag.note(
                    "escape hatch: add the peer by direct IP (add-peer --ip <address>); on an Android emulator, 10.0.2.2 reaches the host machine",
                );
            }
        }
        Ok(RefreshReport {
            devices,
            diagnostics: self.diagnostics(),
        })
    }
}

impl Node {
    fn handle_tcp(
        &self,
        tls_config: Arc<rustls::ServerConfig>,
        tcp: TcpStream,
        peer_addr: SocketAddr,
    ) -> Result<()> {
        let accepted = accept_tls(tls_config, tcp, peer_addr)?;
        if accepted.alpn.as_deref() == Some(OUR_ALPN) {
            self.handle_our_connection(accepted)
        } else {
            self.handle_localsend_http(accepted)
        }
    }

    fn handle_our_connection(&self, mut accepted: crate::tls::AcceptedTls) -> Result<()> {
        let first = read_control(&mut accepted.stream)?;
        match first {
            ControlMessage::PairHello {
                device,
                client_nonce,
            } => self.handle_pair(accepted, device, client_nonce),
            ControlMessage::AuthHello { device } => {
                let authenticated = self.authenticate(accepted, device)?;
                self.handle_authenticated(authenticated)
            }
            ControlMessage::ChunkHello {
                device_id,
                transfer_id,
                session_token,
            } => self.handle_chunk_connection(accepted, device_id, transfer_id, session_token),
            other => {
                let _ = write_control(
                    &mut accepted.stream,
                    &ControlMessage::Error {
                        code: "unexpected-message".into(),
                        message: format!("unexpected first message: {other:?}"),
                    },
                );
                Err("unexpected first protocol message".into())
            }
        }
    }

    fn handle_pair(
        &self,
        mut accepted: crate::tls::AcceptedTls,
        client: DeviceInfo,
        client_nonce: String,
    ) -> Result<()> {
        let Some(code) = self.pair_code.lock().unwrap().clone() else {
            write_control(
                &mut accepted.stream,
                &ControlMessage::Error {
                    code: "pairing-closed".into(),
                    message: "pairing is not open on this device".into(),
                },
            )?;
            return Err("pairing attempted while closed".into());
        };
        if device_id_for_public_key(&client.public_key).as_deref()
            != Some(client.device_id.as_str())
        {
            return Err("pairing client device id does not match public key".into());
        }
        if let Some(fp) = &accepted.client_fingerprint {
            if !fp.eq_ignore_ascii_case(&client.tls_fingerprint) {
                return Err("pairing client TLS fingerprint mismatch".into());
            }
        }
        let server_nonce = random_hex(16);
        let server = self.info();
        let server_code_proof = pair_code_proof(
            &code,
            &client.device_id,
            &server.device_id,
            &client_nonce,
            &server_nonce,
            "server",
        );
        write_control(
            &mut accepted.stream,
            &ControlMessage::PairChallenge {
                device: server.clone(),
                server_nonce: server_nonce.clone(),
                server_code_proof,
            },
        )?;
        let proof = read_control(&mut accepted.stream)?;
        let ControlMessage::PairProof {
            client_code_proof,
            signature,
        } = proof
        else {
            return Err("expected pairing proof".into());
        };
        let expected = pair_code_proof(
            &code,
            &client.device_id,
            &server.device_id,
            &client_nonce,
            &server_nonce,
            "client",
        );
        if !constant_time_eq(expected.as_bytes(), client_code_proof.as_bytes()) {
            write_control(
                &mut accepted.stream,
                &ControlMessage::Error {
                    code: "bad-pair-code".into(),
                    message: "pairing code proof failed".into(),
                },
            )?;
            return Err("pairing code proof failed".into());
        }
        let transcript = pair_transcript(
            &client.device_id,
            &server.device_id,
            &client_nonce,
            &server_nonce,
        );
        if !verify_signature(&client.public_key, &transcript, &signature) {
            return Err("pairing signature verification failed".into());
        }
        // One-time code: consumed only after a fully verified pairing.
        *self.pair_code.lock().unwrap() = None;
        let endpoint = SocketAddr::new(accepted.peer_addr.ip(), client.tcp_port);
        // زوجة مع نفسنا مالهاش معنى، وممنوع تتخزن في المخزن وقايمة الأجهزة
        if client.device_id != self.identity.device_id() {
            self.store
                .upsert_known(KnownDevice::new(client.clone(), Some(endpoint)))?;
        }
        let accepted_signature = self.identity.sign(&transcript)?;
        write_control(
            &mut accepted.stream,
            &ControlMessage::PairAccepted {
                signature: accepted_signature,
            },
        )?;
        let sas = sas_code(
            &client.device_id,
            &server.device_id,
            &client.public_key,
            &server.public_key,
            &client_nonce,
            &server_nonce,
        );
        *self.last_pairing_sas.lock().unwrap() = Some(PairingSas {
            sas_code: sas.clone(),
            peer_alias: client.alias.clone(),
            peer_device_id: client.device_id.clone(),
            at_unix: now_unix(),
        });
        self.diag_note(format!(
            "paired with {}; SAS code {sas} (compare with the other device)",
            client.alias
        ));
        Ok(())
    }

    fn authenticate(
        &self,
        mut accepted: crate::tls::AcceptedTls,
        device: DeviceInfo,
    ) -> Result<(crate::tls::AcceptedTls, KnownDevice)> {
        let Some(known) = self.store.known(&device.device_id) else {
            self.note_inbound(format!("رفض: {} مش مربوط بالجهاز ده", device.alias));
            write_control(
                &mut accepted.stream,
                &ControlMessage::Error {
                    code: "not-paired".into(),
                    message: "device is not paired with this device".into(),
                },
            )?;
            return Err("unpaired device attempted transfer".into());
        };
        if known.info.public_key != device.public_key
            || !known
                .info
                .tls_fingerprint
                .eq_ignore_ascii_case(&device.tls_fingerprint)
        {
            return Err("authenticated device identity differs from paired record".into());
        }
        if let Some(fp) = &accepted.client_fingerprint {
            if !fp.eq_ignore_ascii_case(&known.info.tls_fingerprint) {
                return Err("client TLS fingerprint differs from paired record".into());
            }
        } else {
            return Err("paired transfer requires a client TLS certificate".into());
        }
        let server_nonce = random_hex(16);
        write_control(
            &mut accepted.stream,
            &ControlMessage::AuthChallenge {
                server_nonce: server_nonce.clone(),
            },
        )?;
        let proof = read_control(&mut accepted.stream)?;
        let ControlMessage::AuthProof { signature } = proof else {
            return Err("expected auth proof".into());
        };
        if !verify_signature(
            &known.info.public_key,
            &auth_transcript(&known.info.device_id, &server_nonce),
            &signature,
        ) {
            return Err("auth signature verification failed".into());
        }
        write_control(
            &mut accepted.stream,
            &ControlMessage::AuthAccepted {
                device: self.info(),
            },
        )?;
        let endpoint = SocketAddr::new(accepted.peer_addr.ip(), device.tcp_port);
        let _ = self
            .store
            .observe_known(&known.info.device_id, endpoint, "transfer");
        Ok((accepted, known))
    }

    fn handle_authenticated(
        &self,
        (mut accepted, known): (crate::tls::AcceptedTls, KnownDevice),
    ) -> Result<()> {
        loop {
            let message = match read_control(&mut accepted.stream) {
                Ok(message) => message,
                Err(_) => return Ok(()),
            };
            match message {
                ControlMessage::TransferOffer {
                    transfer_id,
                    payload,
                    chunk_size,
                    chunk_hashes,
                } => {
                    let status = self.begin_transfer(
                        &known.info.device_id,
                        transfer_id,
                        payload,
                        chunk_size,
                        chunk_hashes,
                    )?;
                    write_control(&mut accepted.stream, &status)?;
                }
                ControlMessage::TransferQuery { transfer_id } => {
                    let status = self.transfer_status(&known.info.device_id, &transfer_id)?;
                    write_control(&mut accepted.stream, &status)?;
                }
                _ => {
                    write_control(
                        &mut accepted.stream,
                        &ControlMessage::Error {
                            code: "unexpected-message".into(),
                            message: "expected transfer offer/query".into(),
                        },
                    )?;
                }
            }
        }
    }

    fn begin_transfer(
        &self,
        sender_device_id: &str,
        transfer_id: String,
        payload: PayloadDescriptor,
        chunk_size: u32,
        chunk_hashes: Vec<String>,
    ) -> Result<ControlMessage> {
        let session = self.transfers.begin_or_resume(
            transfer_id.clone(),
            sender_device_id.to_string(),
            payload,
            chunk_size,
            chunk_hashes,
        )?;
        let complete = session.complete;
        let have_chunks = session.have_chunks.clone();
        let received_path = session.received_path.clone();
        let token = if complete { None } else { Some(random_hex(32)) };
        let session_arc = {
            let mut sessions = self.sessions.lock().unwrap();
            if let Some(active) = sessions.get_mut(&transfer_id) {
                if active.sender_device_id != sender_device_id {
                    return Err("transfer belongs to another sender".into());
                }
                if let Some(token) = &token {
                    active.token = token.clone();
                    active.expires_at_unix = now_unix() + 3600;
                }
                active.session.clone()
            } else {
                let arc = Arc::new(Mutex::new(session));
                sessions.insert(
                    transfer_id.clone(),
                    ActiveSession {
                        sender_device_id: sender_device_id.to_string(),
                        token: token.clone().unwrap_or_default(),
                        expires_at_unix: now_unix() + 3600,
                        session: arc.clone(),
                    },
                );
                arc
            }
        };
        // Refresh the in-memory session from disk in case this is a resume
        // after receiver restart or a previous interrupted sender.
        if let Some(on_disk) = self.transfers.load(&transfer_id)? {
            *session_arc.lock().unwrap() = on_disk;
        }
        Ok(ControlMessage::TransferStatus {
            transfer_id,
            have_chunks,
            complete,
            session_token: token,
            received_path,
        })
    }

    fn transfer_status(&self, sender_device_id: &str, transfer_id: &str) -> Result<ControlMessage> {
        let session = self
            .transfers
            .load(transfer_id)?
            .ok_or("unknown transfer")?;
        if session.sender_device_id != sender_device_id {
            return Err("transfer belongs to another sender".into());
        }
        if session.complete {
            Ok(ControlMessage::TransferComplete {
                transfer_id: transfer_id.to_string(),
                received_path: session.received_path.clone().unwrap_or_default(),
                sha256: session.payload.sha256.clone(),
            })
        } else {
            Ok(ControlMessage::TransferStatus {
                transfer_id: transfer_id.to_string(),
                have_chunks: session.have_chunks,
                complete: false,
                session_token: None,
                received_path: None,
            })
        }
    }

    fn handle_chunk_connection(
        &self,
        mut accepted: crate::tls::AcceptedTls,
        device_id: String,
        transfer_id: String,
        session_token: String,
    ) -> Result<()> {
        let session_arc = {
            let sessions = self.sessions.lock().unwrap();
            let Some(active) = sessions.get(&transfer_id) else {
                write_control(
                    &mut accepted.stream,
                    &ControlMessage::Error {
                        code: "unknown-session".into(),
                        message: "unknown transfer session".into(),
                    },
                )?;
                return Err("chunk connection for unknown session".into());
            };
            if active.sender_device_id != device_id
                || !constant_time_eq(active.token.as_bytes(), session_token.as_bytes())
                || active.expires_at_unix < now_unix()
            {
                write_control(
                    &mut accepted.stream,
                    &ControlMessage::Error {
                        code: "bad-session-token".into(),
                        message: "invalid or expired transfer session token".into(),
                    },
                )?;
                return Err("invalid transfer session token".into());
            }
            active.session.clone()
        };
        if let Some(known) = self.store.known(&device_id) {
            match &accepted.client_fingerprint {
                Some(fp) if fp.eq_ignore_ascii_case(&known.info.tls_fingerprint) => {}
                _ => return Err("chunk connection TLS fingerprint mismatch".into()),
            }
        } else {
            return Err("chunk connection from unpaired device".into());
        }
        write_control(
            &mut accepted.stream,
            &ControlMessage::AuthAccepted {
                device: self.info(),
            },
        )?;
        loop {
            let (header, data) = match read_chunk(&mut accepted.stream) {
                Ok(chunk) => chunk,
                Err(_) => return Ok(()),
            };
            if header.transfer_id != transfer_id
                || !constant_time_eq(header.session_token.as_bytes(), session_token.as_bytes())
            {
                write_ack(
                    &mut accepted.stream,
                    &ChunkAck {
                        index: header.index,
                        accepted: false,
                        complete: false,
                        message: Some("session mismatch".into()),
                    },
                )?;
                continue;
            }
            let result = {
                let mut session = session_arc.lock().unwrap();
                self.transfers.write_chunk(
                    &mut session,
                    header.index,
                    header.offset,
                    &data,
                    &header.sha256,
                )
            };
            match result {
                Ok(complete) => write_ack(
                    &mut accepted.stream,
                    &ChunkAck {
                        index: header.index,
                        accepted: true,
                        complete,
                        message: None,
                    },
                )?,
                Err(error) => write_ack(
                    &mut accepted.stream,
                    &ChunkAck {
                        index: header.index,
                        accepted: false,
                        complete: false,
                        message: Some(error.to_string()),
                    },
                )?,
            }
        }
    }

    pub fn pair(&self, endpoint: SocketAddr, code: &str) -> Result<KnownDevice> {
        Ok(self.pair_with_sas(endpoint, code)?.known)
    }

    pub fn pair_with_sas(&self, endpoint: SocketAddr, code: &str) -> Result<PairOutcome> {
        let mut tls = connect_tls(
            &self.identity,
            endpoint,
            &[OUR_ALPN],
            Duration::from_secs(10),
        )?;
        let client = self.info();
        let client_nonce = random_hex(16);
        write_control(
            &mut tls.stream,
            &ControlMessage::PairHello {
                device: client.clone(),
                client_nonce: client_nonce.clone(),
            },
        )?;
        let challenge = read_control(&mut tls.stream)?;
        let ControlMessage::PairChallenge {
            device: server,
            server_nonce,
            server_code_proof,
        } = challenge
        else {
            return Err(format!("pairing refused: {challenge:?}").into());
        };
        if device_id_for_public_key(&server.public_key).as_deref()
            != Some(server.device_id.as_str())
        {
            return Err("server device id does not match public key".into());
        }
        if let Some(fp) = &tls.server_fingerprint {
            if !fp.eq_ignore_ascii_case(&server.tls_fingerprint) {
                return Err("server TLS fingerprint mismatch during pairing".into());
            }
        }
        let expected_server_proof = pair_code_proof(
            code,
            &client.device_id,
            &server.device_id,
            &client_nonce,
            &server_nonce,
            "server",
        );
        if !constant_time_eq(
            expected_server_proof.as_bytes(),
            server_code_proof.as_bytes(),
        ) {
            return Err("server pairing code proof failed (wrong code or wrong device)".into());
        }
        let transcript = pair_transcript(
            &client.device_id,
            &server.device_id,
            &client_nonce,
            &server_nonce,
        );
        write_control(
            &mut tls.stream,
            &ControlMessage::PairProof {
                client_code_proof: pair_code_proof(
                    code,
                    &client.device_id,
                    &server.device_id,
                    &client_nonce,
                    &server_nonce,
                    "client",
                ),
                signature: self.identity.sign(&transcript)?,
            },
        )?;
        let accepted = read_control(&mut tls.stream)?;
        let ControlMessage::PairAccepted { signature } = accepted else {
            return Err(format!("pairing not accepted: {accepted:?}").into());
        };
        if !verify_signature(&server.public_key, &transcript, &signature) {
            return Err("server pairing signature verification failed".into());
        }
        let sas = sas_code(
            &client.device_id,
            &server.device_id,
            &client.public_key,
            &server.public_key,
            &client_nonce,
            &server_nonce,
        );
        *self.last_pairing_sas.lock().unwrap() = Some(PairingSas {
            sas_code: sas.clone(),
            peer_alias: server.alias.clone(),
            peer_device_id: server.device_id.clone(),
            at_unix: now_unix(),
        });
        let known = KnownDevice::new(server, Some(endpoint));
        // نفس القاعدة: جهازنا ما يتخزنش كجهاز معروف
        if known.info.device_id != self.identity.device_id() {
            self.store.upsert_known(known.clone())?;
        }
        Ok(PairOutcome {
            known,
            sas_code: sas,
        })
    }

    /// كل عناوين الطرف ده المعروفة، الأحدث الأول.
    ///
    /// العنوان الواحد ما بيكفيش: الجهاز بيتنقّل بين راوتر وهوت سبوت وواي فاي
    /// مباشر، وعنوانه القديم بيفضل مخزّن. اللي بيرجع هنا قايمة، والاتصال بيجرّبها
    /// واحدة واحدة ([`Node::connect_peer`]) بدل ما يفشل على أول عنوان بايت.
    fn resolve_peer(&self, peer: &str) -> Result<(KnownDevice, Vec<SocketAddr>)> {
        let known_devices = self.store.known_devices();
        if let Ok(endpoint) = peer.parse::<SocketAddr>() {
            for known in known_devices {
                if known.endpoints.contains(&endpoint) {
                    return Ok((known, vec![endpoint]));
                }
            }
            return Err(
                format!("endpoint {endpoint} is not a paired known device; pair first").into(),
            );
        }
        let matches: Vec<KnownDevice> = known_devices
            .into_iter()
            .filter(|d| {
                d.info.device_id == peer
                    || d.info.device_id.starts_with(peer)
                    || d.info.alias.eq_ignore_ascii_case(peer)
            })
            .collect();
        if matches.len() != 1 {
            return Err(format!(
                "peer '{peer}' matched {} paired devices; use a unique device id prefix",
                matches.len()
            )
            .into());
        }
        let known = matches.into_iter().next().unwrap();
        if known.endpoints.is_empty() {
            return Err("paired device has no known endpoint; refresh discovery first".into());
        }
        let mut endpoints = known.endpoints.clone();
        // ملاحظة حيّة أحدث من المخزّن: بنحطها الأول.
        if let Some(observed) = self
            .observations
            .lock()
            .unwrap()
            .get(&known.info.device_id)
            .cloned()
        {
            endpoints.retain(|e| *e != observed.endpoint);
            endpoints.insert(0, observed.endpoint);
        }
        Ok((known, endpoints))
    }

    /// قراءة رسالة تحكّم من الطرف التاني بمهلة قصيرة ومعلومة.
    ///
    /// مهل السوكيت ١٢٠ ثانية (مناسبة لنقل بايتات بطيء)، لكن الانتظار على **رد
    /// تحكّم** مش نقل: لو الطرف التاني ما ردّش في ٢٠ ثانية، ده مش بطء — ده جهاز
    /// قافل أو واقف. الرسالة بتقول كده بالنص بدل ما تفضل الشاشة ساكتة دقيقتين.
    fn read_control_within(
        stream: &mut crate::tls::ClientTls,
        wait: Duration,
    ) -> Result<ControlMessage> {
        stream
            .stream
            .sock
            .set_read_timeout(Some(wait))
            .map_err(|e| -> crate::util::BoxError { format!("socket timeout setup failed: {e}").into() })?;
        let message = read_control(&mut stream.stream).map_err(|e| -> crate::util::BoxError {
            format!("peer did not answer within {}s: {e}", wait.as_secs()).into()
        })?;
        let _ = stream
            .stream
            .sock
            .set_read_timeout(Some(Duration::from_secs(120)));
        Ok(message)
    }

    /// اتصال TLS بأول عنوان بيرد، مع التحقق من بصمة الجهاز المربوط.
    fn try_connect(
        &self,
        known: &KnownDevice,
        endpoints: &[SocketAddr],
    ) -> Result<(SocketAddr, crate::tls::ClientTls)> {
        let mut last: Option<crate::util::BoxError> = None;
        for endpoint in endpoints {
            match connect_tls(
                &self.identity,
                *endpoint,
                &[OUR_ALPN],
                Duration::from_secs(10),
            ) {
                Ok(tls) => {
                    if let Some(fp) = &tls.server_fingerprint {
                        if !fp.eq_ignore_ascii_case(&known.info.tls_fingerprint) {
                            last = Some("peer TLS fingerprint differs from paired record".into());
                            continue;
                        }
                    }
                    return Ok((*endpoint, tls));
                }
                Err(error) => last = Some(error),
            }
        }
        Err(last.unwrap_or_else(|| "no endpoint to try".into()))
    }

    /// الاتصال بالطرف: كل العناوين المخزّنة، وبعدها تحديث اكتشاف واحد وإعادة
    /// محاولة — لأن العنوان بيتغيّر لوحده والاقتران مش محتاج يتكرّر عشان كده.
    fn connect_peer(&self, peer: &str) -> Result<(KnownDevice, SocketAddr, crate::tls::ClientTls)> {
        let (known, endpoints) = self.resolve_peer(peer)?;
        let first_error = match self.try_connect(&known, &endpoints) {
            Ok((used, tls)) => return Ok((known, used, tls)),
            Err(error) => error,
        };
        self.diag_note(format!(
            "connect to {} failed on {} known address(es) ({}); refreshing discovery once",
            known.info.alias,
            endpoints.len(),
            first_error
        ));
        let _ = self.refresh(Duration::from_millis(1200));
        let (known, endpoints) = self.resolve_peer(peer)?;
        match self.try_connect(&known, &endpoints) {
            Ok((used, tls)) => Ok((known, used, tls)),
            Err(_) => Err(first_error),
        }
    }

    pub fn send_prepared(
        &self,
        peer: &str,
        prepared: PreparedPayload,
        options: SendOptions,
    ) -> Result<TransferReceipt> {
        self.send_prepared_with_progress(peer, prepared, options, &mut |_, _| {})
    }

    /// نفس `send_prepared`، بس بيبلّغ تقدّم بالبايت (المرسل، الإجمالي) كل ~١٢٠ مللي.
    pub fn send_prepared_with_progress(
        &self,
        peer: &str,
        prepared: PreparedPayload,
        options: SendOptions,
        progress: &mut dyn FnMut(u64, u64),
    ) -> Result<TransferReceipt> {
        let started = Instant::now();
        let (_known, endpoint, mut tls) = self.connect_peer(peer)?;
        let transfer_id = prepared.transfer_id(self.identity.device_id());
        write_control(
            &mut tls.stream,
            &ControlMessage::AuthHello {
                device: self.info(),
            },
        )?;
        let challenge = Self::read_control_within(&mut tls, Duration::from_secs(20))?;
        let ControlMessage::AuthChallenge { server_nonce } = challenge else {
            return Err(format!("authentication refused: {challenge:?}").into());
        };
        write_control(
            &mut tls.stream,
            &ControlMessage::AuthProof {
                signature: self
                    .identity
                    .sign(&auth_transcript(self.identity.device_id(), &server_nonce))?,
            },
        )?;
        let accepted = read_control(&mut tls.stream)?;
        if !matches!(accepted, ControlMessage::AuthAccepted { .. }) {
            return Err(format!("authentication not accepted: {accepted:?}").into());
        }
        write_control(
            &mut tls.stream,
            &ControlMessage::TransferOffer {
                transfer_id: transfer_id.clone(),
                payload: prepared.descriptor.clone(),
                chunk_size: prepared.chunk_size,
                chunk_hashes: prepared.chunk_hashes.clone(),
            },
        )?;
        let status = Self::read_control_within(&mut tls, Duration::from_secs(20))?;
        let ControlMessage::TransferStatus {
            have_chunks,
            complete,
            session_token,
            received_path,
            ..
        } = status
        else {
            return Err(format!("transfer offer refused: {status:?}").into());
        };
        let total_chunks = prepared.chunk_hashes.len();
        let resumed_chunks = have_chunks.len();
        if complete {
            return Ok(TransferReceipt {
                transfer_id,
                payload_name: prepared.descriptor.name.clone(),
                payload_size: prepared.descriptor.size,
                total_chunks,
                resumed_chunks,
                sent_chunks: 0,
                sent_bytes: 0,
                elapsed_ms: started.elapsed().as_millis(),
                throughput_bytes_per_sec: 0.0,
                received_path,
            });
        }
        let token = session_token.ok_or("receiver did not issue a session token")?;
        let missing = missing_chunks(total_chunks, &have_chunks);
        let streams = options
            .parallel_streams
            .clamp(1, 16)
            .min(missing.len().max(1));
        let prepared = Arc::new(prepared);
        let sent_chunks = Arc::new(AtomicUsize::new(0));
        let sent_bytes = Arc::new(AtomicUsize::new(0));
        let mut handles = Vec::new();
        for stream_index in 0..streams {
            let assigned: Vec<u32> = missing
                .iter()
                .copied()
                .filter(|index| (*index as usize) % streams == stream_index)
                .collect();
            if assigned.is_empty() {
                continue;
            }
            let identity = self.identity.clone();
            let prepared = prepared.clone();
            let transfer_id = transfer_id.clone();
            let token = token.clone();
            let sent_chunks = sent_chunks.clone();
            let sent_bytes = sent_bytes.clone();
            let delay = options.chunk_delay_ms;
            let fail_after = options.fail_after_chunks;
            handles.push(thread::spawn(move || -> Result<()> {
                let mut worker =
                    connect_tls(&identity, endpoint, &[OUR_ALPN], Duration::from_secs(10))?;
                write_control(
                    &mut worker.stream,
                    &ControlMessage::ChunkHello {
                        device_id: identity.device_id().to_string(),
                        transfer_id: transfer_id.clone(),
                        session_token: token.clone(),
                    },
                )?;
                let accepted = read_control(&mut worker.stream)?;
                if !matches!(accepted, ControlMessage::AuthAccepted { .. }) {
                    return Err(format!("chunk stream refused: {accepted:?}").into());
                }
                let mut reader = prepared.source.reader()?;
                for index in assigned {
                    if let Some(limit) = fail_after {
                        if sent_chunks.load(Ordering::SeqCst) >= limit {
                            return Err("simulated interruption".into());
                        }
                    }
                    let offset = index as u64 * prepared.chunk_size as u64;
                    let length = if prepared.descriptor.size == 0 {
                        0
                    } else {
                        ((prepared.descriptor.size - offset).min(prepared.chunk_size as u64))
                            as usize
                    };
                    let data = reader.read_chunk(offset, length)?;
                    let header = ChunkHeader {
                        transfer_id: transfer_id.clone(),
                        session_token: token.clone(),
                        index,
                        offset,
                        length: length as u32,
                        sha256: prepared.chunk_hashes[index as usize].clone(),
                    };
                    write_chunk(&mut worker.stream, &header, &data)?;
                    let ack = read_ack(&mut worker.stream)?;
                    if !ack.accepted {
                        return Err(format!(
                            "chunk {index} rejected: {}",
                            ack.message.unwrap_or_default()
                        )
                        .into());
                    }
                    sent_chunks.fetch_add(1, Ordering::SeqCst);
                    sent_bytes.fetch_add(length, Ordering::SeqCst);
                    if delay > 0 {
                        thread::sleep(Duration::from_millis(delay));
                    }
                }
                Ok(())
            }));
        }
        // تقدّم حقيقي: بنقرا العدّاد المشترك اللي الـworkers بيحدّثوه، من غير ما
        // نلمس مسار الإرسال نفسه. لو النقل خلص قبل أول قراءة مفيش تقرير — الواجهة
        // بتقفل الجوب على ١٠٠٪ في الحالتين.
        let total_payload_bytes = prepared.descriptor.size;
        while !handles.iter().all(|handle| handle.is_finished()) {
            progress(sent_bytes.load(Ordering::SeqCst) as u64, total_payload_bytes);
            thread::sleep(Duration::from_millis(120));
        }
        let mut first_error: Option<String> = None;
        for handle in handles {
            match handle.join() {
                Ok(Ok(())) => {}
                Ok(Err(error)) => {
                    if first_error.is_none() {
                        first_error = Some(error.to_string());
                    }
                }
                Err(_) => {
                    if first_error.is_none() {
                        first_error = Some("chunk worker panicked".to_string());
                    }
                }
            }
        }
        if let Some(error) = first_error {
            return Err(error.into());
        }
        write_control(
            &mut tls.stream,
            &ControlMessage::TransferQuery {
                transfer_id: transfer_id.clone(),
            },
        )?;
        let final_status = read_control(&mut tls.stream)?;
        let received_path = match final_status {
            ControlMessage::TransferComplete { received_path, .. } => Some(received_path),
            other => {
                return Err(format!("transfer did not complete: {other:?}").into());
            }
        };
        let elapsed = started.elapsed();
        let sent_bytes_value = sent_bytes.load(Ordering::SeqCst) as u64;
        Ok(TransferReceipt {
            transfer_id,
            payload_name: prepared.descriptor.name.clone(),
            payload_size: prepared.descriptor.size,
            total_chunks,
            resumed_chunks,
            sent_chunks: sent_chunks.load(Ordering::SeqCst),
            sent_bytes: sent_bytes_value,
            elapsed_ms: elapsed.as_millis(),
            throughput_bytes_per_sec: if elapsed.as_secs_f64() > 0.0 {
                sent_bytes_value as f64 / elapsed.as_secs_f64()
            } else {
                0.0
            },
            received_path,
        })
    }

    pub fn send_file(
        &self,
        peer: &str,
        path: &std::path::Path,
        kind: PayloadKind,
        options: SendOptions,
    ) -> Result<TransferReceipt> {
        let prepared = PreparedPayload::from_file(path, kind, None, DEFAULT_CHUNK_SIZE)?;
        self.send_prepared(peer, prepared, options)
    }

    /// إرسال ملف واحد مع تقرير تقدّم بالبايت (نفس فكرة المجلد، لملف واحد).
    pub fn send_file_with_progress(
        &self,
        peer: &str,
        path: &std::path::Path,
        kind: PayloadKind,
        options: SendOptions,
        progress: &mut dyn FnMut(u64, u64),
    ) -> Result<TransferReceipt> {
        let prepared = PreparedPayload::from_file(path, kind, None, DEFAULT_CHUNK_SIZE)?;
        self.send_prepared_with_progress(peer, prepared, options, progress)
    }

    pub fn send_text(
        &self,
        peer: &str,
        text: &str,
        options: SendOptions,
    ) -> Result<TransferReceipt> {
        let prepared = PreparedPayload::from_bytes(
            text.as_bytes().to_vec(),
            PayloadKind::Text,
            "message.txt".to_string(),
            "text/plain; charset=utf-8".to_string(),
            serde_json::json!({"encoding": "utf-8"}),
            DEFAULT_CHUNK_SIZE,
        )?;
        self.send_prepared(peer, prepared, options)
    }

    pub fn send_clipboard(
        &self,
        peer: &str,
        bytes: Vec<u8>,
        mime_type: &str,
        options: SendOptions,
    ) -> Result<TransferReceipt> {
        let extension = if mime_type == "image/png" {
            "png"
        } else if mime_type.starts_with("text/") {
            "txt"
        } else {
            "bin"
        };
        let prepared = PreparedPayload::from_bytes(
            bytes,
            PayloadKind::Clipboard,
            format!("clipboard.{extension}"),
            mime_type.to_string(),
            serde_json::json!({"slot": "clipboard", "formats": [mime_type]}),
            DEFAULT_CHUNK_SIZE,
        )?;
        self.send_prepared(peer, prepared, options)
    }

    /// Recursive folder send: relative paths preserved, empty directories
    /// recreated, symlinks skipped (never followed), per-file resume via
    /// the normal chunked transfer. Progress fires after each file.
    pub fn send_folder(
        &self,
        peer: &str,
        path: &std::path::Path,
        options: SendOptions,
    ) -> Result<FolderReceipt> {
        self.send_folder_with_progress(peer, path, options, &mut |_| {})
    }

    pub fn send_folder_with_progress(
        &self,
        peer: &str,
        path: &std::path::Path,
        options: SendOptions,
        progress: &mut dyn FnMut(FolderProgress),
    ) -> Result<FolderReceipt> {
        if !path.is_dir() {
            return Err(format!("not a directory: {}", path.display()).into());
        }
        let folder_name = path
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .unwrap_or_else(|| "folder".to_string());
        let mut entries: Vec<(String, PathBuf, bool)> = Vec::new();
        let mut skipped_symlinks = 0usize;
        fn walk(
            root: &std::path::Path,
            dir: &std::path::Path,
            entries: &mut Vec<(String, PathBuf, bool)>,
            skipped: &mut usize,
        ) -> Result<()> {
            let mut children: Vec<PathBuf> = fs::read_dir(dir)?
                .filter_map(|e| e.ok().map(|e| e.path()))
                .collect();
            children.sort();
            for child in children {
                let meta = fs::symlink_metadata(&child)?;
                let relative = child
                    .strip_prefix(root)
                    .map(|p| p.to_string_lossy().replace('\\', "/"))
                    .unwrap_or_default();
                if meta.file_type().is_symlink() {
                    *skipped += 1;
                    continue;
                }
                if meta.is_dir() {
                    let is_empty = fs::read_dir(&child)?.next().is_none();
                    if is_empty {
                        entries.push((relative, child.clone(), true));
                    } else {
                        walk(root, &child, entries, skipped)?;
                    }
                } else if meta.is_file() {
                    entries.push((relative, child, false));
                }
            }
            Ok(())
        }
        walk(path, path, &mut entries, &mut skipped_symlinks)?;
        let total_files = entries.len();
        let total_bytes: u64 = entries
            .iter()
            .filter(|(_, _, is_dir)| !is_dir)
            .map(|(_, p, _)| fs::metadata(p).map(|m| m.len()).unwrap_or(0))
            .sum();
        let mut receipts = Vec::new();
        let mut sent_bytes = 0u64;
        let mut resumed_chunks = 0usize;
        for (index, (relative, file_path, is_dir)) in entries.iter().enumerate() {
            let Some(safe_relative) = sanitize_relative_path(relative) else {
                return Err(format!("unsafe relative path in folder: {relative}").into());
            };
            let metadata = serde_json::json!({
                "folder": folder_name,
                "relativePath": safe_relative,
                "directory": is_dir,
            });
            let prepared = if *is_dir {
                PreparedPayload::from_bytes(
                    Vec::new(),
                    PayloadKind::Folder,
                    safe_relative.clone(),
                    "application/x-directory".to_string(),
                    metadata,
                    DEFAULT_CHUNK_SIZE,
                )?
            } else {
                PreparedPayload::from_file_named(
                    file_path,
                    PayloadKind::Folder,
                    safe_relative.clone(),
                    metadata,
                    DEFAULT_CHUNK_SIZE,
                )?
            };
            let receipt = self.send_prepared(peer, prepared, options.clone())?;
            sent_bytes += receipt.sent_bytes;
            resumed_chunks += receipt.resumed_chunks;
            progress(FolderProgress {
                relative_path: safe_relative,
                file_index: index + 1,
                total_files,
                file_bytes: receipt.payload_size,
                sent_bytes,
                total_bytes,
            });
            receipts.push(receipt);
        }
        Ok(FolderReceipt {
            folder: folder_name,
            total_files,
            total_bytes,
            sent_bytes,
            resumed_chunks,
            skipped_symlinks,
            files: receipts,
        })
    }
}

impl Node {
    fn handle_localsend_http(&self, accepted: crate::tls::AcceptedTls) -> Result<()> {
        let peer_addr = accepted.peer_addr;
        let client_fingerprint = accepted.client_fingerprint.clone();
        let mut reader = BufReader::with_capacity(64 * 1024, accepted.stream);
        let request = read_http_request(&mut reader)?;
        match (request.method.as_str(), request.path.as_str()) {
            ("GET", "/api/localsend/v2/info") => {
                let info =
                    LocalSendDevice::ours(&self.identity, self.tcp_port(), None).info_variant();
                write_json_response(reader.get_mut(), 200, &info)
            }
            ("POST", "/api/continuum-share/v1/discover") => {
                let body = read_http_body(&mut reader, &request, 1024 * 1024)?;
                let device: DeviceInfo = match serde_json::from_slice(&body) {
                    Ok(device) => device,
                    Err(_) => {
                        return write_http_response(reader.get_mut(), 400, None, b"invalid JSON");
                    }
                };
                if device_id_for_public_key(&device.public_key).as_deref()
                    != Some(device.device_id.as_str())
                {
                    return write_http_response(
                        reader.get_mut(),
                        403,
                        None,
                        b"device identity mismatch",
                    );
                }
                if let Some(fp) = &client_fingerprint {
                    if !fp.eq_ignore_ascii_case(&device.tls_fingerprint) {
                        return write_http_response(
                            reader.get_mut(),
                            403,
                            None,
                            b"client certificate fingerprint mismatch",
                        );
                    }
                }
                let paired = self.store.is_known(&device.device_id);
                self.observe(ObservedDevice {
                    endpoint: SocketAddr::new(peer_addr.ip(), device.tcp_port),
                    info: device,
                    via: "tcp-subnet-probe".to_string(),
                    observed_at_unix: now_unix(),
                    paired,
                    localsend_compatible: true,
                });
                write_json_response(reader.get_mut(), 200, &self.info())
            }
            ("POST", "/api/localsend/v2/register") => {
                let body = read_http_body(&mut reader, &request, 1024 * 1024)?;
                let device: LocalSendDevice = match serde_json::from_slice(&body) {
                    Ok(device) => device,
                    Err(_) => {
                        return write_http_response(reader.get_mut(), 400, None, b"invalid JSON");
                    }
                };
                if let Some(fp) = &client_fingerprint {
                    if !fp.eq_ignore_ascii_case(&device.fingerprint) {
                        return write_http_response(
                            reader.get_mut(),
                            403,
                            None,
                            b"client certificate fingerprint mismatch",
                        );
                    }
                }
                let endpoint =
                    SocketAddr::new(peer_addr.ip(), device.port.unwrap_or(LOCALSEND_PORT));
                self.observe_localsend(device, endpoint, "localsend-register");
                self.diagnostics
                    .lock()
                    .unwrap()
                    .localsend_registers_received += 1;
                let info =
                    LocalSendDevice::ours(&self.identity, self.tcp_port(), None).info_variant();
                write_json_response(reader.get_mut(), 200, &info)
            }
            ("POST", "/api/localsend/v2/prepare-upload") => {
                self.localsend_prepare_upload(&mut reader, &request, peer_addr)
            }
            ("POST", "/api/localsend/v2/upload") => {
                self.localsend_upload(&mut reader, &request, peer_addr)
            }
            ("POST", "/api/localsend/v2/cancel") => {
                let mut session = self.localsend_session.lock().unwrap();
                if let Some(active) = session.as_ref() {
                    if active.peer_ip == peer_addr.ip() {
                        *session = None;
                    }
                }
                write_http_response(reader.get_mut(), 200, None, &[])
            }
            _ => write_http_response(reader.get_mut(), 404, None, b"not found"),
        }
    }

    fn localsend_prepare_upload(
        &self,
        reader: &mut BufReader<impl Read + Write>,
        request: &HttpRequest,
        peer_addr: SocketAddr,
    ) -> Result<()> {
        if !pin_allows(
            self.pin.lock().unwrap().as_deref(),
            request.query.get("pin").map(|s| s.as_str()),
        ) {
            return write_http_response(reader.get_mut(), 401, None, b"PIN required");
        }
        if !self.accept_localsend() {
            return write_http_response(
                reader.get_mut(),
                403,
                None,
                b"LocalSend compatibility receiving is disabled",
            );
        }
        if self.localsend_session.lock().unwrap().is_some() {
            return write_http_response(
                reader.get_mut(),
                409,
                None,
                b"another LocalSend session is active",
            );
        }
        let body = read_http_body(reader, request, 4 * 1024 * 1024)?;
        let prepare: PrepareUploadRequest = match serde_json::from_slice(&body) {
            Ok(prepare) => prepare,
            Err(_) => return write_http_response(reader.get_mut(), 400, None, b"invalid JSON"),
        };
        if prepare.files.is_empty() {
            return write_http_response(reader.get_mut(), 400, None, b"no files");
        }
        let endpoint = SocketAddr::new(peer_addr.ip(), prepare.info.port.unwrap_or(LOCALSEND_PORT));
        self.observe_localsend(prepare.info.clone(), endpoint, "localsend-prepare-upload");
        self.note_inbound(format!(
            "طلب LocalSend من {} ({} ملف)",
            prepare.info.alias,
            prepare.files.len()
        ));
        // Text-message-only form: preview carries the message.
        let preview_only = prepare
            .files
            .values()
            .all(|f| f.preview.is_some() && f.file_type.starts_with("text/"));
        if preview_only {
            for file in prepare.files.values() {
                if let Some(preview) = &file.preview {
                    let name = format!("localsend-message-{}.txt", random_hex(4));
                    fs::write(self.inbox().join(name), preview)?;
                }
            }
            return write_http_response(reader.get_mut(), 204, None, &[]);
        }
        let session_id = new_id();
        let mut response_files = BTreeMap::new();
        let mut pending = HashMap::new();
        for (id, dto) in prepare.files {
            let token = new_id();
            response_files.insert(id.clone(), token.clone());
            pending.insert(
                id,
                LocalSendPendingFile {
                    dto,
                    token,
                    done: false,
                    attempts: 0,
                },
            );
        }
        *self.localsend_session.lock().unwrap() = Some(LocalSendSession {
            id: session_id.clone(),
            peer_ip: peer_addr.ip(),
            files: pending,
        });
        write_json_response(
            reader.get_mut(),
            200,
            &PrepareUploadResponse {
                session_id,
                files: response_files,
            },
        )
    }

    fn localsend_upload(
        &self,
        reader: &mut BufReader<impl Read + Write>,
        request: &HttpRequest,
        peer_addr: SocketAddr,
    ) -> Result<()> {
        let Some(session_id) = request.query.get("sessionId").cloned() else {
            return write_http_response(reader.get_mut(), 400, None, b"missing sessionId");
        };
        let Some(file_id) = request.query.get("fileId").cloned() else {
            return write_http_response(reader.get_mut(), 400, None, b"missing fileId");
        };
        let Some(token) = request.query.get("token").cloned() else {
            return write_http_response(reader.get_mut(), 400, None, b"missing token");
        };
        let dto = {
            let mut guard = self.localsend_session.lock().unwrap();
            let Some(session) = guard.as_mut() else {
                return write_http_response(reader.get_mut(), 403, None, b"unknown session");
            };
            if session.id != session_id || session.peer_ip != peer_addr.ip() {
                return write_http_response(reader.get_mut(), 403, None, b"invalid session");
            }
            let Some(file) = session.files.get_mut(&file_id) else {
                return write_http_response(reader.get_mut(), 403, None, b"unknown file");
            };
            if file.done || !constant_time_eq(file.token.as_bytes(), token.as_bytes()) {
                return write_http_response(reader.get_mut(), 403, None, b"invalid token");
            }
            file.attempts += 1;
            file.dto.clone()
        };
        let expected_len = request.content_length.unwrap_or(dto.size);
        if expected_len != dto.size {
            return write_http_response(
                reader.get_mut(),
                400,
                None,
                b"content length does not match prepared size",
            );
        }
        let temp_path = self.inbox().join(format!(
            ".localsend-partial-{}-{}",
            sanitize_filename(&session_id),
            sanitize_filename(&file_id)
        ));
        {
            let mut out = File::create(&temp_path)?;
            let mut remaining = dto.size;
            if !request.body_prefix.is_empty() {
                let take = (request.body_prefix.len() as u64).min(remaining) as usize;
                out.write_all(&request.body_prefix[..take])?;
                remaining -= take as u64;
            }
            let mut buf = vec![0u8; 256 * 1024];
            while remaining > 0 {
                let want = (buf.len() as u64).min(remaining) as usize;
                let n = reader.read(&mut buf[..want])?;
                if n == 0 {
                    break;
                }
                out.write_all(&buf[..n])?;
                remaining -= n as u64;
            }
            out.sync_all()?;
            if remaining != 0 {
                let _ = fs::remove_file(&temp_path);
                return write_http_response(reader.get_mut(), 400, None, b"incomplete upload body");
            }
        }
        if let Some(expected_hash) = &dto.sha256 {
            let actual = hash_file(&temp_path)?;
            if !actual.eq_ignore_ascii_case(expected_hash) {
                let _ = fs::remove_file(&temp_path);
                return write_http_response(reader.get_mut(), 422, None, b"sha256 mismatch");
            }
        }
        let safe_name = sanitize_filename(&dto.file_name);
        let mut destination = self.inbox().join(&safe_name);
        if destination.exists() {
            destination = self
                .config
                .inbox
                .join(format!("{}-{safe_name}", random_hex(4)));
        }
        fs::rename(&temp_path, &destination)?;
        {
            let mut guard = self.localsend_session.lock().unwrap();
            if let Some(session) = guard.as_mut() {
                if let Some(file) = session.files.get_mut(&file_id) {
                    file.done = true;
                }
                if session.files.values().all(|f| f.done) {
                    *guard = None;
                }
            }
        }
        write_http_response(reader.get_mut(), 200, None, &[])
    }

    fn localsend_http_request(
        &self,
        endpoint: SocketAddr,
        use_https: bool,
        method: &str,
        path: &str,
        content_type: Option<&str>,
        body: &[u8],
    ) -> Result<HttpResponse> {
        let mut head = format!(
            "{method} {path} HTTP/1.1\r\nHost: {}\r\nContent-Length: {}\r\nConnection: close\r\n",
            endpoint,
            body.len()
        );
        if let Some(content_type) = content_type {
            head.push_str(&format!("Content-Type: {content_type}\r\n"));
        }
        head.push_str("\r\n");
        if use_https {
            let mut tls = connect_tls(
                &self.identity,
                endpoint,
                &[HTTP_ALPN],
                Duration::from_secs(10),
            )?;
            tls.stream.write_all(head.as_bytes())?;
            tls.stream.write_all(body)?;
            tls.stream.flush()?;
            let mut reader = BufReader::with_capacity(64 * 1024, tls.stream);
            read_http_response(&mut reader)
        } else {
            let mut tcp = TcpStream::connect_timeout(&endpoint, Duration::from_secs(10))?;
            tcp.set_nodelay(true)?;
            tcp.write_all(head.as_bytes())?;
            tcp.write_all(body)?;
            tcp.flush()?;
            let mut reader = BufReader::with_capacity(64 * 1024, tcp);
            read_http_response(&mut reader)
        }
    }

    pub fn localsend_register(
        &self,
        endpoint: SocketAddr,
        peer: &LocalSendDevice,
    ) -> Result<LocalSendDevice> {
        let use_https = peer.protocol.as_deref() != Some("http");
        let body = serde_json::to_vec(&LocalSendDevice::ours(
            &self.identity,
            self.tcp_port(),
            None,
        ))?;
        let response = self.localsend_http_request(
            endpoint,
            use_https,
            "POST",
            "/api/localsend/v2/register",
            Some("application/json"),
            &body,
        )?;
        if response.status != 200 {
            return Err(format!("LocalSend register returned {}", response.status).into());
        }
        let device: LocalSendDevice = serde_json::from_slice(&response.body)?;
        self.observe_localsend(device.clone(), endpoint, "localsend-register-response");
        Ok(device)
    }

    pub fn localsend_send_files(
        &self,
        endpoint: SocketAddr,
        paths: &[PathBuf],
        pin: Option<&str>,
        use_https: bool,
    ) -> Result<Vec<String>> {
        if paths.is_empty() {
            return Err("no files to send".into());
        }
        let mut files = BTreeMap::new();
        let mut by_id: HashMap<String, PathBuf> = HashMap::new();
        for path in paths {
            let id = new_id();
            let name = path
                .file_name()
                .map(|n| n.to_string_lossy().into_owned())
                .unwrap_or_else(|| "file.bin".to_string());
            files.insert(
                id.clone(),
                LocalSendFile {
                    id: id.clone(),
                    file_name: name.clone(),
                    size: fs::metadata(path)?.len(),
                    file_type: guess_mime(&name).to_string(),
                    sha256: Some(hash_file(path)?),
                    preview: None,
                    metadata: None,
                },
            );
            by_id.insert(id, path.clone());
        }
        let prepare = PrepareUploadRequest {
            info: LocalSendDevice::ours(&self.identity, self.tcp_port(), None),
            files,
        };
        let mut path = "/api/localsend/v2/prepare-upload".to_string();
        if let Some(pin) = pin {
            path.push_str(&format!("?pin={}", url_encode(pin)));
        }
        let response = self.localsend_http_request(
            endpoint,
            use_https,
            "POST",
            &path,
            Some("application/json"),
            &serde_json::to_vec(&prepare)?,
        )?;
        if response.status == 204 {
            return Ok(Vec::new());
        }
        if response.status != 200 {
            return Err(format!(
                "LocalSend prepare-upload returned {}: {}",
                response.status,
                String::from_utf8_lossy(&response.body)
            )
            .into());
        }
        let prepared: PrepareUploadResponse = serde_json::from_slice(&response.body)?;
        let mut sent = Vec::new();
        for (file_id, token) in prepared.files {
            let Some(file_path) = by_id.get(&file_id) else {
                continue;
            };
            let upload_path = format!(
                "/api/localsend/v2/upload?sessionId={}&fileId={}&token={}",
                url_encode(&prepared.session_id),
                url_encode(&file_id),
                url_encode(&token)
            );
            let response =
                self.localsend_upload_file(endpoint, use_https, &upload_path, file_path)?;
            if response.status != 200 {
                return Err(format!(
                    "LocalSend upload returned {}: {}",
                    response.status,
                    String::from_utf8_lossy(&response.body)
                )
                .into());
            }
            sent.push(file_path.to_string_lossy().into_owned());
        }
        if sent.is_empty() {
            return Err("LocalSend peer accepted no files".into());
        }
        Ok(sent)
    }

    fn localsend_upload_file(
        &self,
        endpoint: SocketAddr,
        use_https: bool,
        path: &str,
        file_path: &std::path::Path,
    ) -> Result<HttpResponse> {
        let size = fs::metadata(file_path)?.len();
        let head = format!(
            "POST {path} HTTP/1.1\r\nHost: {endpoint}\r\nContent-Length: {size}\r\nConnection: close\r\n\r\n"
        );
        let mut file = File::open(file_path)?;
        if use_https {
            let mut tls = connect_tls(
                &self.identity,
                endpoint,
                &[HTTP_ALPN],
                Duration::from_secs(10),
            )?;
            tls.stream.write_all(head.as_bytes())?;
            std::io::copy(&mut file, &mut tls.stream)?;
            tls.stream.flush()?;
            let mut reader = BufReader::with_capacity(64 * 1024, tls.stream);
            read_http_response(&mut reader)
        } else {
            let mut tcp = TcpStream::connect_timeout(&endpoint, Duration::from_secs(10))?;
            tcp.set_nodelay(true)?;
            tcp.write_all(head.as_bytes())?;
            std::io::copy(&mut file, &mut tcp)?;
            tcp.flush()?;
            let mut reader = BufReader::with_capacity(64 * 1024, tcp);
            read_http_response(&mut reader)
        }
    }

    pub fn localsend_send_text(
        &self,
        endpoint: SocketAddr,
        text: &str,
        pin: Option<&str>,
        use_https: bool,
    ) -> Result<()> {
        let id = new_id();
        let mut files = BTreeMap::new();
        files.insert(
            id.clone(),
            LocalSendFile {
                id,
                file_name: "message.txt".to_string(),
                size: text.len() as u64,
                file_type: "text/plain".to_string(),
                sha256: None,
                preview: Some(text.to_string()),
                metadata: None,
            },
        );
        let prepare = PrepareUploadRequest {
            info: LocalSendDevice::ours(&self.identity, self.tcp_port(), None),
            files,
        };
        let mut path = "/api/localsend/v2/prepare-upload".to_string();
        if let Some(pin) = pin {
            path.push_str(&format!("?pin={}", url_encode(pin)));
        }
        let response = self.localsend_http_request(
            endpoint,
            use_https,
            "POST",
            &path,
            Some("application/json"),
            &serde_json::to_vec(&prepare)?,
        )?;
        if response.status == 204 || response.status == 200 {
            Ok(())
        } else {
            Err(format!("LocalSend text prepare-upload returned {}", response.status).into())
        }
    }
}

/// قرار بوابة الـPIN: مفيش رمز مضبوط = مفتوح (الافتراضي)، ورمز مضبوط = لازم يطابق بالظبط.
fn pin_allows(required_hash: Option<&str>, provided: Option<&str>) -> bool {
    match required_hash {
        None => true,
        Some(expected) => provided
            .map(|value| pin_digest(value) == expected)
            .unwrap_or(false),
    }
}

/// بصمة الـPIN: بنخزّن البصمة مش الرمز نفسه.
fn pin_digest(pin: &str) -> String {
    use sha2::{Digest, Sha256};
    let mut hasher = Sha256::new();
    hasher.update(pin.trim().as_bytes());
    hasher
        .finalize()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

#[cfg(test)]
mod pin_tests {
    use super::pin_allows;

    #[test]
    fn default_is_open() {
        assert!(pin_allows(None, None));
        assert!(pin_allows(None, Some("1234")));
    }

    #[test]
    fn set_pin_requires_exact_match() {
        let stored = super::pin_digest("4821");
        assert!(!pin_allows(Some(&stored), None));
        assert!(!pin_allows(Some(&stored), Some("")));
        assert!(!pin_allows(Some(&stored), Some("1111")));
        assert!(pin_allows(Some(&stored), Some("4821")));
    }

    #[test]
    fn digest_is_stable_and_not_the_pin() {
        assert_eq!(super::pin_digest("4821"), super::pin_digest(" 4821 "));
        assert_ne!(super::pin_digest("4821"), "4821");
        assert_eq!(super::pin_digest("4821").len(), 64);
    }
}
