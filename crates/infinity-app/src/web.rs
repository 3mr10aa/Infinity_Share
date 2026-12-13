//! Tiny dependency-free HTTP server for the local UI + JSON API.
//! Bound to 127.0.0.1 only. Every /api call needs the per-run token in the
//! `X-Token` header and a localhost Host header (blocks other websites and
//! DNS-rebinding from driving the app).

use crate::settings::Settings;
use crate::usb;
use continuum_send_core::util::{constant_time_eq, sanitize_filename, sanitize_relative_path};
use continuum_send_core::{Node, PayloadKind, SendOptions};
use serde_json::{json, Value};
use std::collections::HashMap;
use std::fs::{self, File};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

type Result<T> = std::result::Result<T, Box<dyn std::error::Error + Send + Sync>>;

const UI: &str = include_str!("ui.html");
/// Amr's crystalline ∞ mark — the whole identity; the app has no name.
const ICON: &[u8] = include_bytes!("assets/icon.png");
const MAX_BODY_JSON: u64 = 1 << 20;

pub struct App {
    pub node: Arc<Node>,
    pub token: String,
    pub inbox: Mutex<PathBuf>,
    pub data_dir: PathBuf,
    pub settings: Mutex<Settings>,
    pub jobs: Mutex<Vec<Value>>,
    pub next_job: AtomicU64,
    pub pair_code: Mutex<Option<String>>,
}

struct Req {
    method: String,
    path: String,
    query: HashMap<String, String>,
    headers: HashMap<String, String>,
    reader: BufReader<TcpStream>,
}

fn url_decode(s: &str) -> String {
    let b = s.as_bytes();
    let mut out = Vec::new();
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' && i + 2 < b.len() {
            if let Ok(v) =
                u8::from_str_radix(std::str::from_utf8(&b[i + 1..i + 3]).unwrap_or(""), 16)
            {
                out.push(v);
                i += 3;
                continue;
            }
        }
        out.push(if b[i] == b'+' { b' ' } else { b[i] });
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn read_req(stream: TcpStream) -> Result<Req> {
    let mut reader = BufReader::new(stream);
    let mut head = String::new();
    loop {
        let mut line = String::new();
        if reader.read_line(&mut line)? == 0 {
            return Err("closed".into());
        }
        if head.len() > 64 * 1024 {
            return Err("head too large".into());
        }
        let end = line == "\r\n" || line == "\n";
        head.push_str(&line);
        if end {
            break;
        }
    }
    let mut lines = head.lines();
    let first = lines.next().ok_or("no request line")?;
    let mut p = first.split_whitespace();
    let method = p.next().unwrap_or("").to_string();
    let target = p.next().unwrap_or("/").to_string();
    let (path, qs) = target
        .split_once('?')
        .map(|(a, b)| (a.to_string(), b.to_string()))
        .unwrap_or((target.clone(), String::new()));
    let mut query = HashMap::new();
    for kv in qs.split('&').filter(|s| !s.is_empty()) {
        if let Some((k, v)) = kv.split_once('=') {
            query.insert(url_decode(k), url_decode(v));
        }
    }
    let mut headers = HashMap::new();
    for l in lines {
        if let Some((k, v)) = l.split_once(':') {
            headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
        }
    }
    Ok(Req {
        method,
        path: url_decode(&path),
        query,
        headers,
        reader,
    })
}

fn send(stream: &mut TcpStream, status: u16, ctype: &str, extra: &str, body: &[u8]) {
    let reason = match status {
        200 => "OK",
        400 => "Bad Request",
        401 => "Unauthorized",
        403 => "Forbidden",
        404 => "Not Found",
        _ => "Error",
    };
    let head = format!(
        "HTTP/1.1 {status} {reason}\r\nContent-Type: {ctype}\r\nContent-Length: {}\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n{extra}Connection: close\r\n\r\n",
        body.len()
    );
    let _ = stream.write_all(head.as_bytes());
    let _ = stream.write_all(body);
    let _ = stream.flush();
}

fn json_out(stream: &mut TcpStream, status: u16, v: Value) {
    send(
        stream,
        status,
        "application/json; charset=utf-8",
        "",
        v.to_string().as_bytes(),
    );
}

