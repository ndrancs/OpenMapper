use std::{fs, path::Path, sync::Arc};
use serde::Serialize;
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpListener, TcpStream},
    sync::{mpsc, Mutex},
};

use crate::config::{app_path_for_mode, global_path_for_mode, InputMode, ProfileConfig};

#[derive(Debug, Clone, Serialize)]
pub struct LastInputInfo {
    pub name: String,
    pub seq: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct CursorStatus {
    pub active: bool,
    pub active_layer: usize,
    pub x: f32,
    pub y: f32,
    pub mode: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct ApiStatus {
    pub pkg: String,
    pub profile_path: String,
    pub input_mode: String,
    pub active_layer: usize,
    pub width: i32,
    pub height: i32,
    pub orientation: u8,
    pub grab: bool,
    pub editor_mode: bool,
    pub devices: Vec<String>,
}

pub struct ApiState {
    pub status: ApiStatus,
    pub cursor: CursorStatus,
    pub profile: ProfileConfig,
    pub last_input: LastInputInfo,
}

#[derive(Debug)]
pub enum ApiCommand {
    ApplyProfile { cfg: ProfileConfig, save_path: String },
    DeleteProfile { save_path: String },
    SetEditorMode(bool),
    SetGrab(bool),
    SetInputMode(InputMode),
}

pub fn spawn_http_server(
    state: Arc<Mutex<ApiState>>,
    cmd_tx: mpsc::UnboundedSender<ApiCommand>,
) {
    tokio::spawn(async move {
        let listener = match TcpListener::bind("127.0.0.1:28420").await {
            Ok(l) => {
                println!("[api] Control HTTP API listening on http://127.0.0.1:28420");
                l
            }
            Err(e) => {
                println!("[api] Failed to bind 127.0.0.1:28420: {e}");
                return;
            }
        };
        loop {
            if let Ok((stream, _)) = listener.accept().await {
                let state = state.clone();
                let cmd_tx = cmd_tx.clone();
                tokio::spawn(async move { let _ = handle_conn(stream, state, cmd_tx).await; });
            }
        }
    });
}

fn query_param(query: &str, key: &str) -> Option<String> {
    let needle = format!("{key}=");
    for part in query.split("&") {
        if let Some(val) = part.strip_prefix(&needle) {
            let clean = val.trim();
            if !clean.is_empty() && !clean.contains("..") && !clean.contains("/") {
                return Some(clean.to_string());
            }
        }
    }
    None
}

async fn handle_conn(
    mut stream: TcpStream,
    state: Arc<Mutex<ApiState>>,
    cmd_tx: mpsc::UnboundedSender<ApiCommand>,
) -> anyhow::Result<()> {
    let mut buf = Vec::with_capacity(4096);
    let mut tmp = [0u8; 4096];
    let header_end;
    loop {
        let n = stream.read(&mut tmp).await?;
        if n == 0 { return Ok(()); }
        buf.extend_from_slice(&tmp[..n]);
        if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") { header_end = pos + 4; break; }
        if buf.len() > 65536 { return Ok(()); }
    }

    let head_str = String::from_utf8_lossy(&buf[..header_end]).into_owned();
    let mut lines = head_str.lines();
    let req_line = lines.next().unwrap_or("");
    let mut parts = req_line.split_whitespace();
    let method = parts.next().unwrap_or("GET");
    let full_path = parts.next().unwrap_or("/");

    let mut content_len: usize = 0;
    for l in lines {
        if let Some((k, v)) = l.split_once(":") {
            if k.eq_ignore_ascii_case("content-length") { content_len = v.trim().parse().unwrap_or(0); }
        }
    }
    while buf.len() < header_end + content_len {
        let n = stream.read(&mut tmp).await?;
        if n == 0 { break; }
        buf.extend_from_slice(&tmp[..n]);
    }
    let body = &buf[header_end..(header_end + content_len).min(buf.len())];
    let (path, query) = full_path.split_once("?").unwrap_or((full_path, ""));

    let (code, resp_body) = match (method, path) {
        ("GET", "/status") => {
            let st = state.lock().await;
            (200, serde_json::to_string(&st.status)?)
        }
        ("GET", "/cursor") => {
            let st = state.lock().await;
            (200, serde_json::to_string(&st.cursor)?)
        }
        ("GET", "/profile") => {
            let st = state.lock().await;
            let active_mode = InputMode::from_str_opt(&st.status.input_mode);
            let mode = query_param(query, "mode").map(|m| InputMode::from_str_opt(&m)).unwrap_or(active_mode);
            let dir = st.profile.general.profiles_dir.clone();
            if let Some(pkg) = query_param(query, "pkg") {
                drop(st);
                let p = app_path_for_mode(&dir, mode, &pkg);
                let leg = format!("{dir}/{pkg}.toml");
                if Path::new(&p).exists() {
                    (200, serde_json::to_string(&ProfileConfig::load_or_default(&p)?)?)
                } else if mode == InputMode::Gamepad && Path::new(&leg).exists() {
                    (200, serde_json::to_string(&ProfileConfig::load_or_default(&leg)?)?)
                } else {
                    (404, "{\"error\":\"not found\"}".into())
                }
            } else if query_param(query, "mode").is_some() {
                drop(st);
                let gp = global_path_for_mode(mode);
                let mut c = ProfileConfig::load_or_default(&gp)?;
                c.general.input_mode = mode;
                (200, serde_json::to_string(&c)?)
            } else {
                (200, serde_json::to_string(&st.profile)?)
            }
        }
        ("GET", "/profiles_meta") => {
            let st = state.lock().await;
            let active_mode = InputMode::from_str_opt(&st.status.input_mode);
            let mode = query_param(query, "mode").map(|m| InputMode::from_str_opt(&m)).unwrap_or(active_mode);
            let dir = st.profile.general.profiles_dir.clone();
            drop(st);
            let mut seen = std::collections::HashSet::new();
            let mut items: Vec<serde_json::Value> = Vec::new();
            let dirs = if mode == InputMode::Gamepad {
                vec![format!("{dir}/{}", mode.as_str()), dir.clone()]
            } else {
                vec![format!("{dir}/{}", mode.as_str())]
            };
            for d in dirs {
                if let Ok(entries) = fs::read_dir(&d) {
                    for ent in entries.flatten() {
                        let p = ent.path();
                        if p.is_file() && p.extension().is_some_and(|e| e == "toml") {
                            if let Some(stem) = p.file_stem().and_then(|s| s.to_str()) {
                                let pkg = stem.to_string();
                                if seen.insert(pkg.clone()) {
                                    let (cname, desc) = ProfileConfig::load_or_default(p.to_str().unwrap_or(""))
                                        .map(|c| (c.name, c.description)).unwrap_or_default();
                                    items.push(serde_json::json!({"pkg": pkg, "name": cname, "description": desc}));
                                }
                            }
                        }
                    }
                }
            }
            items.sort_by(|a, b| a["pkg"].as_str().cmp(&b["pkg"].as_str()));
            (200, serde_json::to_string(&items)?)
        }
        ("GET", "/profiles") => {
            let st = state.lock().await;
            let active_mode = InputMode::from_str_opt(&st.status.input_mode);
            let mode = query_param(query, "mode").map(|m| InputMode::from_str_opt(&m)).unwrap_or(active_mode);
            let dir = st.profile.general.profiles_dir.clone();
            drop(st);
            let mut list = Vec::new();
            let mode_dir = format!("{dir}/{}", mode.as_str());
            if let Ok(entries) = fs::read_dir(&mode_dir) {
                for ent in entries.flatten() {
                    let p = ent.path();
                    if p.extension().is_some_and(|e| e == "toml") {
                        if let Some(stem) = p.file_stem().and_then(|s| s.to_str()) {
                            list.push(stem.to_string());
                        }
                    }
                }
            }
            // Подхватываем старые корневые .toml в режиме Геймпада
            if mode == InputMode::Gamepad {
                if let Ok(entries) = fs::read_dir(&dir) {
                    for ent in entries.flatten() {
                        let p = ent.path();
                        if p.is_file() && p.extension().is_some_and(|e| e == "toml") {
                            if let Some(stem) = p.file_stem().and_then(|s| s.to_str()) {
                                let s_str = stem.to_string();
                                if !list.contains(&s_str) { list.push(s_str); }
                            }
                        }
                    }
                }
            }
            list.sort();
            (200, serde_json::to_string(&list)?)
        }
        ("GET", "/last_input") => {
            let st = state.lock().await;
            (200, serde_json::to_string(&st.last_input)?)
        }
        ("POST", "/editor/on") => { let _ = cmd_tx.send(ApiCommand::SetEditorMode(true)); (200, "{\"ok\":true}".into()) }
        ("POST", "/editor/off") => { let _ = cmd_tx.send(ApiCommand::SetEditorMode(false)); (200, "{\"ok\":true}".into()) }
        ("POST", "/grab/on") => { let _ = cmd_tx.send(ApiCommand::SetGrab(true)); (200, "{\"ok\":true}".into()) }
        ("POST", "/grab/off") => { let _ = cmd_tx.send(ApiCommand::SetGrab(false)); (200, "{\"ok\":true}".into()) }
        ("POST", "/input_mode/gamepad") => { let _ = cmd_tx.send(ApiCommand::SetInputMode(InputMode::Gamepad)); (200, "{\"ok\":true}".into()) }
        ("POST", "/input_mode/kbm") => { let _ = cmd_tx.send(ApiCommand::SetInputMode(InputMode::Kbm)); (200, "{\"ok\":true}".into()) }
        ("POST", "/profile") => {
            let parsed = serde_json::from_slice::<ProfileConfig>(body).or_else(|ej| {
                let txt = String::from_utf8_lossy(body);
                toml::from_str::<ProfileConfig>(&txt).map_err(|et| format!("JSON: {ej} | TOML: {et}"))
            });
            match parsed {
                Ok(mut cfg) => {
                    let st = state.lock().await;
                    let active_mode = InputMode::from_str_opt(&st.status.input_mode);
                    let mode = query_param(query, "mode").map(|m| InputMode::from_str_opt(&m)).unwrap_or(active_mode);
                    cfg.general.input_mode = mode;
                    let save_path = if let Some(pkg) = query_param(query, "pkg") {
                        app_path_for_mode(&cfg.general.profiles_dir, mode, &pkg)
                    } else if query.contains("global=1") {
                        global_path_for_mode(mode)
                    } else {
                        st.status.profile_path.clone()
                    };
                    drop(st);
                    let _ = cmd_tx.send(ApiCommand::ApplyProfile { cfg, save_path });
                    (200, "{\"ok\":true}".into())
                }
                Err(e) => (400, format!("{{\"error\":\"{e}\"}}")),
            }
        }
        ("DELETE", "/profile") => {
            if let Some(pkg) = query_param(query, "pkg") {
                let st = state.lock().await;
                let active_mode = InputMode::from_str_opt(&st.status.input_mode);
                let mode = query_param(query, "mode").map(|m| InputMode::from_str_opt(&m)).unwrap_or(active_mode);
                let dir = st.profile.general.profiles_dir.clone();
                drop(st);
                let save_path = app_path_for_mode(&dir, mode, &pkg);
                if mode == InputMode::Gamepad {
                    let leg = format!("{dir}/{pkg}.toml");
                    if Path::new(&leg).exists() { let _ = fs::remove_file(&leg); }
                }
                let _ = cmd_tx.send(ApiCommand::DeleteProfile { save_path });
                (200, "{\"ok\":true}".into())
            } else {
                (400, "{\"error\":\"missing pkg\"}".into())
            }
        }
        _ => (404, "{\"error\":\"not found\"}".into()),
    };

    let status_text = if code == 200 { "OK" } else if code == 400 { "Bad Request" } else { "Not Found" };
    let resp = format!(
        "HTTP/1.1 {code} {status_text}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{resp_body}",
        resp_body.len()
    );
    stream.write_all(resp.as_bytes()).await?;
    Ok(())
}
