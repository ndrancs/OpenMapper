use std::fs;
use std::path::Path;
use anyhow::{anyhow, Result};
use evdev::{AbsoluteAxisCode, KeyCode};
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum TriggerInput {
    Key(KeyCode),
    DpadUp,
    DpadDown,
    DpadLeft,
    DpadRight,
    TriggerLeft,
    TriggerRight,
    WheelUp,
    WheelDown,
}

impl TriggerInput {
    pub fn to_config_name(self) -> String {
        match self {
            TriggerInput::DpadUp => "DPAD_UP".into(),
            TriggerInput::DpadDown => "DPAD_DOWN".into(),
            TriggerInput::DpadLeft => "DPAD_LEFT".into(),
            TriggerInput::DpadRight => "DPAD_RIGHT".into(),
            TriggerInput::TriggerLeft => "TRIGGER_L".into(),
            TriggerInput::TriggerRight => "TRIGGER_R".into(),
            TriggerInput::WheelUp => "WHEEL_UP".into(),
            TriggerInput::WheelDown => "WHEEL_DOWN".into(),
            TriggerInput::Key(KeyCode::BTN_SOUTH) => "BTN_A".into(),
            TriggerInput::Key(KeyCode::BTN_EAST) => "BTN_B".into(),
            TriggerInput::Key(KeyCode::BTN_NORTH) => "BTN_X".into(),
            TriggerInput::Key(KeyCode::BTN_WEST) => "BTN_Y".into(),
            TriggerInput::Key(KeyCode::BTN_TL) => "BTN_LB".into(),
            TriggerInput::Key(KeyCode::BTN_TR) => "BTN_RB".into(),
            TriggerInput::Key(KeyCode::BTN_THUMBL) => "L3".into(),
            TriggerInput::Key(KeyCode::BTN_THUMBR) => "R3".into(),
            TriggerInput::Key(KeyCode::BTN_MODE) => "HOME".into(),
            TriggerInput::Key(KeyCode::BTN_LEFT) => "LMB".into(),
            TriggerInput::Key(KeyCode::BTN_RIGHT) => "RMB".into(),
            TriggerInput::Key(KeyCode::BTN_MIDDLE) => "MMB".into(),
            TriggerInput::Key(KeyCode::BTN_SIDE) => "MB4".into(),
            TriggerInput::Key(KeyCode::BTN_EXTRA) => "MB5".into(),
            TriggerInput::Key(kc) => format!("{:?}", kc),
        }
    }
}

pub fn parse_trigger(s: &str) -> Result<TriggerInput> {
    match s.trim() {
        "DPAD_UP" => Ok(TriggerInput::DpadUp),
        "DPAD_DOWN" => Ok(TriggerInput::DpadDown),
        "DPAD_LEFT" => Ok(TriggerInput::DpadLeft),
        "DPAD_RIGHT" => Ok(TriggerInput::DpadRight),
        "TRIGGER_L" | "LT" | "L2" => Ok(TriggerInput::TriggerLeft),
        "TRIGGER_R" | "RT" | "R2" => Ok(TriggerInput::TriggerRight),
        "WHEEL_UP" => Ok(TriggerInput::WheelUp),
        "WHEEL_DOWN" => Ok(TriggerInput::WheelDown),
        "BTN_A" => Ok(TriggerInput::Key(KeyCode::BTN_SOUTH)),
        "BTN_B" => Ok(TriggerInput::Key(KeyCode::BTN_EAST)),
        "BTN_X" => Ok(TriggerInput::Key(KeyCode::BTN_NORTH)),
        "BTN_Y" => Ok(TriggerInput::Key(KeyCode::BTN_WEST)),
        "BTN_LB" | "L1" => Ok(TriggerInput::Key(KeyCode::BTN_TL)),
        "BTN_RB" | "R1" => Ok(TriggerInput::Key(KeyCode::BTN_TR)),
        "L3" => Ok(TriggerInput::Key(KeyCode::BTN_THUMBL)),
        "R3" => Ok(TriggerInput::Key(KeyCode::BTN_THUMBR)),
        "HOME" | "BTN_HOME" => Ok(TriggerInput::Key(KeyCode::BTN_MODE)),
        "LMB" => Ok(TriggerInput::Key(KeyCode::BTN_LEFT)),
        "RMB" => Ok(TriggerInput::Key(KeyCode::BTN_RIGHT)),
        "MMB" => Ok(TriggerInput::Key(KeyCode::BTN_MIDDLE)),
        "MB4" => Ok(TriggerInput::Key(KeyCode::BTN_SIDE)),
        "MB5" => Ok(TriggerInput::Key(KeyCode::BTN_EXTRA)),
        other => other
            .parse::<KeyCode>()
            .map(TriggerInput::Key)
            .map_err(|_| anyhow!("Unknown key/button: {other}")),
    }
}