pub fn serve(app: Arc<App>, listener: TcpListener) {
    for conn in listener.incoming() {
        let Ok(tcp) = conn else { continue };
        let app = app.clone();
        std::thread::spawn(move || {
            let _ = tcp.set_read_timeout(Some(Duration::from_secs(300)));
            let mut out = match tcp.try_clone() {
                Ok(c) => c,
                Err(_) => return,
            };
            if let Ok(req) = read_req(tcp) {
                handle(&app, req, &mut out);
            }
        });
    }
}

fn host_ok(req: &Req) -> bool {
    let h = req.headers.get("host").map(|s| s.as_str()).unwrap_or("");
    h.starts_with("127.0.0.1:") || h.starts_with("localhost:")
}

fn authed(app: &App, req: &Req) -> bool {
    let t = req
        .headers
        .get("x-token")
        .cloned()
        .or_else(|| req.query.get("t").cloned())
        .unwrap_or_default();
    host_ok(req) && constant_time_eq(t.as_bytes(), app.token.as_bytes())
}

fn body_json(req: &mut Req) -> Result<Value> {
    let len: u64 = req
        .headers
        .get("content-length")
        .and_then(|v| v.parse().ok())
        .unwrap_or(0);
    if len > MAX_BODY_JSON {
        return Err("body too large".into());
    }
    let mut buf = vec![0u8; len as usize];
    req.reader.read_exact(&mut buf)?;
    if buf.is_empty() {
        return Ok(json!({}));
    }
    Ok(serde_json::from_slice(&buf)?)
}

fn s<'a>(v: &'a Value, k: &str) -> &'a str {
    v[k].as_str().unwrap_or("").trim()
}

fn handle(app: &Arc<App>, mut req: Req, out: &mut TcpStream) {
    if req.method == "GET" && req.path == "/" {
        if !host_ok(&req) {
            return send(out, 403, "text/plain", "", b"forbidden");
        }
        return send(
            out,
            200,
            "text/html; charset=utf-8",
            "Content-Security-Policy: default-src 'self' 'unsafe-inline' data: blob:\r\n",
            UI.as_bytes(),
        );
    }
    if req.method == "GET" && (req.path == "/icon.png" || req.path == "/favicon.ico") {
        if !host_ok(&req) {
            return send(out, 403, "text/plain", "", b"forbidden");
        }
        return send(out, 200, "image/png", "", ICON);
    }
    if !authed(app, &req) {
        return json_out(out, 401, json!({"error": "unauthorized"}));
    }
    let res: Result<Option<Value>> = route(app, &mut req, out);
    match res {
        Ok(Some(v)) => json_out(out, 200, v),
        Ok(None) => {}
        Err(e) => json_out(out, 400, json!({"error": e.to_string()})),
    }
}

fn is_image(name: &str) -> bool {
    let l = name.to_ascii_lowercase();
    [".png", ".jpg", ".jpeg", ".gif", ".webp", ".heic", ".bmp"]
        .iter()
        .any(|e| l.ends_with(e))
}

fn new_job(app: &App, name: &str, peer: &str) -> u64 {
    let id = app.next_job.fetch_add(1, Ordering::SeqCst);
    app.jobs
        .lock()
        .unwrap()
        .push(json!({"id": id, "name": name, "peer": peer, "status": "running", "message": ""}));
    id
}

fn finish_job(app: &App, id: u64, ok: bool, msg: String) {
    for j in app.jobs.lock().unwrap().iter_mut() {
        if j["id"] == id {
            j["status"] = json!(if ok { "done" } else { "error" });
            j["message"] = json!(msg);
        }
    }
}

enum Target {
    File(PathBuf, bool),
    Folder(PathBuf),
    Text(String),
    /// Clipboard slot: pasted text, sent as PayloadKind::Clipboard.
    ClipboardText(String),
    /// Clipboard slot: pasted image/file bytes + mime type.
    ClipboardFile(PathBuf, String),
}

