mod api;
mod config;
mod cursor;
mod engine;
mod touch;

use std::{
    collections::{HashMap, HashSet},
    fs,
    env,
    path::{Path, PathBuf},
    process::Command,
    sync::{
        atomic::{AtomicU8, Ordering},
        Arc,
    },
    time::Duration,
};

use anyhow::Result;
use evdev::{AbsoluteAxisCode, BusType, Device, EventSummary, KeyCode, PropType, RelativeAxisCode};
use tokio::sync::{mpsc, watch, Mutex};

use api::{spawn_http_server, ApiCommand, ApiState, ApiStatus, CursorStatus, LastInputInfo};
use config::ProfileConfig;
use engine::{MacroMsg, MapperEngine};
use touch::TouchScreen;

#[derive(Debug)]
enum EngineMsg {
    Key { code: KeyCode, pressed: bool },
    MouseMove { dx: i32, dy: i32 },
    Axis { code: AbsoluteAxisCode, value: i32, min: i32, max: i32 },
    Macro(MacroMsg),
    WindowState { rot: Option<u8>, pkg: Option<String> },
    DeviceConnected(String),
    DeviceDisconnected(String),
}

fn detect_screen_size() -> (i32, i32) {
    if let Ok(out) = Command::new("wm").arg("size").output() {
        let text = String::from_utf8_lossy(&out.stdout);
        if let Some(last) = text.lines().last() {
            if let Some((_, dims)) = last.split_once(":") {
                if let Some((w, h)) = dims.trim().split_once("x") {
                    if let (Ok(w), Ok(h)) = (w.parse::<i32>(), h.parse::<i32>()) {
                        return (w, h);
                    }
                }
            }
        }
    }
    (1080, 2412)
}

fn query_window_state() -> (Option<u8>, Option<String>) {
    let Ok(out) = Command::new("dumpsys").args(["window", "displays"]).output() else {
        return (None, None);
    };
    let text = String::from_utf8_lossy(&out.stdout);
    let mut rot = None;
    let mut pkg = None;

    for line in text.lines() {
        if rot.is_none() {
            if let Some((_, val)) = line.split_once("mCurrentRotation=") {
                let tok = val.split_whitespace().next().unwrap_or("");
                rot = match tok {
                    "ROTATION_0" | "0" => Some(0),
                    "ROTATION_90" | "1" => Some(1),
                    "ROTATION_180" | "2" => Some(2),
                    "ROTATION_270" | "3" => Some(3),
                    _ => None,
                };
            }
        }
        if pkg.is_none() {
            if let Some((_, rest)) = line.split_once("mCurrentFocus=Window{") {
                for part in rest.split_whitespace() {
                    if let Some((p, _)) = part.split_once("/") {
                        pkg = Some(p.to_string());
                        break;
                    }
                }
            }
        }
        if rot.is_some() && pkg.is_some() {
            break;
        }
    }
    (rot, pkg)
}

fn is_target_input_device(dev: &Device) -> bool {
    let bus = dev.input_id().bus_type();
    if bus != BusType::BUS_USB && bus != BusType::BUS_BLUETOOTH {
        return false;
    }
    if dev.properties().contains(PropType::DIRECT) {
        return false;
    }

    let has_mouse = dev
        .supported_relative_axes()
        .is_some_and(|r| r.contains(RelativeAxisCode::REL_X));

    let has_keyboard = dev
        .supported_keys()
        .is_some_and(|k| k.contains(KeyCode::KEY_W) || k.contains(KeyCode::KEY_SPACE));

    let has_gamepad = dev
        .supported_keys()
        .is_some_and(|k| k.contains(KeyCode::BTN_SOUTH) || k.contains(KeyCode::BTN_TRIGGER));

    has_mouse || has_keyboard || has_gamepad
}

async fn spawn_device_reader(
    path: PathBuf,
    mut dev: Device,
    tx: mpsc::UnboundedSender<EngineMsg>,
    mut grab_rx: watch::Receiver<bool>,
    active_paths: Arc<Mutex<HashSet<PathBuf>>>,
) {
    let name = dev.name().unwrap_or("unknown").to_string();
    let bus = dev.input_id().bus_type();

    let mut abs_ranges = HashMap::new();
    if let Ok(info_iter) = dev.get_absinfo() {
        for (code, info) in info_iter {
            abs_ranges.insert(code, (info.minimum(), info.maximum()));
        }
    }

    if *grab_rx.borrow() {
        let _ = dev.grab();
    }

    println!("[+] Connected: {name} ({bus:?}) -> {}", path.display());
    let _ = tx.send(EngineMsg::DeviceConnected(name.clone()));

    let Ok(mut stream) = dev.into_event_stream() else {
        active_paths.lock().await.remove(&path);
        return;
    };

    loop {
        tokio::select! {
            changed = grab_rx.changed() => {
                if changed.is_err() {
                    break;
                }
                let want_grab = *grab_rx.borrow();
                let d = stream.device_mut();
                if want_grab {
                    let _ = d.grab();
                } else {
                    let _ = d.ungrab();
                }
            }
            ev_res = stream.next_event() => {
                match ev_res {
                    Ok(ev) => match ev.destructure() {
                        EventSummary::Key(_, code, val) => {
                            if val != 2 {
                                let _ = tx.send(EngineMsg::Key { code, pressed: val == 1 });
                            }
                        }
                        EventSummary::RelativeAxis(_, code, val) => {
                            if code == RelativeAxisCode::REL_X {
                                let _ = tx.send(EngineMsg::MouseMove { dx: val, dy: 0 });
                            } else if code == RelativeAxisCode::REL_Y {
                                let _ = tx.send(EngineMsg::MouseMove { dx: 0, dy: val });
                            }
                        }
                        EventSummary::AbsoluteAxis(_, code, val) => {
                            let (min, max) = abs_ranges.get(&code).copied().unwrap_or((-32768, 32767));
                            let _ = tx.send(EngineMsg::Axis { code, value: val, min, max });
                        }
                        _ => {}
                    }
                    Err(e) => {
                        println!("[-] Disconnected {name}: {e}");
                        break;
                    }
                }
            }
        }
    }

    active_paths.lock().await.remove(&path);
    let _ = tx.send(EngineMsg::DeviceDisconnected(name));
}

