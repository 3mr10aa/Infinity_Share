//! Coarse-grained UniFFI facade over the core for Android (Kotlin/Compose).
//! All payloads cross as JSON strings / file paths — never file bytes
//! (clipboard images cross as a temp-file path the app staged).

use continuum_send_core::{Node, NodeConfig, PayloadKind, SendOptions};
use std::path::PathBuf;
use std::sync::Arc;

uniffi::setup_scaffolding!();

/// Folder-send progress, called from the sending thread.
#[uniffi::export(callback_interface)]
pub trait ProgressListener: Send + Sync {
    fn on_progress(&self, json: String);
}

#[derive(uniffi::Object)]
pub struct NodeHandle {
    node: Arc<Node>,
}

#[uniffi::export]
impl NodeHandle {
    #[uniffi::constructor]
    pub fn new(
        data_dir: String,
        alias: String,
        inbox_dir: String,
        accept_localsend: bool,
        port: Option<u16>,
    ) -> Result<Arc<Self>, FfiError> {
        let mut config = NodeConfig::new(PathBuf::from(data_dir), alias);
        if !inbox_dir.trim().is_empty() {
            config.inbox = PathBuf::from(inbox_dir);
        }
        config.accept_localsend = accept_localsend;
        // المستخدم ماختارش منفذ = المنفذ افتراضي: لو كان مشغول (نسخة تانية شغالة)
        // بناخد اللي بعده بدل ما التطبيق يموت على `os error 98`. منفذ المستخدم
        // المختار بيفضل يفشل بصوت عالي، لأن عليه مبني مسار الرجوع في الإعدادات.
        config.allow_port_fallback = port.is_none();
        // منفذ المستخدم (اختياري): لو مش مضبوط بنسيب الافتراضي زي ما هو
        if let Some(p) = port {
            config.tcp_port = p;
            // الفحص لازم يجرّب منفذنا **والافتراضي** كمان: الطرف التاني ممكن يكون على
            // الافتراضي وإحنا على منفذ مخصص، وساعتها فحص TCP عمره ما هيلمسه.
            let mut ports = vec![p];
            if p != continuum_send_core::model::DEFAULT_TCP_PORT {
                ports.push(continuum_send_core::model::DEFAULT_TCP_PORT);
            }
            config.discovery_tcp_ports = ports;
        }
        let node = Node::open(config).map_err(FfiError::from_box)?;
        node.start().map_err(FfiError::from_box)?;
        Ok(Arc::new(Self { node }))
    }

    pub fn identity_json(&self) -> String {
        serde_json::to_string(&self.node.info()).unwrap_or_default()
    }

    pub fn alias(&self) -> String {
        self.node.alias()
    }

    pub fn set_alias(&self, alias: String) -> Result<(), FfiError> {
        self.node.set_alias(&alias).map_err(FfiError::from_box)
    }

    /// إيقاف النواة: بيوقف الاستقبال والاستكشاف والنقل الجاري.
    pub fn shutdown(&self) {
        self.node.shutdown();
    }

    pub fn set_hidden(&self, hidden: bool) {
        self.node.set_hidden(hidden);
    }

    pub fn hidden(&self) -> bool {
        self.node.hidden()
    }

    /// رمز PIN لاستلام LocalSend: None/فاضي = مقفول. النواة بتخزنه كبصمة.
    pub fn set_pin(&self, pin: Option<String>) {
        self.node.set_pin(pin);
    }

    /// تعيين البصمة مباشرة (التطبيق بيحفظ البصمة مش الرمز).
    pub fn set_pin_digest(&self, digest: Option<String>) {
        self.node.set_pin_digest(digest);
    }

    pub fn pin_digest(&self) -> Option<String> {
        self.node.pin_digest_value()
    }

    pub fn inbox_path(&self) -> String {
        self.node.inbox().to_string_lossy().into_owned()
    }

    pub fn set_inbox(&self, path: String) -> Result<(), FfiError> {
        self.node
            .set_inbox(PathBuf::from(path).as_path())
            .map_err(FfiError::from_box)
    }