fn spawn_send(app: &Arc<App>, peer: String, name: String, target: Target) -> u64 {
    let id = new_job(app, &name, &peer);
    let app = app.clone();
    std::thread::spawn(move || {
        let r: Result<String> = (|| {
            let opts = SendOptions::default();
            if let Some(ep) = peer.strip_prefix("ls:") {
                // LocalSend-compatible device (no pairing needed)
                let addr: SocketAddr = ep.parse()?;
                match &target {
                    Target::File(p, _) => { app.node.localsend_send_files(addr, std::slice::from_ref(p), None, true)?; }
                    Target::Text(t) | Target::ClipboardText(t) => app.node.localsend_send_text(addr, t, None, true)?,
                    Target::ClipboardFile(p, _) => { app.node.localsend_send_files(addr, std::slice::from_ref(p), None, true)?; }
                    Target::Folder(_) => return Err("folders are not supported for LocalSend devices; send files or use a paired device".into()),
                }
                return Ok("sent (LocalSend)".into());
            }
            match &target {
                Target::File(p, img) => {
                    let r = app.node.send_file(
                        &peer,
                        p,
                        if *img {
                            PayloadKind::Image
                        } else {
                            PayloadKind::File
                        },
                        opts,
                    )?;
                    Ok(if r.resumed_chunks > 0 {
                        format!(
                            "{:.1} MB/s · resumed {} chunks",
                            r.throughput_bytes_per_sec / 1e6,
                            r.resumed_chunks
                        )
                    } else {
                        format!("{:.1} MB/s", r.throughput_bytes_per_sec / 1e6)
                    })
                }
                Target::Text(t) => {
                    app.node.send_text(&peer, t, opts)?;
                    Ok("sent".into())
                }
                Target::ClipboardText(t) => {
                    app.node.send_clipboard(
                        &peer,
                        t.clone().into_bytes(),
                        "text/plain; charset=utf-8",
                        opts,
                    )?;
                    Ok("sent".into())
                }
                Target::ClipboardFile(p, mime) => {
                    let bytes = fs::read(p)?;
                    app.node.send_clipboard(&peer, bytes, mime, opts)?;
                    Ok("sent".into())
                }
                Target::Folder(p) => {
                    let r = app.node.send_folder(&peer, p, opts)?;
                    Ok(format!("{} files", r.total_files))
                }
            }
        })();
        if let Target::File(p, _) | Target::ClipboardFile(p, _) = &target {
            if p.starts_with(app.data_dir.join("outgoing")) {
                let _ = fs::remove_file(p);
            }
        }
        match r {
            Ok(m) => finish_job(&app, id, true, m),
            Err(e) => finish_job(&app, id, false, e.to_string()),
        }
    });
    id
}

/// Stream the request body to `dir/<safe name>`.
fn save_upload(req: &mut Req, dir: &Path, name: &str) -> Result<PathBuf> {
    let len: u64 = req
        .headers
        .get("content-length")
        .and_then(|v| v.parse().ok())
        .ok_or("length required")?;
    fs::create_dir_all(dir)?;
    let mut path = dir.join(sanitize_filename(name));
    if path.exists() {
        let stem = path
            .file_stem()
            .map(|s| s.to_string_lossy().into_owned())
            .unwrap_or_default();
        let ext = path
            .extension()
            .map(|s| format!(".{}", s.to_string_lossy()))
            .unwrap_or_default();
        path = dir.join(format!(
            "{stem}-{}{ext}",
            continuum_send_core::util::random_hex(3)
        ));
    }
    let mut f = File::create(&path)?;
    let mut left = len;
    let mut buf = vec![0u8; 1 << 20];
    while left > 0 {
        let want = left.min(buf.len() as u64) as usize;
        let n = req.reader.read(&mut buf[..want])?;
        if n == 0 {
            return Err("upload interrupted".into());
        }
        f.write_all(&buf[..n])?;
        left -= n as u64;
    }
    f.sync_all()?;
    Ok(path)
}

