use crate::model::{DeviceInfo, PayloadDescriptor};
use crate::util::Result;
use serde::{Deserialize, Serialize};
use std::io::{self, Read, Write};

pub const MAX_CONTROL_FRAME: usize = 4 * 1024 * 1024;
pub const MAX_CHUNK_FRAME: usize = 16 * 1024 * 1024;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "camelCase")]
pub enum ControlMessage {
    PairHello {
        device: DeviceInfo,
        client_nonce: String,
    },
    PairChallenge {
        device: DeviceInfo,
        server_nonce: String,
        server_code_proof: String,
    },
    PairProof {
        client_code_proof: String,
        signature: String,
    },
    PairAccepted {
        signature: String,
    },
    AuthHello {
        device: DeviceInfo,
    },
    AuthChallenge {
        server_nonce: String,
    },
    AuthProof {
        signature: String,
    },
    AuthAccepted {
        device: DeviceInfo,
    },
    ChunkHello {
        device_id: String,
        transfer_id: String,
        session_token: String,
    },
    TransferQuery {
        transfer_id: String,
    },
    TransferOffer {
        transfer_id: String,
        payload: PayloadDescriptor,
        chunk_size: u32,
        chunk_hashes: Vec<String>,
    },
    TransferStatus {
        transfer_id: String,
        have_chunks: Vec<u32>,
        complete: bool,
        session_token: Option<String>,
        received_path: Option<String>,
    },
    TransferComplete {
        transfer_id: String,
        received_path: String,
        sha256: String,
    },
    Error {
        code: String,
        message: String,
    },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChunkHeader {
    pub transfer_id: String,
    pub session_token: String,
    pub index: u32,
    pub offset: u64,
    pub length: u32,
    pub sha256: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChunkAck {
    pub index: u32,
    pub accepted: bool,
    pub complete: bool,
    pub message: Option<String>,
}

fn write_frame<W: Write>(writer: &mut W, kind: u8, payload: &[u8]) -> io::Result<()> {
    let len = u32::try_from(payload.len() + 1)
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "frame too large"))?;
    writer.write_all(&len.to_be_bytes())?;
    writer.write_all(&[kind])?;
    writer.write_all(payload)?;
    writer.flush()
}

fn read_frame<R: Read>(reader: &mut R, max_len: usize) -> Result<(u8, Vec<u8>)> {
    let mut len_buf = [0u8; 4];
    reader.read_exact(&mut len_buf)?;
    let len = u32::from_be_bytes(len_buf) as usize;
    if len == 0 || len > max_len {
        return Err(format!("invalid frame length {len}").into());
    }
    let mut payload = vec![0u8; len];
    reader.read_exact(&mut payload)?;
    let kind = payload[0];
    Ok((kind, payload.split_off(1)))
}

pub fn write_control<W: Write>(writer: &mut W, message: &ControlMessage) -> Result<()> {
    write_frame(writer, b'C', &serde_json::to_vec(message)?)?;
    Ok(())
}

pub fn read_control<R: Read>(reader: &mut R) -> Result<ControlMessage> {
    let (kind, payload) = read_frame(reader, MAX_CONTROL_FRAME)?;
    if kind != b'C' {
        return Err(format!("expected control frame, got {}", kind as char).into());
    }
    Ok(serde_json::from_slice(&payload)?)
}

pub fn write_chunk<W: Write>(writer: &mut W, header: &ChunkHeader, data: &[u8]) -> Result<()> {
    let header_json = serde_json::to_vec(header)?;
    let mut payload = Vec::with_capacity(4 + header_json.len() + data.len());
    payload.extend_from_slice(&(header_json.len() as u32).to_be_bytes());
    payload.extend_from_slice(&header_json);
    payload.extend_from_slice(data);
    write_frame(writer, b'D', &payload)?;
    Ok(())
}

pub fn read_chunk<R: Read>(reader: &mut R) -> Result<(ChunkHeader, Vec<u8>)> {
    let (kind, payload) = read_frame(reader, MAX_CHUNK_FRAME)?;
    if kind != b'D' {
        return Err(format!("expected chunk frame, got {}", kind as char).into());
    }
    if payload.len() < 4 {
        return Err("short chunk frame".into());
    }
    let header_len = u32::from_be_bytes(payload[0..4].try_into().unwrap()) as usize;
    if 4 + header_len > payload.len() {
        return Err("invalid chunk header length".into());
    }
    let header: ChunkHeader = serde_json::from_slice(&payload[4..4 + header_len])?;
    let data = payload[4 + header_len..].to_vec();
    if data.len() != header.length as usize {
        return Err("chunk length mismatch".into());
    }
    Ok((header, data))
}

pub fn write_ack<W: Write>(writer: &mut W, ack: &ChunkAck) -> Result<()> {
    write_frame(writer, b'A', &serde_json::to_vec(ack)?)?;
    Ok(())
}

pub fn read_ack<R: Read>(reader: &mut R) -> Result<ChunkAck> {
    let (kind, payload) = read_frame(reader, MAX_CONTROL_FRAME)?;
    if kind != b'A' {
        return Err(format!("expected ack frame, got {}", kind as char).into());
    }
    Ok(serde_json::from_slice(&payload)?)
}

pub fn pair_transcript(
    client_id: &str,
    server_id: &str,
    client_nonce: &str,
    server_nonce: &str,
) -> Vec<u8> {
    format!("continuum-share-pair-v1|{client_id}|{server_id}|{client_nonce}|{server_nonce}")
        .into_bytes()
}

pub fn pair_code_proof(
    code: &str,
    client_id: &str,
    server_id: &str,
    client_nonce: &str,
    server_nonce: &str,
    role: &str,
) -> String {
    crate::util::sha256_hex(
        format!(
            "continuum-share-pair-code-v1|{role}|{code}|{client_id}|{server_id}|{client_nonce}|{server_nonce}"
        )
        .as_bytes(),
    )
}

pub fn auth_transcript(device_id: &str, server_nonce: &str) -> Vec<u8> {
    format!("continuum-share-auth-v1|{device_id}|{server_nonce}").into_bytes()
}

/// Short Authentication String for pairing: a 6-digit code both sides derive
/// independently from the pairing transcript and both public keys. The user
/// compares the code shown on both screens; a man-in-the-middle relaying two
/// different pairings produces different codes. This complements (never
/// replaces) the one-time pair-code proof and transcript signatures.
pub fn sas_code(
    client_id: &str,
    server_id: &str,
    client_public_key: &str,
    server_public_key: &str,
    client_nonce: &str,
    server_nonce: &str,
) -> String {
    let digest = crate::util::sha256_hex(
        format!(
            "continuum-share-sas-v1|{client_id}|{server_id}|{client_public_key}|{server_public_key}|{client_nonce}|{server_nonce}"
        )
        .as_bytes(),
    );
    let value = u32::from_str_radix(&digest[..8], 16).unwrap_or(0) % 1_000_000;
    format!("{value:06}")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sas_is_six_digits_and_transcript_bound() {
        let a = sas_code("c", "s", "ck", "sk", "cn", "sn");
        assert_eq!(a.len(), 6);
        assert!(a.chars().all(|c| c.is_ascii_digit()));
        assert_eq!(a, sas_code("c", "s", "ck", "sk", "cn", "sn"));
        // Different peer key or nonce => different code (MITM visible).
        assert_ne!(a, sas_code("c", "s", "ck", "OTHER", "cn", "sn"));
        assert_ne!(a, sas_code("c", "s", "ck", "sk", "cn", "OTHER"));
    }
}
