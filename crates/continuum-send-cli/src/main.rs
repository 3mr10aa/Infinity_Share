use continuum_send_core::{Node, NodeConfig, PayloadKind, SendOptions};
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::path::PathBuf;
use std::time::Duration;

type Result<T> = std::result::Result<T, Box<dyn std::error::Error + Send + Sync>>;

struct Args {
    command: String,
    flags: HashMap<String, Vec<String>>,
    positional: Vec<String>,
}

impl Args {
    fn parse() -> Result<Self> {
        let mut iter = std::env::args().skip(1);
        let command = iter.next().unwrap_or_else(|| "help".to_string());
        let mut flags: HashMap<String, Vec<String>> = HashMap::new();
        let mut positional = Vec::new();
        let mut rest: Vec<String> = iter.collect();
        let mut i = 0;
        while i < rest.len() {
            let arg = rest[i].clone();
            if let Some(flag) = arg.strip_prefix("--") {
                if let Some((name, value)) = flag.split_once('=') {
                    flags
                        .entry(name.to_string())
                        .or_default()
                        .push(value.to_string());
                } else if i + 1 < rest.len() && !rest[i + 1].starts_with("--") {
                    flags
                        .entry(flag.to_string())
                        .or_default()
                        .push(rest[i + 1].clone());
                    i += 1;
                } else {
                    flags
                        .entry(flag.to_string())
                        .or_default()
                        .push("true".to_string());
                }
            } else {
                positional.push(arg);
            }
            i += 1;
        }
        let _ = &mut rest;
        Ok(Self {
            command,
            flags,
            positional,
        })
    }

    fn flag(&self, name: &str) -> Option<&str> {
        self.flags
            .get(name)
            .and_then(|v| v.last())
            .map(|s| s.as_str())
    }

    fn has(&self, name: &str) -> bool {
        self.flags.contains_key(name)
    }
}

fn node_from_args(args: &Args) -> Result<std::sync::Arc<Node>> {
    let data_dir = PathBuf::from(args.flag("data-dir").unwrap_or(".continuum-share"));
    let alias = args.flag("alias").unwrap_or("CONTINUUM Share device");
    let mut config = NodeConfig::new(data_dir, alias);
    if let Some(port) = args.flag("port") {
        config.tcp_port = port.parse()?;
    }
    if let Some(bind) = args.flag("bind") {
        config.bind_addr = bind.parse::<IpAddr>()?;
    }
    if let Some(inbox) = args.flag("inbox") {
        config.inbox = PathBuf::from(inbox);
    }
    config.pair_code = args.flag("pair-code").map(|s| s.to_string());
    config.accept_localsend = args.has("accept-localsend");
    config.localsend_pin = args.flag("localsend-pin").map(|s| s.to_string());
    if let Some(values) = args.flags.get("discovery-port") {
        config.discovery_tcp_ports = values
            .iter()
            .map(|value| value.parse::<u16>())
            .collect::<std::result::Result<Vec<_>, _>>()?;
    }
    let node = Node::open(config)?;
    node.start()?;
    Ok(node)
}

fn print_json<T: serde::Serialize>(value: &T) -> Result<()> {
    println!("{}", serde_json::to_string_pretty(value)?);
    Ok(())
}

fn send_options(args: &Args) -> Result<SendOptions> {
    Ok(SendOptions {
        parallel_streams: args
            .flag("streams")
            .map(|s| s.parse())
            .transpose()?
            .unwrap_or(4),
        chunk_delay_ms: args
            .flag("chunk-delay-ms")
            .map(|s| s.parse())
            .transpose()?
            .unwrap_or(0),
        fail_after_chunks: args
            .flag("fail-after-chunks")
            .map(|s| s.parse())
            .transpose()?,
    })
}