pub fn parse_trigger_chord(s: &str) -> Result<Vec<TriggerInput>> {
    let mut out = Vec::new();
    for part in s.split("+") {
        let trimmed = part.trim();
        if trimmed.is_empty() { continue; }
        let t = parse_trigger(trimmed)?;
        if !out.contains(&t) { out.push(t); }
    }
    if out.is_empty() { return Err(anyhow!("Empty trigger chord")); }
    Ok(out)
}

pub fn parse_axis(s: &str) -> Result<AbsoluteAxisCode> {
    s.trim().parse::<AbsoluteAxisCode>().map_err(|_| anyhow!("Unknown axis: {s}"))
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "lowercase")]
pub enum InputMode {
    Gamepad,
    #[default]
    Kbm,
}

impl InputMode {
    pub fn as_str(&self) -> &str {
        match self {
            InputMode::Gamepad => "gamepad",
            InputMode::Kbm => "kbm",
        }
    }
    pub fn from_str_opt(s: &str) -> Self {
        if s.eq_ignore_ascii_case("kbm") { InputMode::Kbm } else { InputMode::Gamepad }
    }
}

pub fn global_path_for_mode(mode: InputMode) -> String {
    match mode {
        InputMode::Gamepad => "/data/local/tmp/profile.toml".into(),
        InputMode::Kbm => "/data/local/tmp/profile_kbm.toml".into(),
    }
}

