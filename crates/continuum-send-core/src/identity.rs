use crate::model::{DeviceInfo, PROTOCOL_VERSION};
use crate::util::{b64_decode, b64_encode, hex_encode, random_bytes, sha256_hex, Result};
use ring::signature::{Ed25519KeyPair, KeyPair, UnparsedPublicKey, ED25519};
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Arc, RwLock};

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct StoredIdentity {
    alias: String,
    ed25519_seed_b64: String,
    tls_cert_der_b64: String,
    tls_key_pkcs8_der_b64: String,
}

#[derive(Clone)]
pub struct Identity {
    alias: Arc<RwLock<String>>,
    seed: [u8; 32],
    public_key: Vec<u8>,
    device_id: String,
    tls_cert_der: Vec<u8>,
    tls_key_pkcs8_der: Vec<u8>,
    tls_fingerprint: String,
}

impl Identity {
    pub fn load_or_create(data_dir: &Path, alias: &str) -> Result<Self> {
        fs::create_dir_all(data_dir)?;
        let path = data_dir.join("identity.json");
        if path.exists() {
            let stored: StoredIdentity = serde_json::from_slice(&fs::read(&path)?)?;
            let seed_vec = b64_decode(&stored.ed25519_seed_b64)?;
            let seed: [u8; 32] = seed_vec
                .try_into()
                .map_err(|_| "identity seed must be 32 bytes")?;
            return Self::from_parts(
                stored.alias,
                seed,
                b64_decode(&stored.tls_cert_der_b64)?,
                b64_decode(&stored.tls_key_pkcs8_der_b64)?,
            );
        }

        let seed = random_bytes::<32>();
        let (cert_der, key_der) = generate_tls_identity()?;
        let identity = Self::from_parts(alias.to_string(), seed, cert_der, key_der)?;
        identity.save(&path)?;
        Ok(identity)
    }

    fn from_parts(
        alias: String,
        seed: [u8; 32],
        tls_cert_der: Vec<u8>,
        tls_key_pkcs8_der: Vec<u8>,
    ) -> Result<Self> {
        let key_pair =
            Ed25519KeyPair::from_seed_unchecked(&seed).map_err(|_| "invalid Ed25519 seed")?;
        let public_key = key_pair.public_key().as_ref().to_vec();
        let device_id = sha256_hex(&public_key);
        let tls_fingerprint = sha256_hex(&tls_cert_der);
        Ok(Self {
            alias: Arc::new(RwLock::new(alias)),
            seed,
            public_key,
            device_id,
            tls_cert_der,
            tls_key_pkcs8_der,
            tls_fingerprint,
        })
    }

    fn save(&self, path: &PathBuf) -> Result<()> {
        let stored = StoredIdentity {
            alias: self.alias(),
            ed25519_seed_b64: b64_encode(&self.seed),
            tls_cert_der_b64: b64_encode(&self.tls_cert_der),
            tls_key_pkcs8_der_b64: b64_encode(&self.tls_key_pkcs8_der),
        };
        crate::util::atomic_write(path, &serde_json::to_vec_pretty(&stored)?)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            fs::set_permissions(path, fs::Permissions::from_mode(0o600))?;
        }
        Ok(())
    }

    pub fn alias(&self) -> String {
        self.alias.read().unwrap().clone()
    }

    /// Rename this device at runtime and persist it in identity.json.
    /// The device id / keys do not change, so existing pairings survive.
    pub fn set_alias(&self, data_dir: &Path, alias: &str) -> Result<()> {
        let alias = alias.trim();
        if alias.is_empty() || alias.chars().count() > 64 {
            return Err("device name must be 1-64 characters".into());
        }
        *self.alias.write().unwrap() = alias.to_string();
        self.save(&data_dir.join("identity.json"))
    }

    pub fn device_id(&self) -> &str {
        &self.device_id
    }

    pub fn public_key_b64(&self) -> String {
        b64_encode(&self.public_key)
    }

    pub fn tls_fingerprint(&self) -> &str {
        &self.tls_fingerprint
    }

    pub fn tls_cert_der(&self) -> &[u8] {
        &self.tls_cert_der
    }

    pub fn tls_key_pkcs8_der(&self) -> &[u8] {
        &self.tls_key_pkcs8_der
    }

    pub fn info(&self, tcp_port: u16) -> DeviceInfo {
        DeviceInfo {
            device_id: self.device_id.clone(),
            alias: self.alias(),
            public_key: self.public_key_b64(),
            tls_fingerprint: self.tls_fingerprint.clone(),
            device_model: None,
            device_type: "desktop".to_string(),
            protocol_version: PROTOCOL_VERSION,
            tcp_port,
            capabilities: vec![
                "pairing-v1".into(),
                "presence-v1".into(),
                "chunked-resume-v1".into(),
                "parallel-streams-v1".into(),
                "localsend-v2".into(),
                "slots-v1".into(),
                "folder-v1".into(),
                "webdrop-v1".into(),
                "sas-v1".into(),
            ],
        }
    }

    pub fn sign(&self, message: &[u8]) -> Result<String> {
        let key_pair =
            Ed25519KeyPair::from_seed_unchecked(&self.seed).map_err(|_| "invalid Ed25519 seed")?;
        Ok(b64_encode(key_pair.sign(message).as_ref()))
    }
}

pub fn verify_signature(public_key_b64: &str, message: &[u8], signature_b64: &str) -> bool {
    let Ok(public_key) = b64_decode(public_key_b64) else {
        return false;
    };
    let Ok(signature) = b64_decode(signature_b64) else {
        return false;
    };
    UnparsedPublicKey::new(&ED25519, public_key)
        .verify(message, &signature)
        .is_ok()
}

pub fn device_id_for_public_key(public_key_b64: &str) -> Option<String> {
    b64_decode(public_key_b64).ok().map(|k| sha256_hex(&k))
}

fn generate_tls_identity() -> Result<(Vec<u8>, Vec<u8>)> {
    let mut params = rcgen::CertificateParams::new(vec![
        "localhost".to_string(),
        "continuum-send.local".to_string(),
    ])?;
    params
        .subject_alt_names
        .push(rcgen::SanType::IpAddress(std::net::IpAddr::V4(
            std::net::Ipv4Addr::LOCALHOST,
        )));
    params
        .distinguished_name
        .push(rcgen::DnType::CommonName, "CONTINUUM Send device");
    let key_pair = rcgen::KeyPair::generate()?;
    let cert = params.self_signed(&key_pair)?;
    Ok((cert.der().to_vec(), key_pair.serialize_der()))
}

pub fn fingerprint_upper_hex(cert_der: &[u8]) -> String {
    hex_encode(&sha2::Sha256::digest(cert_der)).to_uppercase()
}

use sha2::Digest as _;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn identity_persists_and_signs() {
        let dir = tempfile::tempdir().unwrap();
        let a = Identity::load_or_create(dir.path(), "A").unwrap();
        let b = Identity::load_or_create(dir.path(), "ignored").unwrap();
        assert_eq!(a.device_id(), b.device_id());
        assert_eq!(a.tls_fingerprint(), b.tls_fingerprint());
        let sig = a.sign(b"hello").unwrap();
        assert!(verify_signature(&a.public_key_b64(), b"hello", &sig));
        assert!(!verify_signature(&a.public_key_b64(), b"bye", &sig));
    }
}
