//! Infinity — send and receive anything between any devices.
//! One executable. Opens a local web UI (any language, any browser).
//! Paths: LAN (paired, encrypted, resumable) · LocalSend compatible ·
//! browser-only devices via WebDrop QR · USB drive bundles (no network).

// Windows: GUI subsystem — double-click must not open a black console
// window. Startup failures are reported via log file + message box
// (see report_fatal), never silently.
#![cfg_attr(windows, windows_subsystem = "windows")]

mod settings;
mod usb;
mod web;

use continuum_send_core::{Node, NodeConfig};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, TcpListener};
use std::path::PathBuf;
use std::sync::atomic::AtomicU64;
use std::sync::{Arc, Mutex};

type Result<T> = std::result::Result<T, Box<dyn std::error::Error + Send + Sync>>;

fn flag(args: &[String], name: &str) -> Option<String> {
    let key = format!("--{name}");
    args.iter()
        .position(|a| *a == key)
        .and_then(|i| args.get(i + 1).cloned())
}

fn home() -> PathBuf {
    std::env::var_os("HOME")
        .or_else(|| std::env::var_os("USERPROFILE"))
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("."))
}

fn open_browser(url: &str) {
    #[cfg(target_os = "macos")]
    let r = std::process::Command::new("open").arg(url).spawn();
    #[cfg(windows)]
    let r = std::process::Command::new("cmd")
        .args(["/C", "start", "", url])
        .spawn();
    #[cfg(all(not(target_os = "macos"), not(windows)))]
    let r = std::process::Command::new("xdg-open").arg(url).spawn();
    let _ = r;
}

const HELP: &str = "infinity [--alias NAME] [--data-dir DIR] [--inbox DIR] [--port 53317] [--ui-port N] [--localsend] [--no-open]\n\
Opens the ∞ UI in your browser. --localsend lets LocalSend apps send to you without pairing.";

/// Show a native Windows message box (no console exists to print to).
#[cfg(windows)]
fn message_box(text: &str) {
    #[link(name = "user32")]
    extern "system" {
        fn MessageBoxW(
            hwnd: *mut std::ffi::c_void,
            text: *const u16,
            caption: *const u16,
            kind: u32,
        ) -> i32;
    }
    let wide = |s: &str| {
        s.encode_utf16()
            .chain(std::iter::once(0))
            .collect::<Vec<u16>>()
    };
    let (t, c) = (wide(text), wide("∞"));
    // MB_OK | MB_ICONERROR
    unsafe { MessageBoxW(std::ptr::null_mut(), t.as_ptr(), c.as_ptr(), 0x0000_0010) };
}

/// A startup failure must never be silent: log it next to the exe and in
/// the data dir, and on Windows also show it in a message box.
fn report_fatal(msg: &str) {
    eprintln!("{msg}");
    let line = format!("∞ failed to start / فشل بدء التشغيل:\n{msg}\n");
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            let _ = std::fs::write(dir.join("infinity-error.log"), &line);
        }
    }
    let data_dir = home().join(".infinity");
    let _ = std::fs::create_dir_all(&data_dir);
    let _ = std::fs::write(data_dir.join("infinity-error.log"), &line);
    #[cfg(windows)]
    message_box(&format!(
        "فشل بدء تشغيل ∞:\n{msg}\n\n∞ failed to start. Details were written to infinity-error.log next to the program."
    ));
}

fn main() {
    if let Err(e) = run() {
        report_fatal(&e.to_string());
        std::process::exit(1);
    }
}

fn run() -> Result<()> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    if args.iter().any(|a| a == "--help" || a == "-h") {
        println!("{HELP}");
        #[cfg(windows)]
        message_box(HELP);
        return Ok(());
    }
    let data_dir = flag(&args, "data-dir")
        .map(PathBuf::from)
        .unwrap_or_else(|| home().join(".infinity"));
    // Persisted settings are the defaults; explicit CLI flags override
    // them for this run and are written back so the UI stays truthful.
    let mut settings = settings::Settings::load(&data_dir);
    if let Some(a) = flag(&args, "alias") {
        settings.alias = Some(a);
    }
    if let Some(i) = flag(&args, "inbox") {
        settings.inbox = Some(i);
    }
    if args.iter().any(|a| a == "--localsend") {
        settings.localsend = true;
    }
    settings.sanitize();
    let alias = settings.alias.clone().unwrap_or_else(|| {
        std::env::var("HOSTNAME")
            .or_else(|_| std::env::var("COMPUTERNAME"))
            .unwrap_or_else(|_| "∞".into())
    });
    let inbox = settings.inbox_path().unwrap_or_else(|| {
        let d = home().join("Downloads");
        if d.is_dir() {
            d.join("Infinity")
        } else {
            data_dir.join("inbox")
        }
    });
    settings.alias = Some(alias.clone());
    settings.inbox = Some(inbox.to_string_lossy().into_owned());
    let localsend = settings.localsend;
    let port: u16 = flag(&args, "port")
        .and_then(|p| p.parse().ok())
        .unwrap_or(53317);

    let open = |p: u16| -> Result<Arc<Node>> {
        let mut c = NodeConfig::new(data_dir.clone(), alias.clone());
        c.tcp_port = p;
        c.inbox = inbox.clone();
        c.accept_localsend = localsend;
        let n = Node::open(c)?;
        n.start()?;
        Ok(n)
    };
    let node = match open(port) {
        Ok(n) => n,
        Err(e) => {
            eprintln!("port {port} unavailable ({e}); using a free port");
            open(0)?
        }
    };

    let ui_port: u16 = flag(&args, "ui-port")
        .and_then(|p| p.parse().ok())
        .unwrap_or(0);
    let listener = TcpListener::bind(SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), ui_port))?;
    let ui_port = listener.local_addr()?.port();
    let token = continuum_send_core::util::random_hex(16);
    // Identity file may carry an older alias; settings win.
    if node.alias() != alias {
        node.set_alias(&alias)?;
    }
    let _ = settings.save(&data_dir);
    let app = Arc::new(web::App {
        node,
        token: token.clone(),
        inbox: Mutex::new(inbox),
        data_dir,
        settings: Mutex::new(settings),
        jobs: Mutex::new(vec![]),
        next_job: AtomicU64::new(1),
        pair_code: Mutex::new(None),
    });
    let url = format!("http://127.0.0.1:{ui_port}/?t={token}");
    println!(
        "∞\nOpen: {url}\nReceived files: {}",
        app.inbox.lock().unwrap().display()
    );
    if !args.iter().any(|a| a == "--no-open") {
        open_browser(&url);
    }
    web::serve(app, listener);
    Ok(())
}