    pub fn accept_localsend(&self) -> bool {
        self.node.accept_localsend()
    }

    pub fn set_accept_localsend(&self, accept: bool) {
        self.node.set_accept_localsend(accept);
    }

    pub fn devices_json(&self) -> String {
        serde_json::to_string(&self.node.devices()).unwrap_or_default()
    }

    pub fn refresh_json(&self, wait_ms: u64) -> String {
        let report = match self.node.refresh(std::time::Duration::from_millis(wait_ms)) {
            Ok(report) => report,
            Err(error) => return serde_json::json!({ "error": error.to_string() }).to_string(),
        };
        serde_json::json!({
            "devices": self.node.devices(),
            "diagnostics": report.diagnostics,
            "observed": report.devices.len(),
        })
        .to_string()
    }

    pub fn diagnostics_json(&self) -> String {
        serde_json::to_string(&self.node.diagnostics()).unwrap_or_default()
    }

    pub fn pair(&self, peer: String, code: String) -> Result<String, FfiError> {
        let addr = peer
            .parse()
            .map_err(|e| FfiError::Message(format!("invalid peer address: {e}")))?;
        let outcome = self
            .node
            .pair_with_sas(addr, &code)
            .map_err(FfiError::from_box)?;
        Ok(serde_json::json!({
            "paired": true,
            "sasCode": outcome.sas_code,
            "device": outcome.known.info,
        })
        .to_string())
    }

    pub fn set_pair_code(&self, code: Option<String>) {
        self.node
            .set_pair_code(code.filter(|c| !c.trim().is_empty()));
    }

    pub fn pairing_sas_json(&self) -> String {
        serde_json::to_string(&self.node.last_pairing_sas()).unwrap_or_default()
    }

    pub fn send_file(&self, peer: String, path: String, kind: String) -> Result<String, FfiError> {
        let kind = if kind == "image" {
            PayloadKind::Image
        } else {
            PayloadKind::File
        };
        let receipt = self
            .node
            .send_file(
                &peer,
                PathBuf::from(path).as_path(),
                kind,
                SendOptions::default(),
            )
            .map_err(FfiError::from_box)?;
        Ok(serde_json::to_string(&receipt).unwrap_or_default())
    }

    pub fn send_folder(&self, peer: String, path: String) -> Result<String, FfiError> {
        let receipt = self
            .node
            .send_folder(&peer, PathBuf::from(path).as_path(), SendOptions::default())
            .map_err(FfiError::from_box)?;
        Ok(serde_json::to_string(&receipt).unwrap_or_default())
    }

    /// إرسال مجلد أو ملف واحد، وبيبلّغ تقدّم بالبايت عن طريق `listener`.
    /// (ملف واحد بيمشي من نفس المدخل عشان الواجهة تفضل واجهة واحدة.)
    pub fn send_folder_progress(
        &self,
        peer: String,
        path: String,
        listener: Box<dyn ProgressListener>,
    ) -> Result<String, FfiError> {
        let source = PathBuf::from(path);
        if source.is_file() {
            let name = source
                .file_name()
                .map(|n| n.to_string_lossy().into_owned())
                .unwrap_or_default();
            let receipt = self
                .node
                .send_file_with_progress(
                    &peer,
                    source.as_path(),
                    PayloadKind::File,
                    SendOptions::default(),
                    &mut |sent, total| {
                        listener.on_progress(
                            serde_json::json!({
                                "relativePath": name.clone(),
                                "fileIndex": 1,
                                "totalFiles": 1,
                                "sentBytes": sent,
                                "totalBytes": total,
                            })
                            .to_string(),
                        );
                    },
                )
                .map_err(FfiError::from_box)?;
            return Ok(serde_json::to_string(&receipt).unwrap_or_default());
        }
        let receipt = self
            .node
            .send_folder_with_progress(
                &peer,
                source.as_path(),
                SendOptions::default(),
                &mut |progress| {
                    let json = serde_json::json!({
                        "relativePath": progress.relative_path,
                        "fileIndex": progress.file_index,
                        "totalFiles": progress.total_files,
                        "sentBytes": progress.sent_bytes,
                        "totalBytes": progress.total_bytes,
                    })
                    .to_string();
                    listener.on_progress(json);
                },
            )
            .map_err(FfiError::from_box)?;
        Ok(serde_json::to_string(&receipt).unwrap_or_default())
    }