pub fn app_path_for_mode(dir: &str, mode: InputMode, pkg: &str) -> String {
    format!("{dir}/{}/{pkg}.toml", mode.as_str())
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct GeneralConfig {
    pub input_mode: InputMode,
    pub kbm_cursor_key: String,
    pub toggle_grab_keys: Vec<String>,
    pub toggle_grab_chord: Vec<String>,
    pub inspect_key: String,
    pub shift_key: String,
    pub trigger_l_axis: String,
    pub trigger_r_axis: String,
    pub trigger_threshold: f32,
    pub auto_orientation: bool,
    pub orientation_override: Option<u8>,
    pub auto_switch_profiles: bool,
    pub profiles_dir: String,
    pub layer_inherit: bool,
}

impl Default for GeneralConfig {
    fn default() -> Self {
        Self {
            input_mode: InputMode::Kbm,
            kbm_cursor_key: "KEY_LEFTALT".into(),
            toggle_grab_keys: vec!["KEY_F12".into()],
            toggle_grab_chord: vec!["BTN_SELECT".into(), "BTN_START".into()],
            inspect_key: "KEY_F11".into(),
            shift_key: "BTN_TL".into(),
            trigger_l_axis: "ABS_BRAKE".into(),
            trigger_r_axis: "ABS_GAS".into(),
            trigger_threshold: 0.25,
            auto_orientation: true,
            orientation_override: None,
            auto_switch_profiles: true,
            profiles_dir: "/data/local/tmp/profiles".into(),
            layer_inherit: true,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct LeftStickConfig {
    pub enabled: bool,
    pub center: [f32; 2],
    pub radius: f32,
    pub axis_x: String,
    pub axis_y: String,
    pub deadzone: f32,
    pub anti_deadzone: f32,
    pub curve: f32,
    pub smoothing: f32,
    pub invert_x: bool,
    pub invert_y: bool,
    pub wasd: bool,
    pub wasd_keys: [String; 4],
    pub walk_key: String,
    pub walk_scale: f32,
    pub sprint_key: String,
    pub sprint_scale: f32,
    pub base_scale: f32,
}

impl Default for LeftStickConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            center: [0.16, 0.72],
            radius: 0.14,
            axis_x: "ABS_X".into(),
            axis_y: "ABS_Y".into(),
            deadzone: 0.12,
            anti_deadzone: 0.04,
            curve: 1.3,
            smoothing: 0.15,
            invert_x: false,
            invert_y: false,
            wasd: true,
            wasd_keys: ["KEY_W".into(), "KEY_A".into(), "KEY_S".into(), "KEY_D".into()],
            walk_key: "KEY_LEFTSHIFT".into(),
            walk_scale: 0.45,
            sprint_key: "".into(),
            sprint_scale: 1.0,
            base_scale: 1.0,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct MouseAimConfig {
    pub enabled: bool,
    pub center: [f32; 2],
    pub box_radius: f32,
    pub sens_x: f32,
    pub sens_y: f32,
    pub smoothing: f32,
    pub accel: f32,
    pub jitter: i32,
    pub crosshair: bool,
    pub invert_x: bool,
    pub invert_y: bool,
    pub ads_key: String,
    pub ads_mult: f32,
    pub reset_idle_ms: u64,
}

impl Default for MouseAimConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            center: [0.68, 0.50],
            box_radius: 0.26,
            sens_x: 0.0013,
            sens_y: 0.0013,
            smoothing: 0.0,
            accel: 1.0,
            jitter: 0,
            crosshair: false,
            invert_x: false,
            invert_y: false,
            ads_key: "RMB".into(),
            ads_mult: 0.6,
            reset_idle_ms: 220,
        }
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "lowercase")]
pub enum RightStickMode {
    #[default]
    Camera,
    Joystick,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct RightStickCamConfig {
    pub enabled: bool,
    pub mode: RightStickMode,
    pub center: [f32; 2],
    pub box_x: f32,
    pub box_y: f32,
    pub radius: f32,
    pub min_aim_radius: f32,
    pub engage_deadzone: f32,
    pub anti_springback: bool,
    pub cancel_key: String,
    pub axis_x: String,
    pub axis_y: String,
    pub deadzone: f32,
    pub anti_deadzone: f32,
    pub curve: f32,
    pub smoothing: f32,
    pub invert_x: bool,
    pub invert_y: bool,
    pub speed: f32,
    pub recenter_pause_ticks: u8,
}

impl Default for RightStickCamConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            mode: RightStickMode::Camera,
            center: [0.68, 0.50],
            box_x: 0.25,
            box_y: 0.36,
            radius: 0.14,
            min_aim_radius: 0.38,
            engage_deadzone: 0.22,
            anti_springback: true,
            cancel_key: "BTN_B".into(),
            axis_x: "ABS_Z".into(),
            axis_y: "ABS_RZ".into(),
            deadzone: 0.14,
            anti_deadzone: 0.05,
            curve: 1.6,
            smoothing: 0.25,
            invert_x: false,
            invert_y: false,
            speed: 0.0045,
            recenter_pause_ticks: 3,
        }
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "lowercase")]
pub enum CursorMode {
    #[default]
    Touch,
    Native,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct CursorConfig {
    pub enabled: bool,
    pub mode: CursorMode,
    pub toggle_key: String,
    pub click_key: String,
    pub alt_click_key: String,
    pub right_click_key: String,
    pub scroll_with_left_stick: bool,
    pub speed: f32,
    pub deadzone: f32,
    pub curve: f32,
    pub smoothing: f32,
    pub invert_x: bool,
    pub invert_y: bool,
}

impl Default for CursorConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            mode: CursorMode::Touch,
            toggle_key: "R3".into(),
            click_key: "BTN_A".into(),
            alt_click_key: "TRIGGER_R".into(),
            right_click_key: "BTN_B".into(),
            scroll_with_left_stick: true,
            speed: 0.0075,
            deadzone: 0.14,
            curve: 1.6,
            smoothing: 0.20,
            invert_x: false,
            invert_y: false,
        }
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "lowercase")]
pub enum BindMode {
    #[default]
    Hold,
    Toggle,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "lowercase")]
