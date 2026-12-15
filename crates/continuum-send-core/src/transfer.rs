use crate::model::{PayloadDescriptor, PayloadKind};
use crate::util::{
    atomic_write, atomic_write_fast, hex_encode, now_unix, sanitize_filename,
    sanitize_relative_path, sha256_hex, Result,
};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::HashSet;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::sync::{Arc, RwLock};

pub const DEFAULT_CHUNK_SIZE: u32 = 4 * 1024 * 1024;
pub const DEFAULT_PARALLEL_STREAMS: usize = 4;

#[derive(Debug, Clone)]
pub enum PayloadSource {
    File(PathBuf),
    Bytes(Arc<Vec<u8>>),
}

impl PayloadSource {
    pub fn size(&self) -> Result<u64> {
        match self {
            Self::File(path) => Ok(fs::metadata(path)?.len()),
            Self::Bytes(bytes) => Ok(bytes.len() as u64),
        }
    }

    pub fn read_chunk(&self, offset: u64, length: usize) -> Result<Vec<u8>> {
        match self {
            Self::File(path) => {
                let mut file = File::open(path)?;
                file.seek(SeekFrom::Start(offset))?;
                let mut buf = vec![0u8; length];
                file.read_exact(&mut buf)?;
                Ok(buf)
            }
            Self::Bytes(bytes) => {
                let start = offset as usize;
                let end = start.saturating_add(length).min(bytes.len());
                if start > bytes.len() {
                    return Err("chunk offset beyond payload".into());
                }
                Ok(bytes[start..end].to_vec())
            }
        }
    }
}

pub enum PayloadReader {
    File(File),
    Bytes(Arc<Vec<u8>>),
}

impl PayloadReader {
    pub fn read_chunk(&mut self, offset: u64, length: usize) -> Result<Vec<u8>> {
        match self {
            Self::File(file) => {
                file.seek(SeekFrom::Start(offset))?;
                let mut buf = vec![0u8; length];
                file.read_exact(&mut buf)?;
                Ok(buf)
            }
            Self::Bytes(bytes) => {
                let start = offset as usize;
                let end = start.saturating_add(length).min(bytes.len());
                if start > bytes.len() {
                    return Err("chunk offset beyond payload".into());
                }
                Ok(bytes[start..end].to_vec())
            }
        }
    }
}

impl PayloadSource {
    pub fn reader(&self) -> Result<PayloadReader> {
        match self {
            Self::File(path) => Ok(PayloadReader::File(File::open(path)?)),
            Self::Bytes(bytes) => Ok(PayloadReader::Bytes(bytes.clone())),
        }
    }
}

#[derive(Debug, Clone)]
pub struct PreparedPayload {
    pub descriptor: PayloadDescriptor,
    pub chunk_size: u32,
    pub chunk_hashes: Vec<String>,
    pub source: PayloadSource,
}

impl PreparedPayload {
    pub fn from_file(
        path: &Path,
        kind: PayloadKind,
        mime_type: Option<String>,
        chunk_size: u32,
    ) -> Result<Self> {
        let name = path
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .unwrap_or_else(|| "file.bin".to_string());
        let mime = mime_type.unwrap_or_else(|| guess_mime(&name).to_string());
        Self::prepare(
            PayloadSource::File(path.to_path_buf()),
            kind,
            name,
            mime,
            serde_json::json!({}),
            chunk_size,
        )
    }

    /// Prepare a file under an explicit payload name + metadata. Folder
    /// transfer uses this so the receiver can rebuild the relative tree:
    /// name = relative path, metadata = {"folder": root, "relativePath": rel}.
    pub fn from_file_named(
        path: &Path,
        kind: PayloadKind,
        name: String,
        metadata: serde_json::Value,
        chunk_size: u32,
    ) -> Result<Self> {
        let mime = guess_mime(&name).to_string();
        Self::prepare(
            PayloadSource::File(path.to_path_buf()),
            kind,
            name,
            mime,
            metadata,
            chunk_size,
        )
    }

    pub fn from_bytes(
        bytes: Vec<u8>,
        kind: PayloadKind,
        name: String,
        mime_type: String,
        metadata: serde_json::Value,
        chunk_size: u32,
    ) -> Result<Self> {
        Self::prepare(
            PayloadSource::Bytes(Arc::new(bytes)),
            kind,
            name,
            mime_type,
            metadata,
            chunk_size,
        )
    }

