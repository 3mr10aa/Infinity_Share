//! WebDrop: an explicitly-enabled, token-protected HTTP portal so a device
//! with only a browser (iPhone, Mac, a guest laptop) can send/receive files
//! with no install. Inspired by the supplied reference implementation's
//! WebDrop idea, rebuilt with the protections it lacked:
//! - off by default; the user explicitly starts/stops it,
//! - a 128-bit per-session token embedded in the URL/QR code,
//! - session expiry, constant-time token comparison,
//! - sanitized upload paths (no traversal out of the inbox).
//!
//! Plain HTTP on the LAN (a self-signed TLS warning would block phone
//! browsers); the token + expiry + explicit enable are the guardrails, and
//! the UI must say so. Paired-device transfer stays on mTLS as before.

use crate::discovery::list_interfaces;
use crate::transfer::{guess_mime, hash_file};
use crate::util::{
    constant_time_eq, now_unix, random_hex, sanitize_filename, sanitize_relative_path, Result,
};
use serde::Serialize;
use sha2::{Digest, Sha256};
use std::fs::{self, File};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

const MAX_HEAD: usize = 64 * 1024;
const MAX_UPLOAD: u64 = 8 * 1024 * 1024 * 1024;

#[derive(Debug, Clone)]
pub struct WebDropConfig {
    pub bind_addr: IpAddr,
    pub port: u16,
    pub inbox: PathBuf,
    pub shared_files: Vec<PathBuf>,
    pub ttl: Duration,
}