#[tokio::main]
async fn main() -> Result<()> {
    let args: Vec<String> = env::args().collect();
    let inspect = args.iter().any(|a| a == "--inspect");
    let default_profile_path = args
        .iter()
        .find(|a| !a.starts_with("-") && *a != &args[0])
        .map(String::from)
        .unwrap_or_else(|| "/data/local/tmp/profile.toml".to_string());

    let cfg = ProfileConfig::load_or_default(&default_profile_path)?;
    let auto_orient = cfg.general.auto_orientation;
    let orient_override = cfg.general.orientation_override;
    let auto_switch = cfg.general.auto_switch_profiles;
    let profiles_dir = cfg.general.profiles_dir.clone();

    let (w, h) = detect_screen_size();
    let mut touch = TouchScreen::new(w, h)?;
    let orientation = Arc::new(AtomicU8::new(orient_override.unwrap_or(0)));
    touch.orientation = orientation.load(Ordering::Relaxed);

    let (tx, mut rx) = mpsc::unbounded_channel::<EngineMsg>();
    let (macro_tx, mut macro_rx) = mpsc::unbounded_channel::<MacroMsg>();
    {
        let tx = tx.clone();
        tokio::spawn(async move {
            while let Some(m) = macro_rx.recv().await {
                let _ = tx.send(EngineMsg::Macro(m));
            }
        });
    }

    let api_state = Arc::new(Mutex::new(ApiState {
        status: ApiStatus {
            pkg: String::new(),
            profile_path: default_profile_path.clone(),
            width: w,
            height: h,
            orientation: touch.orientation,
            grab: true,
            editor_mode: false,
            devices: Vec::new(),
        },
        cursor: CursorStatus {
            active: false,
            x: 0.5,
            y: 0.5,
            mode: "touch".into(),
        },
        profile: cfg.clone(),
        last_input: LastInputInfo { name: String::new(), seq: 0 },
    }));

    let (api_cmd_tx, mut api_cmd_rx) = mpsc::unbounded_channel::<ApiCommand>();
    spawn_http_server(api_state.clone(), api_cmd_tx);

    let mut engine = MapperEngine::new(cfg, inspect, macro_tx)?;
    println!("Screen: {w}x{h} | Grab: F12 or Start+Select | Inspect: F11 (now={})", engine.inspect);

    if auto_orient || auto_switch {
        let tx = tx.clone();
        tokio::spawn(async move {
            loop {
                if let Ok((rot, pkg)) = tokio::task::spawn_blocking(query_window_state).await {
                    let _ = tx.send(EngineMsg::WindowState { rot, pkg });
                }
                tokio::time::sleep(Duration::from_millis(700)).await;
            }
        });
    }

    let (grab_tx, grab_rx) = watch::channel(true);
    let active_paths: Arc<Mutex<HashSet<PathBuf>>> = Arc::new(Mutex::new(HashSet::new()));

    {
        let tx = tx.clone();
        let active_paths = active_paths.clone();
        tokio::spawn(async move {
            loop {
                for (path, dev) in evdev::enumerate() {
                    let mut guard = active_paths.lock().await;
                    if !guard.contains(&path) && is_target_input_device(&dev) {
                        guard.insert(path.clone());
                        drop(guard);
                        tokio::spawn(spawn_device_reader(
                            path,
                            dev,
                            tx.clone(),
                            grab_rx.clone(),
                            active_paths.clone(),
                        ));
                    }
                }
                tokio::time::sleep(Duration::from_secs(2)).await;
            }
        });
    }

    let mut tick = tokio::time::interval(Duration::from_millis(8));
    let mut current_profile_path = default_profile_path.clone();
    let mut current_pkg = String::new();
    let mut connected_names: Vec<String> = Vec::new();
    let mut last_synced_seq: u64 = 0;

    loop {
        touch.orientation = orientation.load(Ordering::Relaxed);
        tokio::select! {
            _ = tokio::signal::ctrl_c() => {
                println!();
                println!("Exiting, releasing all touches...");
                let _ = engine.clear_all(&mut touch);
                break;
            }
            _ = tick.tick() => {
                let _ = engine.on_tick(&mut touch);
                if engine.cursor_active {
                    let mut st = api_state.lock().await;
                    st.cursor.active = true;
                    st.cursor.x = engine.cursor_x;
                    st.cursor.y = engine.cursor_y;
                    st.cursor.mode = format!("{:?}", engine.cfg.cursor.mode).to_lowercase();
                } else {
                    let mut st = api_state.lock().await;
                    if st.cursor.active {
                        st.cursor.active = false;
                    }
                }
            }
            Some(cmd) = api_cmd_rx.recv() => {
                match cmd {
                    ApiCommand::ApplyProfile { cfg, save_path } => {
                        if let Err(e) = cfg.save_to_file(&save_path) {
                            println!("[api] Save error: {e}");
                        }
                        if engine.reload_profile(cfg.clone(), &mut touch).is_ok() {
                            current_profile_path = save_path.clone();
                            let mut st = api_state.lock().await;
                            st.profile = cfg;
                            st.status.profile_path = save_path;
                        }
                    }
                    ApiCommand::DeleteProfile { save_path } => {
                        let _ = fs::remove_file(&save_path);
                        if current_profile_path == save_path {
                            if let Ok(def_cfg) = ProfileConfig::load_or_default(&default_profile_path) {
                                if engine.reload_profile(def_cfg.clone(), &mut touch).is_ok() {
                                    current_profile_path = default_profile_path.clone();
                                    let mut st = api_state.lock().await;
                                    st.profile = def_cfg;
                                    st.status.profile_path = default_profile_path.clone();
                                }
                            }
                        }
                    }
                    ApiCommand::SetEditorMode(em) => {
                        engine.editor_mode = em;
                        if em {
                            let _ = engine.clear_all(&mut touch);
                        }
                        api_state.lock().await.status.editor_mode = em;
                    }
                    ApiCommand::SetGrab(g) => {
                        engine.grab_enabled = g;
                        if !g {
                            let _ = engine.clear_all(&mut touch);
                        }
                        let _ = grab_tx.send(g);
                        api_state.lock().await.status.grab = g;
                    }
                }
            }
            Some(msg) = rx.recv() => {
                match msg {
                    EngineMsg::Key { code, pressed } => {
                        if let Ok(Some(new_grab)) = engine.on_key(code, pressed, &mut touch) {
                            let _ = grab_tx.send(new_grab);
                            api_state.lock().await.status.grab = new_grab;
                        }
                    }
                    EngineMsg::MouseMove { dx, dy } => {
                        let _ = engine.on_mouse_move(dx, dy, &mut touch);
                    }
                    EngineMsg::Axis { code, value, min, max } => {
                        let _ = engine.on_axis(code, value, min, max, &mut touch);
                    }
                    EngineMsg::Macro(m) => {
                        let _ = engine.on_macro_msg(m, &mut touch);
                    }
                    EngineMsg::DeviceConnected(name) => {
                        connected_names.push(name);
                        api_state.lock().await.status.devices = connected_names.clone();
                    }
                    EngineMsg::DeviceDisconnected(name) => {
                        if let Some(pos) = connected_names.iter().position(|n| n == &name) {
                            connected_names.remove(pos);
                        }
                        let _ = engine.clear_all(&mut touch);
                        api_state.lock().await.status.devices = connected_names.clone();
                    }
                    EngineMsg::WindowState { rot, pkg } => {
                        if auto_orient && orient_override.is_none() {
                            if let Some(r) = rot {
                                let prev = orientation.swap(r, Ordering::Relaxed);
                                if prev != r {
                                    println!("[*] Screen rotation -> {} deg", r as u16 * 90);
                                    api_state.lock().await.status.orientation = r;
                                }
                            }
                        }
                        if auto_switch {
                            if let Some(p) = pkg {
                                if p != current_pkg {
                                    current_pkg = p.clone();
                                    api_state.lock().await.status.pkg = p.clone();
                                    let candidate = format!("{profiles_dir}/{p}.toml");
                                    let target = if Path::new(&candidate).exists() {
                                        candidate
                                    } else {
                                        default_profile_path.clone()
                                    };
                                    if target != current_profile_path {
                                        if let Ok(new_cfg) = ProfileConfig::load_or_default(&target) {
                                            if engine.reload_profile(new_cfg.clone(), &mut touch).is_ok() {
                                                current_profile_path = target.clone();
                                                let mut st = api_state.lock().await;
                                                st.profile = new_cfg;
                                                st.status.profile_path = target;
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if engine.last_input_seq != last_synced_seq {
                    last_synced_seq = engine.last_input_seq;
                    let mut st = api_state.lock().await;
                    st.last_input = LastInputInfo {
                        name: engine.last_input_name.clone(),
                        seq: engine.last_input_seq,
                    };
                }
            }
        }
    }

    Ok(())
}