    fn prepare(
        source: PayloadSource,
        kind: PayloadKind,
        name: String,
        mime_type: String,
        metadata: serde_json::Value,
        chunk_size: u32,
    ) -> Result<Self> {
        if chunk_size == 0 || chunk_size > 8 * 1024 * 1024 {
            return Err("chunk size must be between 1 byte and 8 MiB".into());
        }
        let size = source.size()?;
        let mut whole = Sha256::new();
        let mut chunk_hashes = Vec::new();
        let mut offset = 0u64;
        while offset < size {
            let len = ((size - offset).min(chunk_size as u64)) as usize;
            let data = source.read_chunk(offset, len)?;
            whole.update(&data);
            chunk_hashes.push(sha256_hex(&data));
            offset += len as u64;
        }
        if size == 0 {
            chunk_hashes.push(sha256_hex(&[]));
        }
        Ok(Self {
            descriptor: PayloadDescriptor {
                kind,
                name,
                mime_type,
                size,
                sha256: hex_encode(&whole.finalize()),
                metadata,
            },
            chunk_size,
            chunk_hashes,
            source,
        })
    }

    pub fn transfer_id(&self, sender_device_id: &str) -> String {
        sha256_hex(
            format!(
                "continuum-share-transfer-v2|{}|{}|{}|{}|{}|{}",
                sender_device_id,
                self.descriptor.kind.as_str(),
                self.descriptor.size,
                self.descriptor.sha256,
                self.descriptor.name,
                self.descriptor.metadata
            )
            .as_bytes(),
        )
    }
}