impl WebDropConfig {
    pub fn new(inbox: PathBuf) -> Self {
        Self {
            bind_addr: IpAddr::V4(Ipv4Addr::UNSPECIFIED),
            port: 0,
            inbox,
            shared_files: Vec::new(),
            ttl: Duration::from_secs(15 * 60),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WebDropInfo {
    pub port: u16,
    pub expires_at_unix: u64,
    pub urls: Vec<String>,
    pub qr_svg: String,
    pub shared_files: Vec<String>,
}

struct SharedFile {
    path: PathBuf,
    name: String,
    size: u64,
    sha256: String,
}

struct Session {
    token: String,
    expires_at_unix: u64,
    inbox: PathBuf,
    shared: Vec<SharedFile>,
}

pub struct WebDropServer {
    info: WebDropInfo,
    stop: Arc<AtomicBool>,
    addr: SocketAddr,
}

impl WebDropServer {
    pub fn start(config: WebDropConfig) -> Result<Self> {
        fs::create_dir_all(&config.inbox)?;
        let mut shared = Vec::new();
        for path in &config.shared_files {
            let meta = fs::metadata(path)?;
            if !meta.is_file() {
                return Err(format!("shared path is not a file: {}", path.display()).into());
            }
            shared.push(SharedFile {
                name: path
                    .file_name()
                    .map(|n| n.to_string_lossy().into_owned())
                    .unwrap_or_else(|| "file.bin".to_string()),
                size: meta.len(),
                sha256: hash_file(path)?,
                path: path.clone(),
            });
        }
        let listener = TcpListener::bind(SocketAddr::new(config.bind_addr, config.port))?;
        listener.set_nonblocking(true)?;
        let addr = listener.local_addr()?;
        let token = random_hex(16);
        let expires_at_unix = now_unix() + config.ttl.as_secs();
        let urls = portal_urls(config.bind_addr, addr.port(), &token);
        let qr_svg = urls.first().map(|u| qr_svg(u)).unwrap_or_default();
        let info = WebDropInfo {
            port: addr.port(),
            expires_at_unix,
            urls,
            qr_svg,
            shared_files: shared.iter().map(|f| f.name.clone()).collect(),
        };
        let session = Arc::new(Session {
            token,
            expires_at_unix,
            inbox: config.inbox,
            shared,
        });
        let stop = Arc::new(AtomicBool::new(false));
        {
            let stop = stop.clone();
            thread::spawn(move || loop {
                if stop.load(Ordering::SeqCst) {
                    break;
                }
                match listener.accept() {
                    Ok((tcp, _peer)) => {
                        let session = session.clone();
                        thread::spawn(move || {
                            let _ = handle(tcp, &session);
                        });
                    }
                    Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(40));
                    }
                    Err(_) => thread::sleep(Duration::from_millis(200)),
                }
            });
        }
        Ok(Self { info, stop, addr })
    }

    pub fn info(&self) -> &WebDropInfo {
        &self.info
    }

    pub fn is_expired(&self) -> bool {
        now_unix() > self.info.expires_at_unix
    }

    pub fn stop(&self) {
        self.stop.store(true, Ordering::SeqCst);
        let _ = TcpStream::connect(self.addr);
    }
}

impl Drop for WebDropServer {
    fn drop(&mut self) {
        self.stop();
    }
}

fn portal_urls(bind: IpAddr, port: u16, token: &str) -> Vec<String> {
    let mut ips: Vec<IpAddr> = Vec::new();
    if bind.is_unspecified() {
        for iface in list_interfaces() {
            if let IpAddr::V4(ip) = iface.addr {
                if !ip.is_loopback() {
                    ips.push(IpAddr::V4(ip));
                }
            }
        }
        if ips.is_empty() {
            ips.push(IpAddr::V4(Ipv4Addr::LOCALHOST));
        }
    } else {
        ips.push(bind);
    }
    ips.iter()
        .map(|ip| format!("http://{ip}:{port}/?token={token}"))
        .collect()
}

/// Render a QR code for `text` as a standalone SVG (quiet zone included).
pub fn qr_svg(text: &str) -> String {
    let Ok(code) = qrcode::QrCode::new(text.as_bytes()) else {
        return String::new();
    };
    let width = code.width();
    let colors = code.to_colors();
    let quiet = 2usize;
    let size = width + quiet * 2;
    let mut rects = String::new();
    for y in 0..width {
        for x in 0..width {
            if colors[y * width + x] == qrcode::Color::Dark {
                rects.push_str(&format!(
                    "<rect x=\"{}\" y=\"{}\" width=\"1\" height=\"1\"/>",
                    x + quiet,
                    y + quiet
                ));
            }
        }
    }
    format!(
        "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 {size} {size}\" role=\"img\" aria-label=\"QR\">\
<rect width=\"{size}\" height=\"{size}\" fill=\"#ffffff\"/><g fill=\"#101418\">{rects}</g></svg>"
    )
}

fn url_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'%' if i + 2 < bytes.len() => {
                let hex = std::str::from_utf8(&bytes[i + 1..i + 3]).unwrap_or("");
                if let Ok(v) = u8::from_str_radix(hex, 16) {
                    out.push(v);
                    i += 3;
                } else {
                    out.push(bytes[i]);
                    i += 1;
                }
            }
            b'+' => {
                out.push(b' ');
                i += 1;
            }
            b => {
                out.push(b);
                i += 1;
            }
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

struct Request {
    method: String,
    path: String,
    query: std::collections::HashMap<String, String>,
    content_length: Option<u64>,
}

fn read_request(reader: &mut BufReader<TcpStream>) -> Result<Request> {
    let mut head = Vec::new();
    loop {
        let mut line = Vec::new();
        let n = reader.read_until(b'\n', &mut line)?;
        if n == 0 {
            return Err("empty request".into());
        }
        head.extend_from_slice(&line);
        if head.len() > MAX_HEAD {
            return Err("request head too large".into());
        }
        if line == b"\r\n" || line == b"\n" {
            break;
        }
    }
    let text = String::from_utf8_lossy(&head).into_owned();
    let mut lines = text.lines();
    let first = lines.next().ok_or("missing request line")?;
    let mut parts = first.split_whitespace();
    let method = parts.next().unwrap_or_default().to_string();
    let target = parts.next().unwrap_or_default().to_string();
    let (path, query_string) = match target.split_once('?') {
        Some((p, q)) => (p.to_string(), q.to_string()),
        None => (target, String::new()),
    };
    let mut query = std::collections::HashMap::new();
    for pair in query_string.split('&').filter(|s| !s.is_empty()) {
        if let Some((k, v)) = pair.split_once('=') {
            query.insert(url_decode(k), url_decode(v));
        }
    }
    let mut content_length = None;
    for line in lines {
        if let Some((name, value)) = line.split_once(':') {
            if name.trim().eq_ignore_ascii_case("content-length") {
                content_length = value.trim().parse::<u64>().ok();
            }
        }
    }
    Ok(Request {
        method,
        path: url_decode(&path),
        query,
        content_length,
    })
}

fn respond(stream: &mut TcpStream, status: u16, content_type: &str, body: &[u8]) -> Result<()> {
    let reason = match status {
        200 => "OK",
        400 => "Bad Request",
        401 => "Unauthorized",
        404 => "Not Found",
        410 => "Gone",
        411 => "Length Required",
        413 => "Payload Too Large",
        _ => "Error",
    };
    let head = format!(
        "HTTP/1.1 {status} {reason}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n",
        body.len()
    );
    stream.write_all(head.as_bytes())?;
    stream.write_all(body)?;
    stream.flush()?;
    Ok(())
}

fn respond_json(stream: &mut TcpStream, status: u16, value: serde_json::Value) -> Result<()> {
    respond(
        stream,
        status,
        "application/json",
        value.to_string().as_bytes(),
    )
}

fn handle(tcp: TcpStream, session: &Session) -> Result<()> {
    tcp.set_read_timeout(Some(Duration::from_secs(120)))?;
    let mut reader = BufReader::with_capacity(64 * 1024, tcp);
    let request = read_request(&mut reader)?;
    // Every route requires the session token; expiry is checked per request.
    if now_unix() > session.expires_at_unix {
        return respond_json(
            reader.get_mut(),
            410,
            serde_json::json!({"error": "webdrop session expired; start a new one from the app"}),
        );
    }
    let provided = request.query.get("token").cloned().unwrap_or_default();
    if !constant_time_eq(provided.as_bytes(), session.token.as_bytes()) {
        return respond_json(
            reader.get_mut(),
            401,
            serde_json::json!({"error": "missing or invalid session token"}),
        );
    }
    match (request.method.as_str(), request.path.as_str()) {
        ("GET", "/") => respond(
            reader.get_mut(),
            200,
            "text/html; charset=utf-8",
            PORTAL_HTML.as_bytes(),
        ),
        ("GET", "/api/status") => respond_json(
            reader.get_mut(),
            200,
            serde_json::json!({
                "expiresAtUnix": session.expires_at_unix,
                "sharedFiles": session.shared.len(),
            }),
        ),
        ("GET", "/api/files") => {
            let files: Vec<serde_json::Value> = session
                .shared
                .iter()
                .enumerate()
                .map(|(i, f)| {
                    serde_json::json!({
                        "index": i, "name": f.name, "size": f.size, "sha256": f.sha256,
                    })
                })
                .collect();
            respond_json(reader.get_mut(), 200, serde_json::json!({"files": files}))
        }
        ("POST", "/upload") => upload(&mut reader, &request, session),
        ("POST", "/text") => {
            let body = read_body(&mut reader, &request, 1024 * 1024)?;
            let name = format!("webdrop-text-{}.txt", random_hex(4));
            fs::write(session.inbox.join(&name), &body)?;
            respond_json(
                reader.get_mut(),
                200,
                serde_json::json!({
                    "saved": name,
                    "size": body.len(),
                    "sha256": crate::util::sha256_hex(&body),
                }),
            )
        }
        ("GET", path) if path.starts_with("/download/") => {
            let index: usize = path["/download/".len()..].parse().unwrap_or(usize::MAX);
            let Some(file) = session.shared.get(index) else {
                return respond_json(
                    reader.get_mut(),
                    404,
                    serde_json::json!({"error": "no such file"}),
                );
            };
            let head = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: {}\r\nContent-Length: {}\r\nContent-Disposition: attachment; filename=\"{}\"\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n",
                guess_mime(&file.name),
                file.size,
                sanitize_filename(&file.name)
            );
            reader.get_mut().write_all(head.as_bytes())?;
            let mut source = File::open(&file.path)?;
            std::io::copy(&mut source, reader.get_mut())?;
            reader.get_mut().flush()?;
            Ok(())
        }
        _ => respond_json(
            reader.get_mut(),
            404,
            serde_json::json!({"error": "not found"}),
        ),
    }
}