fn list_inbox(root: &Path) -> Vec<Value> {
    let mut v = Vec::new();
    fn rec(root: &Path, dir: &Path, depth: usize, v: &mut Vec<Value>) {
        let Ok(rd) = fs::read_dir(dir) else { return };
        for e in rd.flatten() {
            let p = e.path();
            let Ok(m) = e.metadata() else { continue };
            if m.is_dir() {
                if depth < 4 {
                    rec(root, &p, depth + 1, v);
                }
                continue;
            }
            let rel = p
                .strip_prefix(root)
                .unwrap_or(&p)
                .to_string_lossy()
                .replace('\\', "/");
            if rel.contains(".part") && rel.contains(".infinity-tmp") {
                continue;
            }
            let mt = m
                .modified()
                .ok()
                .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                .map(|d| d.as_secs())
                .unwrap_or(0);
            v.push(json!({"path": rel, "size": m.len(), "modified": mt}));
        }
    }
    rec(root, root, 0, &mut v);
    v.sort_by(|a, b| b["modified"].as_u64().cmp(&a["modified"].as_u64()));
    v.truncate(200);
    v
}

fn my_ips() -> Vec<String> {
    let mut v = Vec::new();
    for i in continuum_send_core::discovery::list_interfaces() {
        if let std::net::IpAddr::V4(ip) = i.addr {
            if !ip.is_loopback() {
                v.push(ip.to_string());
            }
        }
    }
    v
}

fn open_path(p: &Path) {
    #[cfg(target_os = "macos")]
    let c = "open";
    #[cfg(windows)]
    let c = "explorer";
    #[cfg(all(not(target_os = "macos"), not(windows)))]
    let c = "xdg-open";
    let _ = std::process::Command::new(c).arg(p).spawn();
}