pub fn guess_mime(name: &str) -> &'static str {
    let lower = name.to_ascii_lowercase();
    if lower.ends_with(".png") {
        "image/png"
    } else if lower.ends_with(".jpg") || lower.ends_with(".jpeg") {
        "image/jpeg"
    } else if lower.ends_with(".gif") {
        "image/gif"
    } else if lower.ends_with(".webp") {
        "image/webp"
    } else if lower.ends_with(".txt") || lower.ends_with(".md") {
        "text/plain"
    } else if lower.ends_with(".pdf") {
        "application/pdf"
    } else if lower.ends_with(".zip") {
        "application/zip"
    } else if lower.ends_with(".mp4") {
        "video/mp4"
    } else if lower.ends_with(".mp3") {
        "audio/mpeg"
    } else {
        "application/octet-stream"
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReceiveSession {
    pub transfer_id: String,
    pub sender_device_id: String,
    pub payload: PayloadDescriptor,
    pub chunk_size: u32,
    pub chunk_hashes: Vec<String>,
    pub have_chunks: Vec<u32>,
    pub complete: bool,
    pub received_path: Option<String>,
    pub updated_at_unix: u64,
}

impl ReceiveSession {
    pub fn chunk_count(&self) -> usize {
        self.chunk_hashes.len()
    }

    pub fn is_complete_bitmap(&self) -> bool {
        self.have_chunks.len() >= self.chunk_count()
    }
}

/// بقايا النقل الأقدم من كده بتتحذف عند فتح النواة (٢٤ ساعة).
const STALE_AFTER_SECS: u64 = 24 * 60 * 60;

/// أقصى عدد مدخلات بنفحصها في كل مجلد وقت التنضيف.
const SWEEP_LIMIT: usize = 200;

pub struct TransferStore {
    root: PathBuf,
    inbox: RwLock<PathBuf>,
}

impl TransferStore {
    pub fn open(data_dir: &Path, inbox: &Path) -> Result<Self> {
        let root = data_dir.join("transfers");
        fs::create_dir_all(&root)?;
        fs::create_dir_all(inbox)?;
        let store = Self {
            root,
            inbox: RwLock::new(inbox.to_path_buf()),
        };
        // بقايا النقل الميت بتتنضّف مرة واحدة عند الفتح: جلسة اتقطعت في نصها
        // (الطرف التاني مشي، أو العملية اتقتلت) بتسيب `payload.part` على القرص
        // للأبد من غير الفحص ده.
        store.sweep_stale();
        Ok(store)
    }

    /// حذف بقايا النقل الميت. الحد: أقدم من [STALE_AFTER_SECS]، وبفحص
    /// [SWEEP_LIMIT] مدخل في كل مجلد — عشان الفتح يفضل سريع مهما تراكم.
    ///
    /// النقل الشغّال مش بيتأثر: `payload.part` بيتكتب فيه باستمرار فـmtime
    /// بتاعه جديد دايمًا.
    pub fn sweep_stale(&self) -> usize {
        let now = crate::util::now_unix();
        let mut removed = 0usize;
        let stale = |path: &Path| -> bool {
            fs::metadata(path)
                .and_then(|m| m.modified())
                .ok()
                .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                .map(|d| now.saturating_sub(d.as_secs()) > STALE_AFTER_SECS)
                .unwrap_or(false)
        };
        if let Ok(entries) = fs::read_dir(&self.root) {
            for entry in entries.flatten().take(SWEEP_LIMIT) {
                let dir = entry.path();
                if !dir.is_dir() {
                    continue;
                }
                if stale(&dir.join("payload.part")) && fs::remove_dir_all(&dir).is_ok() {
                    removed += 1;
                }
            }
        }
        // ملفات LocalSend المؤقتة بتتكتب في مجلد الاستلام نفسه.
        let inbox = self.inbox();
        if let Ok(entries) = fs::read_dir(&inbox) {
            for entry in entries.flatten().take(SWEEP_LIMIT) {
                let name = entry.file_name().to_string_lossy().into_owned();
                if !name.starts_with(".localsend-partial-") {
                    continue;
                }
                if stale(&entry.path()) && fs::remove_file(entry.path()).is_ok() {
                    removed += 1;
                }
            }
        }
        removed
    }

    pub fn inbox(&self) -> PathBuf {
        self.inbox.read().unwrap().clone()
    }

    /// Move where completed transfers land, effective immediately for
    /// transfers finalized after the change.
    pub fn set_inbox(&self, inbox: &Path) -> Result<()> {
        fs::create_dir_all(inbox)?;
        *self.inbox.write().unwrap() = inbox.to_path_buf();
        Ok(())
    }

    fn session_dir(&self, transfer_id: &str) -> PathBuf {
        self.root.join(transfer_id)
    }

    fn manifest_path(&self, transfer_id: &str) -> PathBuf {
        self.session_dir(transfer_id).join("manifest.json")
    }

    fn partial_path(&self, transfer_id: &str) -> PathBuf {
        self.session_dir(transfer_id).join("payload.part")
    }

    pub fn load(&self, transfer_id: &str) -> Result<Option<ReceiveSession>> {
        let path = self.manifest_path(transfer_id);
        if !path.exists() {
            return Ok(None);
        }
        Ok(Some(serde_json::from_slice(&fs::read(path)?)?))
    }

    pub fn begin_or_resume(
        &self,
        transfer_id: String,
        sender_device_id: String,
        payload: PayloadDescriptor,
        chunk_size: u32,
        chunk_hashes: Vec<String>,
    ) -> Result<ReceiveSession> {
        if let Some(existing) = self.load(&transfer_id)? {
            if existing.sender_device_id != sender_device_id
                || existing.payload.sha256 != payload.sha256
                || existing.payload.size != payload.size
                || existing.chunk_size != chunk_size
                || existing.chunk_hashes != chunk_hashes
            {
                return Err("transfer id already exists with different manifest".into());
            }
            return Ok(existing);
        }
        fs::create_dir_all(self.session_dir(&transfer_id))?;
        let partial = self.partial_path(&transfer_id);
        let file = OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(false)
            .open(&partial)?;
        file.set_len(payload.size)?;
        let session = ReceiveSession {
            transfer_id,
            sender_device_id,
            payload,
            chunk_size,
            chunk_hashes,
            have_chunks: Vec::new(),
            complete: false,
            received_path: None,
            updated_at_unix: now_unix(),
        };
        self.save(&session)?;
        Ok(session)
    }

    pub fn save_fast(&self, session: &ReceiveSession) -> Result<()> {
        fs::create_dir_all(self.session_dir(&session.transfer_id))?;
        atomic_write_fast(
            &self.manifest_path(&session.transfer_id),
            &serde_json::to_vec_pretty(session)?,
        )?;
        Ok(())
    }

    pub fn save(&self, session: &ReceiveSession) -> Result<()> {
        fs::create_dir_all(self.session_dir(&session.transfer_id))?;
        atomic_write(
            &self.manifest_path(&session.transfer_id),
            &serde_json::to_vec_pretty(session)?,
        )?;
        Ok(())
    }

    pub fn write_chunk(
        &self,
        session: &mut ReceiveSession,
        index: u32,
        offset: u64,
        data: &[u8],
        expected_hash: &str,
    ) -> Result<bool> {
        let idx = index as usize;
        let Some(manifest_hash) = session.chunk_hashes.get(idx) else {
            return Err("chunk index out of range".into());
        };
        if manifest_hash != expected_hash || sha256_hex(data) != expected_hash {
            return Err("chunk hash mismatch".into());
        }
        let expected_offset = idx as u64 * session.chunk_size as u64;
        if offset != expected_offset {
            return Err("chunk offset mismatch".into());
        }
        let expected_len = if session.payload.size == 0 {
            0
        } else {
            ((session.payload.size - offset).min(session.chunk_size as u64)) as usize
        };
        if data.len() != expected_len {
            return Err("chunk length mismatch".into());
        }
        if !session.have_chunks.contains(&index) {
            let mut file = OpenOptions::new()
                .write(true)
                .open(self.partial_path(&session.transfer_id))?;
            file.seek(SeekFrom::Start(offset))?;
            file.write_all(data)?;
            session.have_chunks.push(index);
            session.have_chunks.sort_unstable();
            session.updated_at_unix = now_unix();
            // Persist in batches: process-kill resume only needs the
            // manifest, and unrecorded chunks are simply resent. Syncing
            // data + manifest on every chunk was the dominant loopback cost.
            if session.have_chunks.len() % 16 == 0 || session.is_complete_bitmap() {
                file.sync_data()?;
                self.save(session)?;
            } else {
                self.save_fast(session)?;
            }
        }
        if session.is_complete_bitmap() && !session.complete {
            self.finalize(session)?;
        }
        Ok(session.complete)
    }

    pub fn finalize(&self, session: &mut ReceiveSession) -> Result<()> {
        if session.complete {
            return Ok(());
        }
        if !session.is_complete_bitmap() {
            return Err("cannot finalize incomplete transfer".into());
        }
        let partial = self.partial_path(&session.transfer_id);
        let actual = hash_file(&partial)?;
        if actual != session.payload.sha256 {
            return Err(format!(
                "whole-file hash mismatch: expected {}, got {}",
                session.payload.sha256, actual
            )
            .into());
        }
        // Folder payloads rebuild their relative tree under inbox/<folder>/.
        // Every path component is re-sanitized on the receiving side; a
        // traversal attempt degrades to a plain sanitized filename.
        let folder_root = session
            .payload
            .metadata
            .get("folder")
            .and_then(|v| v.as_str())
            .map(sanitize_filename);
        let relative = session
            .payload
            .metadata
            .get("relativePath")
            .and_then(|v| v.as_str())
            .and_then(sanitize_relative_path);
        let is_directory = session
            .payload
            .metadata
            .get("directory")
            .and_then(|v| v.as_bool())
            .unwrap_or(false);
        let mut destination = match (&folder_root, &relative) {
            (Some(root), Some(rel)) => {
                let mut dest = self.inbox().join(root);
                for part in rel.split('/') {
                    dest.push(part);
                }
                dest
            }
            _ => self.inbox().join(sanitize_filename(&session.payload.name)),
        };
        if is_directory {
            fs::create_dir_all(&destination)?;
            let _ = fs::remove_file(&partial);
            session.complete = true;
            session.received_path = Some(destination.to_string_lossy().into_owned());
            session.updated_at_unix = now_unix();
            self.save(session)?;
            return Ok(());
        }
        if let Some(parent) = destination.parent() {
            fs::create_dir_all(parent)?;
        }
        if destination.exists() {
            if hash_file(&destination).ok().as_deref() == Some(session.payload.sha256.as_str()) {
                let _ = fs::remove_file(&partial);
                session.complete = true;
                session.received_path = Some(destination.to_string_lossy().into_owned());
                session.updated_at_unix = now_unix();
                self.save(session)?;
                return Ok(());
            }
            let short = &session.transfer_id[..8.min(session.transfer_id.len())];
            let file_name = destination
                .file_name()
                .map(|n| n.to_string_lossy().into_owned())
                .unwrap_or_else(|| "received.bin".to_string());
            destination.set_file_name(format!("{short}-{file_name}"));
        }
        fs::rename(&partial, &destination)?;
        session.complete = true;
        session.received_path = Some(destination.to_string_lossy().into_owned());
        session.updated_at_unix = now_unix();
        self.save(session)?;
        Ok(())
    }
}

pub fn hash_file(path: &Path) -> Result<String> {
    let mut file = File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; 1024 * 1024];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hex_encode(&hasher.finalize()))
}