fn read_body(reader: &mut BufReader<TcpStream>, request: &Request, cap: u64) -> Result<Vec<u8>> {
    let len = request.content_length.ok_or("content-length required")?;
    if len > cap {
        return Err("body too large".into());
    }
    let mut body = vec![0u8; len as usize];
    reader.read_exact(&mut body)?;
    Ok(body)
}

fn upload(reader: &mut BufReader<TcpStream>, request: &Request, session: &Session) -> Result<()> {
    let raw_name = request
        .query
        .get("name")
        .cloned()
        .unwrap_or_else(|| "upload.bin".to_string());
    // Keep a safe relative tree when the browser sends one; otherwise flatten.
    let relative =
        sanitize_relative_path(&raw_name).unwrap_or_else(|| sanitize_filename(&raw_name));
    let Some(len) = request.content_length else {
        return respond_json(
            reader.get_mut(),
            411,
            serde_json::json!({"error": "content-length required"}),
        );
    };
    if len > MAX_UPLOAD {
        return respond_json(
            reader.get_mut(),
            413,
            serde_json::json!({"error": "upload too large"}),
        );
    }
    let mut destination = session.inbox.clone();
    for part in relative.split('/') {
        destination.push(part);
    }
    if destination.exists() {
        let file_name = destination
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .unwrap_or_else(|| "upload.bin".to_string());
        destination.set_file_name(format!("{}-{file_name}", random_hex(4)));
    }
    if let Some(parent) = destination.parent() {
        fs::create_dir_all(parent)?;
    }
    let temp = destination.with_extension(format!("part-{}", random_hex(6)));
    let mut hasher = Sha256::new();
    {
        let mut out = File::create(&temp)?;
        let mut remaining = len;
        let mut buf = vec![0u8; 256 * 1024];
        while remaining > 0 {
            let want = (buf.len() as u64).min(remaining) as usize;
            let n = reader.read(&mut buf[..want])?;
            if n == 0 {
                break;
            }
            hasher.update(&buf[..n]);
            out.write_all(&buf[..n])?;
            remaining -= n as u64;
        }
        out.sync_all()?;
        if remaining != 0 {
            let _ = fs::remove_file(&temp);
            return respond_json(
                reader.get_mut(),
                400,
                serde_json::json!({"error": "incomplete upload body"}),
            );
        }
    }
    fs::rename(&temp, &destination)?;
    let saved = destination
        .strip_prefix(&session.inbox)
        .map(|p| p.to_string_lossy().replace('\\', "/"))
        .unwrap_or_else(|_| relative.clone());
    respond_json(
        reader.get_mut(),
        200,
        serde_json::json!({
            "saved": saved,
            "size": len,
            "sha256": crate::util::hex_encode(&hasher.finalize()),
        }),
    )
}

