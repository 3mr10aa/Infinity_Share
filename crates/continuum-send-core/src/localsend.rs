use crate::identity::Identity;
use crate::util::{random_hex, Result};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::io::{BufRead, BufReader, Read, Write};

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalSendDevice {
    pub alias: String,
    pub version: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub device_model: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub device_type: Option<String>,
    #[serde(default)]
    pub fingerprint: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub port: Option<u16>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub protocol: Option<String>,
    #[serde(default)]
    pub download: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub announce: Option<bool>,
}

impl LocalSendDevice {
    pub fn ours(identity: &Identity, port: u16, announce: Option<bool>) -> Self {
        Self {
            alias: identity.alias(),
            version: "2.2".to_string(),
            device_model: None,
            device_type: Some("desktop".to_string()),
            fingerprint: identity.tls_fingerprint().to_uppercase(),
            port: Some(port),
            protocol: Some("https".to_string()),
            download: false,
            announce,
        }
    }

    pub fn info_variant(&self) -> Self {
        let mut info = self.clone();
        info.port = None;
        info.protocol = None;
        info.announce = None;
        info
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalSendFile {
    pub id: String,
    pub file_name: String,
    pub size: u64,
    pub file_type: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sha256: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub preview: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub metadata: Option<serde_json::Value>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PrepareUploadRequest {
    pub info: LocalSendDevice,
    pub files: BTreeMap<String, LocalSendFile>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PrepareUploadResponse {
    pub session_id: String,
    pub files: BTreeMap<String, String>,
}

#[derive(Debug, Clone)]
pub struct HttpRequest {
    pub method: String,
    pub target: String,
    pub path: String,
    pub query: BTreeMap<String, String>,
    pub headers: BTreeMap<String, String>,
    pub body_prefix: Vec<u8>,
    pub content_length: Option<u64>,
    pub chunked: bool,
}

impl HttpRequest {
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .get(&name.to_ascii_lowercase())
            .map(|s| s.as_str())
    }
}

pub fn parse_query(target: &str) -> (String, BTreeMap<String, String>) {
    let (path, query) = target.split_once('?').unwrap_or((target, ""));
    let mut map = BTreeMap::new();
    for pair in query.split('&').filter(|s| !s.is_empty()) {
        let (key, value) = pair.split_once('=').unwrap_or((pair, ""));
        map.insert(url_decode(key), url_decode(value));
    }
    (path.to_string(), map)
}

pub fn url_decode(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'+' => {
                out.push(b' ');
                i += 1;
            }
            b'%' if i + 2 < bytes.len() => {
                let hex = std::str::from_utf8(&bytes[i + 1..i + 3]).unwrap_or("");
                if let Ok(value) = u8::from_str_radix(hex, 16) {
                    out.push(value);
                    i += 3;
                } else {
                    out.push(bytes[i]);
                    i += 1;
                }
            }
            b => {
                out.push(b);
                i += 1;
            }
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

pub fn url_encode(input: &str) -> String {
    let mut out = String::new();
    for b in input.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char)
            }
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

/// Reads only the HTTP head. Any bytes already buffered after the head are
/// returned in `body_prefix` so large upload bodies can be streamed.
pub fn read_http_request<R: Read>(reader: &mut BufReader<R>) -> Result<HttpRequest> {
    let mut first = String::new();
    if reader.read_line(&mut first)? == 0 {
        return Err("empty HTTP request".into());
    }
    let parts: Vec<&str> = first.split_whitespace().collect();
    if parts.len() < 2 {
        return Err("malformed HTTP request line".into());
    }
    let method = parts[0].to_string();
    let target = parts[1].to_string();
    let mut headers = BTreeMap::new();
    loop {
        let mut line = String::new();
        if reader.read_line(&mut line)? == 0 {
            break;
        }
        let line = line.trim_end_matches(['\r', '\n']);
        if line.is_empty() {
            break;
        }
        if let Some((name, value)) = line.split_once(':') {
            headers.insert(name.trim().to_ascii_lowercase(), value.trim().to_string());
        }
        if headers.len() > 128 {
            return Err("too many HTTP headers".into());
        }
    }
    let content_length = headers
        .get("content-length")
        .and_then(|v| v.parse::<u64>().ok());
    let chunked = headers
        .get("transfer-encoding")
        .map(|v| v.to_ascii_lowercase().contains("chunked"))
        .unwrap_or(false);
    let body_prefix = reader.buffer().to_vec();
    let buffered = body_prefix.len();
    reader.consume(buffered);
    let (path, query) = parse_query(&target);
    Ok(HttpRequest {
        method,
        target,
        path,
        query,
        headers,
        body_prefix,
        content_length,
        chunked,
    })
}

pub fn read_http_body<R: Read>(
    reader: &mut BufReader<R>,
    request: &HttpRequest,
    max_len: usize,
) -> Result<Vec<u8>> {
    let mut body = request.body_prefix.clone();
    if request.chunked {
        // The prefix may contain complete or partial chunks. For the small
        // JSON bodies where chunked encoding is plausible, reassemble through
        // a chained reader.
        let chained = std::io::Cursor::new(body).chain(reader);
        return read_chunked_body(chained, max_len);
    }
    let expected = request.content_length.unwrap_or(0) as usize;
    if expected > max_len {
        return Err("HTTP body too large".into());
    }
    if body.len() < expected {
        let mut rest = vec![0u8; expected - body.len()];
        reader.read_exact(&mut rest)?;
        body.extend_from_slice(&rest);
    } else {
        body.truncate(expected);
    }
    Ok(body)
}

fn read_chunked_body<R: Read>(reader: R, max_len: usize) -> Result<Vec<u8>> {
    let mut reader = BufReader::new(reader);
    let mut body = Vec::new();
    loop {
        let mut line = String::new();
        reader.read_line(&mut line)?;
        let size_str = line.trim().split(';').next().unwrap_or("0");
        let size = usize::from_str_radix(size_str, 16).map_err(|_| "invalid chunk size")?;
        if size == 0 {
            // Consume trailers.
            loop {
                let mut trailer = String::new();
                if reader.read_line(&mut trailer)? == 0 || trailer.trim().is_empty() {
                    break;
                }
            }
            break;
        }
        if body.len() + size > max_len {
            return Err("HTTP body too large".into());
        }
        let mut chunk = vec![0u8; size];
        reader.read_exact(&mut chunk)?;
        body.extend_from_slice(&chunk);
        let mut crlf = [0u8; 2];
        reader.read_exact(&mut crlf)?;
    }
    Ok(body)
}

pub fn write_http_response<W: Write>(
    writer: &mut W,
    status: u16,
    content_type: Option<&str>,
    body: &[u8],
) -> Result<()> {
    let reason = match status {
        200 => "OK",
        204 => "No Content",
        400 => "Bad Request",
        401 => "Unauthorized",
        403 => "Forbidden",
        404 => "Not Found",
        409 => "Conflict",
        422 => "Unprocessable Entity",
        429 => "Too Many Requests",
        500 => "Internal Server Error",
        _ => "Status",
    };
    let mut head = format!(
        "HTTP/1.1 {status} {reason}\r\nContent-Length: {}\r\nConnection: close\r\n",
        body.len()
    );
    if let Some(content_type) = content_type {
        head.push_str(&format!("Content-Type: {content_type}\r\n"));
    }
    head.push_str("\r\n");
    writer.write_all(head.as_bytes())?;
    writer.write_all(body)?;
    writer.flush()?;
    Ok(())
}

pub fn write_json_response<W: Write, T: Serialize>(
    writer: &mut W,
    status: u16,
    value: &T,
) -> Result<()> {
    write_http_response(
        writer,
        status,
        Some("application/json"),
        &serde_json::to_vec(value)?,
    )
}

#[derive(Debug, Clone)]
pub struct HttpResponse {
    pub status: u16,
    pub headers: BTreeMap<String, String>,
    pub body: Vec<u8>,
}

pub fn read_http_response<R: Read>(reader: &mut BufReader<R>) -> Result<HttpResponse> {
    let mut first = String::new();
    if reader.read_line(&mut first)? == 0 {
        return Err("empty HTTP response".into());
    }
    let status = first
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse::<u16>().ok())
        .ok_or("malformed HTTP response")?;
    let mut headers = BTreeMap::new();
    loop {
        let mut line = String::new();
        if reader.read_line(&mut line)? == 0 {
            break;
        }
        let line = line.trim_end_matches(['\r', '\n']);
        if line.is_empty() {
            break;
        }
        if let Some((name, value)) = line.split_once(':') {
            headers.insert(name.trim().to_ascii_lowercase(), value.trim().to_string());
        }
    }
    let prefix = reader.buffer().to_vec();
    let buffered = prefix.len();
    reader.consume(buffered);
    let request_like = HttpRequest {
        method: String::new(),
        target: String::new(),
        path: String::new(),
        query: BTreeMap::new(),
        headers: headers.clone(),
        body_prefix: prefix,
        content_length: headers
            .get("content-length")
            .and_then(|v| v.parse::<u64>().ok()),
        chunked: headers
            .get("transfer-encoding")
            .map(|v| v.to_ascii_lowercase().contains("chunked"))
            .unwrap_or(false),
    };
    let body = if request_like.content_length.is_some() || request_like.chunked {
        read_http_body(reader, &request_like, 16 * 1024 * 1024)?
    } else {
        let mut body = request_like.body_prefix.clone();
        reader.read_to_end(&mut body)?;
        body
    };
    Ok(HttpResponse {
        status,
        headers,
        body,
    })
}

pub fn new_id() -> String {
    // UUID-shaped opaque ID; LocalSend treats IDs as opaque strings.
    let h = random_hex(16);
    format!(
        "{}-{}-4{}-a{}-{}",
        &h[0..8],
        &h[8..12],
        &h[13..16],
        &h[17..20],
        &h[20..32]
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn device_variants_match_v2_shape() {
        let dir = tempfile::tempdir().unwrap();
        let identity = Identity::load_or_create(dir.path(), "PC").unwrap();
        let full = LocalSendDevice::ours(&identity, 53317, Some(true));
        let json = serde_json::to_value(&full).unwrap();
        assert_eq!(json["version"], "2.2");
        assert_eq!(json["port"], 53317);
        assert_eq!(json["protocol"], "https");
        assert_eq!(json["announce"], true);
        let info = serde_json::to_value(full.info_variant()).unwrap();
        assert!(info.get("port").is_none());
        assert!(info.get("protocol").is_none());
    }
}