    pub fn send_text(&self, peer: String, text: String) -> Result<String, FfiError> {
        let receipt = self
            .node
            .send_text(&peer, &text, SendOptions::default())
            .map_err(FfiError::from_box)?;
        Ok(serde_json::to_string(&receipt).unwrap_or_default())
    }

    pub fn send_clipboard(&self, peer: String, text: String) -> Result<String, FfiError> {
        let receipt = self
            .node
            .send_clipboard(
                &peer,
                text.into_bytes(),
                "text/plain; charset=utf-8",
                SendOptions::default(),
            )
            .map_err(FfiError::from_box)?;
        Ok(serde_json::to_string(&receipt).unwrap_or_default())
    }

    /// Clipboard image staged by the app into a temp file.
    pub fn send_clipboard_file(
        &self,
        peer: String,
        path: String,
        mime: String,
    ) -> Result<String, FfiError> {
        let bytes = std::fs::read(&path)
            .map_err(|e| FfiError::Message(format!("read clipboard image: {e}")))?;
        let receipt = self
            .node
            .send_clipboard(&peer, bytes, &mime, SendOptions::default())
            .map_err(FfiError::from_box)?;
        Ok(serde_json::to_string(&receipt).unwrap_or_default())
    }

    pub fn add_peer(&self, ip: String, port: Option<u16>) -> Result<String, FfiError> {
        let ip = ip
            .parse()
            .map_err(|e| FfiError::Message(format!("invalid IP: {e}")))?;
        let observed = self
            .node
            .add_peer_by_ip(ip, port)
            .map_err(FfiError::from_box)?;
        Ok(serde_json::to_string(&observed).unwrap_or_default())
    }

    pub fn webdrop_start(&self, ttl_secs: u64) -> Result<String, FfiError> {
        let info = self
            .node
            .webdrop_start(
                Vec::new(),
                std::time::Duration::from_secs(ttl_secs.max(60)),
                0,
            )
            .map_err(FfiError::from_box)?;
        Ok(serde_json::to_string(&info).unwrap_or_default())
    }

    pub fn webdrop_stop(&self) {
        self.node.webdrop_stop();
    }

    pub fn webdrop_status_json(&self) -> String {
        serde_json::to_string(&self.node.webdrop_status()).unwrap_or_default()
    }

    /// Render a QR for any text as SVG, using the same renderer the portal already
    /// uses. Exposed so the app can show the handshake payload without a second
    /// encoder in Kotlin. Empty string means the renderer refused the input.
    pub fn qr_svg(&self, text: String) -> String {
        continuum_send_core::qr_svg(&text)
    }

    pub fn localsend_send_file(&self, endpoint: String, path: String) -> Result<String, FfiError> {
        let addr = endpoint
            .parse()
            .map_err(|e| FfiError::Message(format!("invalid endpoint: {e}")))?;
        let sent = self
            .node
            .localsend_send_files(addr, &[PathBuf::from(path)], None, true)
            .map_err(FfiError::from_box)?;
        Ok(serde_json::json!({ "sent": sent }).to_string())
    }

    pub fn localsend_send_text(&self, endpoint: String, text: String) -> Result<String, FfiError> {
        let addr = endpoint
            .parse()
            .map_err(|e| FfiError::Message(format!("invalid endpoint: {e}")))?;
        self.node
            .localsend_send_text(addr, &text, None, true)
            .map_err(FfiError::from_box)?;
        Ok(serde_json::json!({ "sent": true }).to_string())
    }
}

#[derive(Debug, uniffi::Error)]
pub enum FfiError {
    Message(String),
}

impl std::fmt::Display for FfiError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Message(message) => write!(f, "{message}"),
        }
    }
}

impl std::error::Error for FfiError {}

impl FfiError {
    fn from_box(error: continuum_send_core::BoxError) -> Self {
        Self::Message(error.to_string())
    }
}