pub fn missing_chunks(total: usize, have: &[u32]) -> Vec<u32> {
    let have: HashSet<u32> = have.iter().copied().collect();
    (0..total as u32).filter(|i| !have.contains(i)).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn resume_bitmap_and_finalize() {
        let dir = tempfile::tempdir().unwrap();
        let inbox = dir.path().join("inbox");
        let store = TransferStore::open(dir.path(), &inbox).unwrap();
        let data = vec![7u8; 2500];
        let prepared = PreparedPayload::from_bytes(
            data.clone(),
            PayloadKind::File,
            "x.bin".into(),
            "application/octet-stream".into(),
            serde_json::json!({}),
            1024,
        )
        .unwrap();
        let mut session = store
            .begin_or_resume(
                "abc".into(),
                "sender".into(),
                prepared.descriptor.clone(),
                prepared.chunk_size,
                prepared.chunk_hashes.clone(),
            )
            .unwrap();
        for index in [2u32, 0] {
            let offset = index as u64 * 1024;
            let len = ((2500 - offset).min(1024)) as usize;
            let chunk = prepared.source.read_chunk(offset, len).unwrap();
            store
                .write_chunk(
                    &mut session,
                    index,
                    offset,
                    &chunk,
                    &prepared.chunk_hashes[index as usize],
                )
                .unwrap();
        }
        let mut resumed = store.load("abc").unwrap().unwrap();
        assert_eq!(resumed.have_chunks, vec![0, 2]);
        let chunk = prepared.source.read_chunk(1024, 1024).unwrap();
        let complete = store
            .write_chunk(&mut resumed, 1, 1024, &chunk, &prepared.chunk_hashes[1])
            .unwrap();
        assert!(complete);
        assert_eq!(fs::read(inbox.join("x.bin")).unwrap(), data);
    }

    #[test]
    fn folder_payload_rebuilds_tree_and_blocks_traversal() {
        let dir = tempfile::tempdir().unwrap();
        let inbox = dir.path().join("inbox");
        let store = TransferStore::open(dir.path(), &inbox).unwrap();
        let run = |id: &str, rel: &str, data: &[u8]| {
            let prepared = PreparedPayload::from_bytes(
                data.to_vec(),
                PayloadKind::Folder,
                rel.to_string(),
                "application/octet-stream".into(),
                serde_json::json!({"folder": "proj", "relativePath": rel}),
                1024,
            )
            .unwrap();
            let mut session = store
                .begin_or_resume(
                    id.into(),
                    "sender".into(),
                    prepared.descriptor.clone(),
                    prepared.chunk_size,
                    prepared.chunk_hashes.clone(),
                )
                .unwrap();
            let chunk = prepared.source.read_chunk(0, data.len()).unwrap();
            store
                .write_chunk(&mut session, 0, 0, &chunk, &prepared.chunk_hashes[0])
                .unwrap();
            session.received_path.unwrap()
        };
        let nested = run("f1", "src/deep/a.txt", b"hello");
        assert!(nested.ends_with("inbox/proj/src/deep/a.txt"), "{nested}");
        assert_eq!(
            fs::read(inbox.join("proj/src/deep/a.txt")).unwrap(),
            b"hello"
        );
        // Traversal in relativePath must not escape the inbox.
        let evil = run("f2", "../../evil.txt", b"x");
        assert!(!evil.contains(".."), "{evil}");
        assert!(!dir.path().join("evil.txt").exists());
    }
}