const PORTAL_HTML: &str = r##"<!doctype html>
<html lang="ar" dir="rtl"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>∞</title><style>
*{box-sizing:border-box}body{margin:0;min-height:100vh;font-family:"Segoe UI",Tahoma,Arial,sans-serif;color:#f4f7f8;
background:radial-gradient(800px 520px at 80% 12%,rgba(64,190,205,.5),transparent 62%),
radial-gradient(680px 500px at 15% 85%,rgba(151,108,62,.45),transparent 64%),
linear-gradient(135deg,#07151c,#0b2c36 48%,#1d1710);padding:22px}
.card{max-width:640px;margin:4vh auto;padding:26px;border-radius:30px;
background:linear-gradient(145deg,rgba(10,24,31,.58),rgba(8,18,24,.42));
border:1px solid rgba(255,255,255,.13);box-shadow:0 24px 70px rgba(0,0,0,.34),inset 0 1px 0 rgba(255,255,255,.10);
backdrop-filter:blur(26px) saturate(145%);-webkit-backdrop-filter:blur(26px) saturate(145%)}
h1{margin:0 0 6px;font-size:34px}.sub{color:rgba(255,255,255,.66);margin-bottom:20px;line-height:1.7}
.slot{border-radius:22px;padding:18px;margin-bottom:14px;background:linear-gradient(150deg,rgba(56,189,248,.16),rgba(255,255,255,.035));
border:1px solid rgba(255,255,255,.11)}
.slot h2{margin:0 0 10px;font-size:18px}
button{border:1px solid rgba(165,243,252,.28);color:#cffafe;background:rgba(8,145,178,.25);
border-radius:999px;padding:10px 18px;font:inherit;cursor:pointer}
textarea{width:100%;min-height:84px;border-radius:16px;border:1px solid rgba(255,255,255,.12);
background:rgba(255,255,255,.06);color:inherit;padding:12px;font:inherit}
a{color:#a5f3fc}.file{display:flex;justify-content:space-between;padding:9px 2px;border-bottom:1px solid rgba(255,255,255,.07)}
#status{color:#a5f3fc;min-height:24px;line-height:1.7}.bar{height:8px;border-radius:999px;background:rgba(255,255,255,.1);overflow:hidden;display:none}
.bar>div{height:100%;width:0;background:linear-gradient(90deg,#22d3ee,#2dd4bf)}
.note{color:rgba(255,255,255,.55);font-size:13px;line-height:1.7}
</style></head><body><main class="card">
<h1>∞</h1><div class="sub">أرسل من المتصفح مباشرة — من غير تثبيت. الجلسة دي مؤقتة ومحمية برمز، وتنتهي تلقائياً.</div>
<section class="slot"><h2>الصور والملفات</h2>
<input id="files" type="file" multiple>
<div class="bar" id="bar"><div id="fill"></div></div>
<p><button id="send">إرسال</button></p></section>
<section class="slot"><h2>النص</h2><textarea id="text" placeholder="اكتب أو الصق نصاً أو رابطاً…"></textarea>
<p><button id="sendText">إرسال النص</button></p></section>
<section class="slot"><h2>متاح للتنزيل</h2><div id="downloads">جارٍ التحميل…</div></section>
<div id="status"></div>
<p class="note">من عائلة CONTINUUM · الاتصال داخل شبكتك المحلية فقط.</p>
</main><script>
const token=new URLSearchParams(location.search).get("token")||"";
const q="token="+encodeURIComponent(token);
const status=document.getElementById("status");
async function loadFiles(){
  const r=await fetch("/api/files?"+q); const box=document.getElementById("downloads");
  if(!r.ok){box.textContent="انتهت الجلسة أو الرمز غير صحيح.";return;}
  const data=await r.json();
  box.innerHTML=data.files.length?data.files.map(f=>
    `<div class="file"><span>${f.name}</span><a href="/download/${f.index}?${q}">تنزيل</a></div>`).join("")
    :"لا توجد ملفات مشتركة في هذه الجلسة.";
}
document.getElementById("send").onclick=async()=>{
  const input=document.getElementById("files"); const bar=document.getElementById("bar");
  const fill=document.getElementById("fill"); bar.style.display="block";
  for(const file of input.files){
    status.textContent="جارٍ إرسال "+file.name+"…";
    await new Promise((resolve,reject)=>{
      const xhr=new XMLHttpRequest();
      xhr.open("POST","/upload?name="+encodeURIComponent(file.name)+"&"+q);
      xhr.upload.onprogress=e=>{if(e.lengthComputable)fill.style.width=(100*e.loaded/e.total)+"%";};
      xhr.onload=()=>xhr.status===200?resolve():reject(new Error(xhr.responseText));
      xhr.onerror=reject; xhr.send(file);
    }).catch(e=>{status.textContent="فشل الإرسال: "+e.message;});
  }
  status.textContent="تم الإرسال ✓"; fill.style.width="0";
};
document.getElementById("sendText").onclick=async()=>{
  const r=await fetch("/text?"+q,{method:"POST",body:document.getElementById("text").value});
  status.textContent=r.ok?"تم إرسال النص ✓":"فشل إرسال النص";
};
loadFiles();
</script></body></html>"##;

#[cfg(test)]
mod tests {
    use super::*;

    fn request(addr: SocketAddr, raw: &str) -> (u16, Vec<u8>) {
        let mut tcp = TcpStream::connect(addr).unwrap();
        tcp.write_all(raw.as_bytes()).unwrap();
        let mut response = Vec::new();
        tcp.read_to_end(&mut response).unwrap();
        let text = String::from_utf8_lossy(&response).into_owned();
        let status: u16 = text
            .split_whitespace()
            .nth(1)
            .and_then(|s| s.parse().ok())
            .unwrap_or(0);
        let body = response
            .windows(4)
            .position(|w| w == b"\r\n\r\n")
            .map(|i| response[i + 4..].to_vec())
            .unwrap_or_default();
        (status, body)
    }

    #[test]
    fn webdrop_requires_token_and_round_trips() {
        let dir = tempfile::tempdir().unwrap();
        let inbox = dir.path().join("inbox");
        let shared_path = dir.path().join("shared.bin");
        fs::write(&shared_path, b"shared-bytes").unwrap();
        let mut config = WebDropConfig::new(inbox.clone());
        config.bind_addr = IpAddr::V4(Ipv4Addr::LOCALHOST);
        config.shared_files = vec![shared_path];
        let server = WebDropServer::start(config).unwrap();
        let addr = SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), server.info().port);
        let token = server.info().urls[0]
            .split("token=")
            .nth(1)
            .unwrap()
            .to_string();

        // No token and wrong token are refused.
        assert_eq!(request(addr, "GET / HTTP/1.1\r\nHost: x\r\n\r\n").0, 401);
        assert_eq!(
            request(addr, "GET /?token=wrong HTTP/1.1\r\nHost: x\r\n\r\n").0,
            401
        );
        // Portal loads with the token.
        let (status, body) = request(
            addr,
            &format!("GET /?token={token} HTTP/1.1\r\nHost: x\r\n\r\n"),
        );
        assert_eq!(status, 200);
        assert!(String::from_utf8_lossy(&body).contains("∞"));

        // Upload round-trip with hash in the response.
        let payload = b"hello webdrop";
        let raw = format!(
            "POST /upload?name=sub%2Fa.txt&token={token} HTTP/1.1\r\nHost: x\r\nContent-Length: {}\r\n\r\n",
            payload.len()
        );
        let mut tcp = TcpStream::connect(addr).unwrap();
        tcp.write_all(raw.as_bytes()).unwrap();
        tcp.write_all(payload).unwrap();
        let mut response = String::new();
        tcp.read_to_string(&mut response).unwrap();
        assert!(response.contains("200"), "{response}");
        assert!(response.contains(&crate::util::sha256_hex(payload)));
        assert_eq!(fs::read(inbox.join("sub/a.txt")).unwrap(), payload);

        // Traversal upload name is flattened into the inbox.
        let raw = format!(
            "POST /upload?name=..%2F..%2Fevil.txt&token={token} HTTP/1.1\r\nHost: x\r\nContent-Length: 1\r\n\r\nx"
        );
        assert_eq!(request(addr, &raw).0, 200);
        assert!(!dir.path().join("evil.txt").exists());
        assert!(inbox.join("evil.txt").exists());

        // Download of the shared file.
        let (status, body) = request(
            addr,
            &format!("GET /download/0?token={token} HTTP/1.1\r\nHost: x\r\n\r\n"),
        );
        assert_eq!(status, 200);
        assert_eq!(body, b"shared-bytes");
        server.stop();
    }

    #[test]
    fn webdrop_session_expires() {
        let dir = tempfile::tempdir().unwrap();
        let mut config = WebDropConfig::new(dir.path().join("inbox"));
        config.bind_addr = IpAddr::V4(Ipv4Addr::LOCALHOST);
        config.ttl = Duration::from_secs(0);
        let server = WebDropServer::start(config).unwrap();
        let addr = SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), server.info().port);
        let token = server.info().urls[0]
            .split("token=")
            .nth(1)
            .unwrap()
            .to_string();
        // ttl=0 expires at the next second boundary at the latest.
        let deadline = std::time::Instant::now() + Duration::from_secs(3);
        let mut status = 0;
        while std::time::Instant::now() < deadline {
            status = request(
                addr,
                &format!("GET /api/status?token={token} HTTP/1.1\r\nHost: x\r\n\r\n"),
            )
            .0;
            if status == 410 {
                break;
            }
            thread::sleep(Duration::from_millis(200));
        }
        assert_eq!(status, 410);
        server.stop();
    }

    #[test]
    fn qr_svg_renders() {
        let svg = qr_svg("http://192.168.1.5:53320/?token=abc");
        assert!(svg.starts_with("<svg"));
        assert!(svg.contains("<rect"));
    }
}