fn usage() {
    println!(
        "CONTINUUM Share Phase 0 CLI\n\n\
USAGE:\n  continuum-share <command> [options]\n\n\
COMMANDS:\n\
  identity                 Show this device identity\n\
  serve                    Run receiver/discovery daemon\n\
  discover                 Refresh discovery and print devices + diagnostics\n\
  devices                  Print known + observed devices with presence\n\
  pair                     Pair with a peer: --peer IP:PORT --code CODE\n\
  send-file                Send file/image: --peer ID|IP:PORT --file PATH [--kind image|file]\n\
  send-text                Send text slot: --peer ID --text TEXT\n\
  send-clipboard           Send clipboard slot: --peer ID (--text TEXT | --file PATH) [--mime TYPE]\n\
  send-folder              Send folder recursively: --peer ID --folder PATH\n\
  webdrop                  Browser portal (explicit, token+expiry): [--share FILE ...] [--webdrop-port N] [--ttl-secs N]\n\
  add-peer                 Direct-IP probe: --ip ADDRESS [--peer-port N]\n\
  localsend-send           Send via LocalSend v2: --peer IP:PORT --file PATH [--pin PIN] [--http]\n\
  localsend-text           Send text via LocalSend v2 preview\n\
  diagnostics              Refresh and print discovery diagnostics only\n\n\
COMMON OPTIONS:\n\
  --data-dir DIR           Identity/store/inbox directory (default .continuum-share)\n\
  --alias NAME             Device display name\n\
  --port PORT              TCP port (default 53317)\n\
  --bind IP                Bind address (default 0.0.0.0)\n\
  --inbox DIR              Received-files directory\n\
  --pair-code CODE         Open one-time pairing with this code (serve)\n\
  --accept-localsend       Accept LocalSend v2 uploads (serve)\n\
  --localsend-pin PIN      Require this PIN for LocalSend uploads (serve)\n\
  --streams N              Parallel chunk streams (default 4)\n\
  --wait-ms N              Discovery wait time (default 2500)\n\
  --discovery-port PORT    TCP port to probe in subnet fallback (repeatable)\n\
  --peer-ip ADDRESS        Also probe this IP directly (discover/diagnostics)"
    );
}