pub enum MultiMode {
    #[default]
    Simultaneous,
    Sequence,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ExtraStickEntry {
    #[serde(default = "default_stick_name")]
    pub name: String,
    pub trigger: String,
    #[serde(default = "default_stick_target")]
    pub target: String,
    #[serde(default)]
    pub mode: BindMode,
    pub center: [f32; 2],
    #[serde(default = "default_extra_radius")]
    pub radius: f32,
    #[serde(default = "default_extra_min_aim")]
    pub min_aim_radius: f32,
    #[serde(default)]
    pub shift: bool,
}

fn default_stick_name() -> String { "Extra".into() }
fn default_stick_target() -> String { "right".into() }
fn default_extra_radius() -> f32 { 0.14 }
fn default_extra_min_aim() -> f32 { 0.38 }

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BindEntry {
    pub input: String,
    #[serde(default)]
    pub layer: usize,
    #[serde(default)]
    pub switch_to_layer: Option<usize>,
    #[serde(default)]
    pub pos: [f32; 2],
    #[serde(default)]
    pub swipe_to: Option<[f32; 2]>,
    #[serde(default = "default_swipe_ms")]
    pub swipe_ms: u64,
    #[serde(default)]
    pub on_release: bool,
    #[serde(default)]
    pub extra_pos: Vec<[f32; 2]>,
    #[serde(default)]
    pub multi_mode: MultiMode,
    #[serde(default = "default_seq_delay_ms")]
    pub seq_delay_ms: u64,
    #[serde(default = "default_hold_ms")]
    pub seq_hold_ms: u64,
    #[serde(default)]
    pub system: Option<String>,
    #[serde(default)]
    pub shift: bool,
    #[serde(default)]
    pub turbo_ms: u64,
    #[serde(default)]
    pub mode: BindMode,
}

fn default_swipe_ms() -> u64 { 120 }
fn default_seq_delay_ms() -> u64 { 45 }

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MacroStep {
    pub pos: [f32; 2],
    #[serde(default = "default_hold_ms")]
    pub hold_ms: u64,
    #[serde(default)]
    pub wait_after_ms: u64,
}

fn default_hold_ms() -> u64 { 40 }

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MacroEntry {
    pub input: String,
    #[serde(default)]
    pub shift: bool,
    pub steps: Vec<MacroStep>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct ProfileConfig {
    pub name: String,
    pub description: String,
    pub general: GeneralConfig,
    pub left_stick: LeftStickConfig,
    pub mouse_aim: MouseAimConfig,
    pub right_stick_cam: RightStickCamConfig,
    pub cursor: CursorConfig,
    pub extra_sticks: Vec<ExtraStickEntry>,
    pub binds: Vec<BindEntry>,
    pub macros: Vec<MacroEntry>,
}

impl ProfileConfig {
    pub fn load_or_default(path: &str) -> Result<Self> {
        if let Ok(raw) = fs::read_to_string(path) {
            let cfg: ProfileConfig = toml::from_str(&raw)?;
            println!("[cfg] Loaded profile: {path} ({} binds, mode={:?})", cfg.binds.len(), cfg.general.input_mode);
            Ok(cfg)
        } else {
            println!("[cfg] Profile {path} not found, using built-in defaults");
            Ok(Self::default())
        }
    }

    pub fn save_to_file(&self, path: &str) -> Result<()> {
        if let Some(parent) = Path::new(path).parent() {
            fs::create_dir_all(parent)?;
        }
        let body = toml::to_string_pretty(self)?;
        fs::write(path, body)?;
        println!("[cfg] Saved profile: {path}");
        Ok(())
    }
}
