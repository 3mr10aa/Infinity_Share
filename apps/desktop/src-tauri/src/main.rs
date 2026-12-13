#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use continuum_send_core::{DeviceListEntry, Node, NodeConfig, PayloadKind, SendOptions};
use serde::Serialize;
use std::path::PathBuf;
use std::sync::Arc;
use tauri::State;

struct AppState {
    node: Arc<Node>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct IdentityView {
    alias: String,
    device_id: String,
    tcp_port: u16,
    inbox: String,
}

fn data_dir() -> PathBuf {
    if let Ok(dir) = std::env::var("CONTINUUM_SHARE_DATA_DIR") {
        return PathBuf::from(dir);
    }
    #[cfg(windows)]
    {
        if let Ok(appdata) = std::env::var("APPDATA") {
            return PathBuf::from(appdata).join("continuum-share");
        }
    }
    let home = std::env::var("HOME").unwrap_or_else(|_| ".".into());
    PathBuf::from(home).join(".local/share/continuum-share")
}

#[tauri::command]
fn identity(state: State<'_, AppState>) -> IdentityView {
    let info = state.node.info();
    IdentityView {
        alias: info.alias,
        device_id: info.device_id,
        tcp_port: state.node.tcp_port(),
        inbox: data_dir().join("inbox").display().to_string(),
    }
}

#[tauri::command]
fn devices(state: State<'_, AppState>) -> Vec<DeviceListEntry> {
    state.node.devices()
}

#[tauri::command]
async fn refresh(state: State<'_, AppState>) -> Result<serde_json::Value, String> {
    let node = state.node.clone();
    tauri::async_runtime::spawn_blocking(move || {
        let report = node.refresh(std::time::Duration::from_millis(1800)).expect("refresh");
        serde_json::json!({
            "devices": node.devices(),
            "diagnostics": report.diagnostics,
            "observed": report.devices.len(),
        })
    })
    .await
    .map_err(|e| e.to_string())
}

#[tauri::command]
async fn pair(state: State<'_, AppState>, peer: String, code: String) -> Result<serde_json::Value, String> {
    let node = state.node.clone();
    tauri::async_runtime::spawn_blocking(move || {
        let addr = peer.parse().map_err(|e| format!("invalid peer address: {e}"))?;
        let outcome = node.pair_with_sas(addr, &code).map_err(|e| e.to_string())?;
        Ok::<_, String>(serde_json::json!({
            "paired": true,
            "sasCode": outcome.sas_code,
            "device": outcome.known.info,
        }))
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
fn set_pair_code(state: State<'_, AppState>, code: Option<String>) {
    state.node.set_pair_code(code.filter(|c| !c.trim().is_empty()));
}

#[tauri::command]
async fn send_file(state: State<'_, AppState>, peer: String, path: String, kind: String) -> Result<serde_json::Value, String> {
    let node = state.node.clone();
    tauri::async_runtime::spawn_blocking(move || {
        let kind = if kind == "image" { PayloadKind::Image } else { PayloadKind::File };
        let receipt = node
            .send_file(&peer, PathBuf::from(path).as_path(), kind, SendOptions::default())
            .map_err(|e| e.to_string())?;
        serde_json::to_value(receipt).map_err(|e| e.to_string())
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
async fn send_text(state: State<'_, AppState>, peer: String, text: String) -> Result<serde_json::Value, String> {
    let node = state.node.clone();
    tauri::async_runtime::spawn_blocking(move || {
        let receipt = node.send_text(&peer, &text, SendOptions::default()).map_err(|e| e.to_string())?;
        serde_json::to_value(receipt).map_err(|e| e.to_string())
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
async fn send_clipboard(state: State<'_, AppState>, peer: String, text: String) -> Result<serde_json::Value, String> {
    let node = state.node.clone();
    tauri::async_runtime::spawn_blocking(move || {
        let receipt = node
            .send_clipboard(&peer, text.into_bytes(), "text/plain; charset=utf-8", SendOptions::default())
            .map_err(|e| e.to_string())?;
        serde_json::to_value(receipt).map_err(|e| e.to_string())
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
async fn send_folder(state: State<'_, AppState>, peer: String, path: String) -> Result<serde_json::Value, String> {
    let node = state.node.clone();
    tauri::async_runtime::spawn_blocking(move || {
        let receipt = node
            .send_folder(&peer, PathBuf::from(path).as_path(), SendOptions::default())
            .map_err(|e| e.to_string())?;
        serde_json::to_value(receipt).map_err(|e| e.to_string())
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
async fn add_peer(state: State<'_, AppState>, ip: String) -> Result<serde_json::Value, String> {
    let node = state.node.clone();
    tauri::async_runtime::spawn_blocking(move || {
        let ip = ip.parse().map_err(|e| format!("invalid IP: {e}"))?;
        let observed = node.add_peer_by_ip(ip, None).map_err(|e| e.to_string())?;
        serde_json::to_value(observed).map_err(|e| e.to_string())
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
fn webdrop_start(state: State<'_, AppState>) -> Result<serde_json::Value, String> {
    let info = state
        .node
        .webdrop_start(Vec::new(), std::time::Duration::from_secs(900), 0)
        .map_err(|e| e.to_string())?;
    serde_json::to_value(info).map_err(|e| e.to_string())
}

#[tauri::command]
fn webdrop_stop(state: State<'_, AppState>) {
    state.node.webdrop_stop();
}

#[tauri::command]
fn pairing_sas(state: State<'_, AppState>) -> serde_json::Value {
    serde_json::to_value(state.node.last_pairing_sas()).unwrap_or(serde_json::Value::Null)
}

fn main() {
    let mut config = NodeConfig::new(data_dir(), default_alias());
    config.accept_localsend = true;
    let node = Node::open(config).expect("open node");
    node.start().expect("start node");
    let state = AppState { node };

    tauri::Builder::default()
        .manage(state)
        .invoke_handler(tauri::generate_handler![
            identity,
            devices,
            refresh,
            pair,
            set_pair_code,
            send_file,
            send_text,
            send_clipboard,
            send_folder,
            add_peer,
            webdrop_start,
            webdrop_stop,
            pairing_sas
        ])
        .run(tauri::generate_context!())
        .expect("run app");
}

fn default_alias() -> String {
    std::env::var("COMPUTERNAME")
        .or_else(|_| std::env::var("HOSTNAME"))
        .unwrap_or_else(|_| "هذا الجهاز".into())
}