fn main() -> Result<()> {
    let args = Args::parse()?;
    match args.command.as_str() {
        "help" | "--help" | "-h" => {
            usage();
            Ok(())
        }
        "identity" => {
            let node = node_from_args(&args)?;
            print_json(&serde_json::json!({
                "product": "CONTINUUM Share",
                "device": node.info(),
            }))
        }
        "serve" => {
            let node = node_from_args(&args)?;
            println!(
                "{}",
                serde_json::json!({
                    "event": "ready",
                    "product": "CONTINUUM Share",
                    "device": node.info(),
                    "pairingOpen": args.flag("pair-code").is_some(),
                    "acceptLocalSend": args.has("accept-localsend"),
                })
            );
            loop {
                std::thread::sleep(Duration::from_secs(3600));
            }
        }
        "discover" | "diagnostics" => {
            let node = node_from_args(&args)?;
            let wait_ms: u64 = args
                .flag("wait-ms")
                .map(|s| s.parse())
                .transpose()?
                .unwrap_or(2500);
            let mut direct = None;
            if let Some(ip) = args.flag("peer-ip") {
                let port = args
                    .flag("peer-port")
                    .map(|v| v.parse::<u16>())
                    .transpose()?;
                direct = Some(match node.add_peer_by_ip(ip.parse()?, port) {
                    Ok(observed) => serde_json::json!({"observed": observed}),
                    Err(error) => serde_json::json!({"error": error.to_string()}),
                });
            }
            let report = node.refresh(Duration::from_millis(wait_ms))?;
            if args.command == "diagnostics" {
                print_json(&report.diagnostics)
            } else {
                print_json(&serde_json::json!({
                    "devices": node.devices(),
                    "observed": report.devices,
                    "diagnostics": report.diagnostics,
                    "directIp": direct,
                }))
            }
        }
        "devices" => {
            let node = node_from_args(&args)?;
            let wait_ms: u64 = args
                .flag("wait-ms")
                .map(|s| s.parse())
                .transpose()?
                .unwrap_or(1200);
            let _ = node.refresh(Duration::from_millis(wait_ms))?;
            print_json(&node.devices())
        }
        "pair" => {
            let node = node_from_args(&args)?;
            let peer: SocketAddr = args
                .flag("peer")
                .ok_or("--peer IP:PORT is required")?
                .parse()?;
            let code = args.flag("code").ok_or("--code is required")?;
            let outcome = node.pair_with_sas(peer, code)?;
            print_json(&serde_json::json!({
                "paired": true,
                "sasCode": outcome.sas_code,
                "sasNote": "compare this 6-digit code with the code shown on the other device",
                "device": outcome.known.info,
                "endpoints": outcome.known.endpoints,
            }))
        }
        "send-file" => {
            let node = node_from_args(&args)?;
            let peer = args.flag("peer").ok_or("--peer is required")?;
            let file = args
                .flag("file")
                .map(|s| s.to_string())
                .or_else(|| args.positional.first().cloned())
                .ok_or("--file PATH is required")?;
            let kind = match args.flag("kind").unwrap_or("file") {
                "image" => PayloadKind::Image,
                "file" => PayloadKind::File,
                other => return Err(format!("unknown --kind {other}").into()),
            };
            let receipt = node.send_file(peer, &PathBuf::from(file), kind, send_options(&args)?)?;
            print_json(&receipt)
        }
        "send-text" => {
            let node = node_from_args(&args)?;
            let peer = args.flag("peer").ok_or("--peer is required")?;
            let text = args
                .flag("text")
                .map(|s| s.to_string())
                .or_else(|| args.positional.first().cloned())
                .ok_or("--text TEXT is required")?;
            let receipt = node.send_text(peer, &text, send_options(&args)?)?;
            print_json(&receipt)
        }
        "send-clipboard" => {
            let node = node_from_args(&args)?;
            let peer = args.flag("peer").ok_or("--peer is required")?;
            let (bytes, mime) = if let Some(text) = args.flag("text") {
                (
                    text.as_bytes().to_vec(),
                    args.flag("mime")
                        .unwrap_or("text/plain; charset=utf-8")
                        .to_string(),
                )
            } else if let Some(file) = args.flag("file") {
                (
                    std::fs::read(file)?,
                    args.flag("mime").unwrap_or("image/png").to_string(),
                )
            } else {
                return Err("--text or --file is required".into());
            };
            let receipt = node.send_clipboard(peer, bytes, &mime, send_options(&args)?)?;
            print_json(&receipt)
        }
        "send-folder" => {
            let node = node_from_args(&args)?;
            let peer = args.flag("peer").ok_or("--peer is required")?;
            let folder = args
                .flag("folder")
                .map(|s| s.to_string())
                .or_else(|| args.positional.first().cloned())
                .ok_or("--folder PATH is required")?;
            let receipt = node.send_folder_with_progress(
                peer,
                &PathBuf::from(folder),
                send_options(&args)?,
                &mut |progress| {
                    eprintln!(
                        "{}",
                        serde_json::json!({"event": "folder-progress", "progress": progress})
                    );
                },
            )?;
            print_json(&receipt)
        }
        "add-peer" => {
            let node = node_from_args(&args)?;
            let ip: IpAddr = args.flag("ip").ok_or("--ip ADDRESS is required")?.parse()?;
            let port = args
                .flag("peer-port")
                .map(|v| v.parse::<u16>())
                .transpose()?;
            let observed = node.add_peer_by_ip(ip, port)?;
            print_json(&serde_json::json!({
                "observed": observed,
                "diagnostics": node.diagnostics(),
            }))
        }
        "webdrop" => {
            let node = node_from_args(&args)?;
            let shared: Vec<PathBuf> = args
                .flags
                .get("share")
                .cloned()
                .unwrap_or_default()
                .into_iter()
                .map(PathBuf::from)
                .collect();
            let ttl_secs: u64 = args
                .flag("ttl-secs")
                .map(|v| v.parse())
                .transpose()?
                .unwrap_or(900);
            let webdrop_port: u16 = args
                .flag("webdrop-port")
                .map(|v| v.parse())
                .transpose()?
                .unwrap_or(0);
            let info = node.webdrop_start(shared, Duration::from_secs(ttl_secs), webdrop_port)?;
            println!(
                "{}",
                serde_json::json!({
                    "event": "webdrop-ready",
                    "webdrop": info,
                    "note": "explicit token session; expires automatically; Ctrl+C stops",
                })
            );
            loop {
                std::thread::sleep(Duration::from_secs(3600));
            }
        }
        "localsend-send" => {
            let node = node_from_args(&args)?;
            let peer: SocketAddr = args
                .flag("peer")
                .ok_or("--peer IP:PORT is required")?
                .parse()?;
            let files: Vec<PathBuf> = args
                .flags
                .get("file")
                .cloned()
                .unwrap_or_default()
                .into_iter()
                .map(PathBuf::from)
                .collect();
            let sent =
                node.localsend_send_files(peer, &files, args.flag("pin"), !args.has("http"))?;
            print_json(&serde_json::json!({"sent": sent}))
        }
        "localsend-text" => {
            let node = node_from_args(&args)?;
            let peer: SocketAddr = args
                .flag("peer")
                .ok_or("--peer IP:PORT is required")?
                .parse()?;
            let text = args.flag("text").ok_or("--text is required")?;
            node.localsend_send_text(peer, text, args.flag("pin"), !args.has("http"))?;
            print_json(&serde_json::json!({"sent": true}))
        }
        other => {
            eprintln!("unknown command: {other}\n");
            usage();
            std::process::exit(2);
        }
    }
}

// Keep IpAddr/Ipv4Addr referenced for future bind defaults in docs builds.
#[allow(dead_code)]
fn _bind_default() -> IpAddr {
    IpAddr::V4(Ipv4Addr::UNSPECIFIED)
}