fn route(app: &Arc<App>, req: &mut Req, out: &mut TcpStream) -> Result<Option<Value>> {
    let node = &app.node;
    match (req.method.as_str(), req.path.as_str()) {
        ("GET", "/api/state") => {
            let info = node.info();
            Ok(Some(json!({
                "version": env!("CARGO_PKG_VERSION"),
                "device": info,
                "devices": node.devices(),
                "ips": my_ips(),
                "inbox": list_inbox(&app.inbox.lock().unwrap()),
                "inboxPath": app.inbox.lock().unwrap().to_string_lossy(),
                "webdrop": node.webdrop_status(),
                "sas": node.last_pairing_sas(),
                "pairCode": *app.pair_code.lock().unwrap(),
                "jobs": *app.jobs.lock().unwrap(),
                "drives": usb::drives(),
                "localsend": node.accept_localsend(),
                "settings": *app.settings.lock().unwrap(),
                "diagnostics": node.diagnostics(),
            })))
        }
        ("POST", "/api/refresh") => {
            let r = node.refresh(Duration::from_millis(1800))?;
            Ok(Some(
                json!({"found": r.devices.len(), "diagnostics": r.diagnostics}),
            ))
        }
        ("POST", "/api/addpeer") => {
            let b = body_json(req)?;
            let ip = s(&b, "ip").parse()?;
            let o = node.add_peer_by_ip(ip, b["port"].as_u64().map(|p| p as u16))?;
            Ok(Some(json!({"observed": o})))
        }
        ("POST", "/api/paircode") => {
            let b = body_json(req)?;
            let code = if b["off"].as_bool() == Some(true) {
                None
            } else {
                let n =
                    u32::from_str_radix(&continuum_send_core::util::random_hex(3), 16)? % 1_000_000;
                Some(format!("{n:06}"))
            };
            node.set_pair_code(code.clone());
            *app.pair_code.lock().unwrap() = code.clone();
            Ok(Some(json!({"code": code})))
        }
        ("POST", "/api/pair") => {
            let b = body_json(req)?;
            let peer: SocketAddr = s(&b, "peer").parse()?;
            let o = node.pair_with_sas(peer, s(&b, "code"))?;
            Ok(Some(
                json!({"sas": o.sas_code, "alias": o.known.info.alias}),
            ))
        }
        ("POST", "/api/sendtext") => {
            let b = body_json(req)?;
            let id = spawn_send(
                app,
                s(&b, "peer").to_string(),
                "text".into(),
                Target::Text(s(&b, "text").to_string()),
            );
            Ok(Some(json!({"job": id})))
        }
        ("POST", "/api/sendclipboard") => {
            let b = body_json(req)?;
            let id = spawn_send(
                app,
                s(&b, "peer").to_string(),
                "clipboard".into(),
                Target::ClipboardText(s(&b, "text").to_string()),
            );
            Ok(Some(json!({"job": id})))
        }
        ("POST", "/api/sendpath") => {
            let b = body_json(req)?;
            let p = PathBuf::from(s(&b, "path"));
            let name = p
                .file_name()
                .map(|n| n.to_string_lossy().into_owned())
                .unwrap_or_default();
            let t = if p.is_dir() {
                Target::Folder(p)
            } else if p.is_file() {
                let i = is_image(&name);
                Target::File(p, i)
            } else {
                return Err("path not found".into());
            };
            Ok(Some(
                json!({"job": spawn_send(app, s(&b, "peer").to_string(), name, t)}),
            ))
        }
        ("POST", "/api/upload") => {
            let name = req
                .query
                .get("name")
                .cloned()
                .unwrap_or_else(|| "file.bin".into());
            let peer = req.query.get("peer").cloned().unwrap_or_default();
            // Slot kind from the UI: images / files / clipboard are first-class.
            let kind = req.query.get("kind").cloned().unwrap_or_default();
            let path = save_upload(req, &app.data_dir.join("outgoing"), &name)?;
            let target = if kind == "clipboard" {
                let mime = req.query.get("mime").cloned().unwrap_or_else(|| {
                    if name.to_ascii_lowercase().ends_with(".png") {
                        "image/png".into()
                    } else {
                        "application/octet-stream".into()
                    }
                });
                Target::ClipboardFile(path, mime)
            } else {
                Target::File(path, kind == "image" || is_image(&name))
            };
            Ok(Some(json!({"job": spawn_send(app, peer, name, target)})))
        }
        ("POST", "/api/stage") => {
            let name = req
                .query
                .get("name")
                .cloned()
                .unwrap_or_else(|| "file.bin".into());
            let p = save_upload(req, &app.data_dir.join("stage"), &name)?;
            Ok(Some(
                json!({"staged": p.file_name().map(|n| n.to_string_lossy().into_owned())}),
            ))
        }
        ("POST", "/api/webdrop") => {
            let b = body_json(req)?;
            if s(&b, "action") == "stop" {
                node.webdrop_stop();
                return Ok(Some(json!({"stopped": true})));
            }
            let ttl = b["ttlMinutes"].as_u64().unwrap_or(15).clamp(1, 240) * 60;
            let share = s(&b, "sharePath");
            let shared = if share.is_empty() {
                vec![]
            } else {
                let p = PathBuf::from(share);
                if !p.is_file() {
                    return Err("shared file not found".into());
                }
                vec![p]
            };
            let info = node.webdrop_start(shared, Duration::from_secs(ttl), 0)?;
            Ok(Some(json!(info)))
        }
        ("POST", "/api/usb/export") => {
            let b = body_json(req)?;
            let dest = PathBuf::from(s(&b, "dest"));
            let mut items: Vec<PathBuf> = b["paths"]
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(|v| v.as_str())
                .map(|p| PathBuf::from(p.trim()))
                .filter(|p| !p.as_os_str().is_empty())
                .collect();
            let stage = app.data_dir.join("stage");
            let staged = b["useStaged"].as_bool() == Some(true);
            if staged {
                if let Ok(rd) = fs::read_dir(&stage) {
                    for e in rd.flatten() {
                        items.push(e.path());
                    }
                }
            }
            let alias = node.info().alias;
            let r = usb::export(&dest, &items, &alias, b["withApp"].as_bool() == Some(true))?;
            if staged {
                let _ = fs::remove_dir_all(&stage);
            }
            Ok(Some(r))
        }
        ("POST", "/api/usb/import") => {
            let b = body_json(req)?;
            Ok(Some(usb::import(
                Path::new(s(&b, "src")),
                &app.inbox.lock().unwrap().clone(),
                b["force"].as_bool() == Some(true),
            )?))
        }
        ("POST", "/api/settings") => {
            let b = body_json(req)?;
            let mut next: Settings = serde_json::from_value(b.clone())
                .unwrap_or_else(|_| app.settings.lock().unwrap().clone());
            // Partial updates keep unspecified fields.
            {
                let cur = app.settings.lock().unwrap();
                if b.get("theme").is_none() {
                    next.theme = cur.theme.clone();
                }
                if b.get("language").is_none() {
                    next.language = cur.language.clone();
                }
                if b.get("alias").is_none() {
                    next.alias = cur.alias.clone();
                }
                if b.get("inbox").is_none() {
                    next.inbox = cur.inbox.clone();
                }
                if b.get("localsend").is_none() {
                    next.localsend = cur.localsend;
                }
            }
            next.sanitize();
            // Apply live to the running node first; only persist on success.
            if let Some(alias) = &next.alias {
                if *alias != node.alias() {
                    node.set_alias(alias)?;
                }
            }
            if let Some(inbox) = next.inbox_path() {
                if inbox != node.inbox() {
                    node.set_inbox(&inbox)?;
                    *app.inbox.lock().unwrap() = inbox;
                }
            }
            node.set_accept_localsend(next.localsend);
            next.save(&app.data_dir)?;
            *app.settings.lock().unwrap() = next.clone();
            Ok(Some(json!({"settings": next, "alias": node.alias(),
                           "inboxPath": node.inbox().to_string_lossy(),
                           "localsend": node.accept_localsend()})))
        }
        ("GET", "/api/dirs") => {
            let raw = req.query.get("path").cloned().unwrap_or_default();
            let base = if raw.trim().is_empty() {
                app.inbox.lock().unwrap().clone()
            } else {
                PathBuf::from(raw.trim())
            };
            let base = if base.is_dir() {
                base
            } else {
                base.parent().map(|p| p.to_path_buf()).unwrap_or(base)
            };
            let mut dirs: Vec<Value> = Vec::new();
            if let Ok(rd) = fs::read_dir(&base) {
                let mut names: Vec<(String, PathBuf)> = rd
                    .flatten()
                    .filter(|e| e.path().is_dir())
                    .map(|e| (e.file_name().to_string_lossy().into_owned(), e.path()))
                    .collect();
                names.sort_by_key(|a| a.0.to_lowercase());
                for (name, path) in names.into_iter().take(300) {
                    dirs.push(json!({"name": name, "path": path.to_string_lossy()}));
                }
            }
            let home = std::env::var_os("HOME")
                .or_else(|| std::env::var_os("USERPROFILE"))
                .map(PathBuf::from);
            let mut shortcuts = Vec::new();
            if let Some(h) = &home {
                shortcuts.push(json!({"name": "Home", "path": h.to_string_lossy()}));
                let dl = h.join("Downloads");
                if dl.is_dir() {
                    shortcuts.push(json!({"name": "Downloads", "path": dl.to_string_lossy()}));
                }
                let doc = h.join("Documents");
                if doc.is_dir() {
                    shortcuts.push(json!({"name": "Documents", "path": doc.to_string_lossy()}));
                }
            }
            for d in usb::drives() {
                shortcuts.push(json!({"name": d, "path": d}));
            }
            Ok(Some(json!({
                "path": base.to_string_lossy(),
                "parent": base.parent().map(|p| p.to_string_lossy().into_owned()),
                "dirs": dirs,
                "shortcuts": shortcuts,
            })))
        }
        ("POST", "/api/openinbox") => {
            open_path(&app.inbox.lock().unwrap().clone());
            Ok(Some(json!({"ok": true})))
        }
        ("POST", "/api/clearjobs") => {
            app.jobs
                .lock()
                .unwrap()
                .retain(|j| j["status"] == "running");
            Ok(Some(json!({})))
        }
        ("GET", "/dl") => {
            let rel = sanitize_relative_path(req.query.get("p").map(|s| s.as_str()).unwrap_or(""))
                .ok_or("bad path")?;
            let path = app.inbox.lock().unwrap().join(&rel);
            let mut f = File::open(&path)?;
            let len = f.metadata()?.len();
            let name = path
                .file_name()
                .map(|n| n.to_string_lossy().replace('"', "_"))
                .unwrap_or_default();
            let head = format!("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: {len}\r\nContent-Disposition: attachment; filename=\"{name}\"\r\nConnection: close\r\n\r\n");
            out.write_all(head.as_bytes())?;
            std::io::copy(&mut f, out)?;
            Ok(None)
        }
        _ => {
            json_out(out, 404, json!({"error": "not found"}));
            Ok(None)
        }
    }
}

#[allow(dead_code)]
fn _unused(_: Instant) {}
