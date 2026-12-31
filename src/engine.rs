use std::{
    collections::{HashMap, HashSet, VecDeque},
    process::Command,
    time::{Duration, Instant},
};

use anyhow::Result;
use evdev::{AbsoluteAxisCode, KeyCode};
use tokio::sync::mpsc;

use crate::{
    config::{
        parse_axis, parse_trigger, parse_trigger_chord, BindMode, CursorMode, InputMode,
        MacroStep, MultiMode, ProfileConfig, RightStickMode, TriggerInput,
    },
    cursor::VirtualCursor,
    touch::TouchScreen,
};

pub struct KeyResult {
    pub toggle_grab: Option<bool>,
    pub consumed: bool,
}

#[derive(Debug)]
pub enum MacroMsg {
    Touch { tag: u64, pos: [f32; 2], down: bool },
}

struct CompiledBind {
    inputs: Vec<TriggerInput>,
    layer: usize,
    switch_to_layer: Option<usize>,
    points: Vec<[f32; 2]>,
    swipe_to: Option<[f32; 2]>,
    swipe_ms: u64,
    on_release: bool,
    system: Option<String>,
    shift: bool,
    turbo_ms: u64,
    mode: BindMode,
    multi_mode: MultiMode,
    seq_delay_ms: u64,
    seq_hold_ms: u64,
}

struct CompiledExtraStick {
    triggers: Vec<TriggerInput>,
    target_left: bool,
    mode: BindMode,
    center: [f32; 2],
    radius: f32,
    min_aim_radius: f32,
    shift: bool,
}

struct CompiledMacro {
    inputs: Vec<TriggerInput>,
    shift: bool,
    steps: Vec<MacroStep>,
}

struct ActiveBind {
    inputs: Vec<TriggerInput>,
    slots: Vec<usize>,
    points: Vec<[f32; 2]>,
    turbo_ms: u64,
    mode: BindMode,
    down: bool,
    last_toggle: Instant,
}

pub struct MapperEngine {
    pub cfg: ProfileConfig,
    pub inspect: bool,
    pub grab_enabled: bool,
    pub editor_mode: bool,
    pub cursor_active: bool,
    pub cursor_x: f32,
    pub cursor_y: f32,
    pub active_layer: usize,
    layer_hold_origin: Option<(usize, Vec<TriggerInput>)>,
    pub last_input_name: String,
    pub last_input_seq: u64,

    toggle_grab_keys: Vec<KeyCode>,
    toggle_grab_chord: Vec<KeyCode>,
    held_keys: HashSet<KeyCode>,
    chord_triggered: bool,

    inspect_key: KeyCode,
    shift_key: KeyCode,
    move_keys: [TriggerInput; 4],
    walk_trig: Option<TriggerInput>,
    sprint_trig: Option<TriggerInput>,
    ads_trig: Option<TriggerInput>,
    kbm_cursor_trig: Option<TriggerInput>,
    rs_cancel_trig: Option<TriggerInput>,

    cursor_toggle_trig: Option<TriggerInput>,
    cursor_click_trig: Option<TriggerInput>,
    cursor_alt_click_trig: Option<TriggerInput>,
    cursor_right_click_trig: Option<TriggerInput>,
    virtual_cursor: Option<VirtualCursor>,
    cursor_slot: Option<usize>,
    cursor_smooth_x: f32,
    cursor_smooth_y: f32,
    cur_rem_x: f32,
    cur_rem_y: f32,
    last_scroll_at: Instant,
    scroll_slot: Option<usize>,
    scroll_y: f32,

    ls_ax_x: AbsoluteAxisCode,
    ls_ax_y: AbsoluteAxisCode,
    rs_ax_x: AbsoluteAxisCode,
    rs_ax_y: AbsoluteAxisCode,
    trig_l_ax: AbsoluteAxisCode,
    trig_r_ax: AbsoluteAxisCode,

    binds: Vec<CompiledBind>,
    extra_sticks: Vec<CompiledExtraStick>,
    held_extra_right: Option<usize>,
    held_extra_left: Option<usize>,
    toggled_extra_right: Option<usize>,
    toggled_extra_left: Option<usize>,

    macros: Vec<CompiledMacro>,
    active_binds: HashMap<usize, ActiveBind>,
    macro_slots: HashMap<u64, usize>,
    next_macro_tag: u64,
    macro_tx: mpsc::UnboundedSender<MacroMsg>,

    held_triggers: HashSet<TriggerInput>,
    shift_held: bool,

    ls_slot: Option<usize>,
    ls_raw_x: f32,
    ls_raw_y: f32,
    ls_smooth_x: f32,
    ls_smooth_y: f32,
    move_held: [bool; 4],
    walk_held: bool,
    sprint_held: bool,

    mouse_slot: Option<usize>,
    mouse_x: f32,
    mouse_y: f32,
    mouse_dx_acc: f32,
    mouse_dy_acc: f32,
    jitter_phase: i32,
    ads_held: bool,
    mouse_last_move: Option<Instant>,

    rs_slot: Option<usize>,
    rs_raw_x: f32,
    rs_raw_y: f32,
    rs_smooth_x: f32,
    rs_smooth_y: f32,
    rs_cur_x: f32,
    rs_cur_y: f32,
    rs_wait_ticks: u8,
    rs_canceled: bool,
    rs_aim_history: VecDeque<(f32, f32, f32, Instant)>,

    hat_x: i32,
    hat_y: i32,
    trig_l_pressed: bool,
    trig_r_pressed: bool,
}

fn shape_stick(x: f32, y: f32, dz: f32, adz: f32, curve: f32) -> (f32, f32) {
    let mag = (x * x + y * y).sqrt();
    if mag <= dz || mag < 1e-5 { return (0.0, 0.0); }
    let clamped = mag.min(1.0);
    let norm = ((clamped - dz) / (1.0 - dz)).clamp(0.0, 1.0);
    let curved = norm.powf(curve);
    let final_mag = adz + curved * (1.0 - adz);
    let scale = final_mag / mag;
    (x * scale, y * scale)
}

fn run_android_keyevent(keycode: &str) {
    let kc = keycode.to_string();
    tokio::task::spawn_blocking(move || {
        let _ = Command::new("input").args(["keyevent", &kc]).status();
    });
}

impl MapperEngine {
    pub fn new(
        cfg: ProfileConfig,
        inspect: bool,
        macro_tx: mpsc::UnboundedSender<MacroMsg>,
    ) -> Result<Self> {
        Self::build_inner(cfg, inspect, true, false, macro_tx)
    }

    fn build_inner(
        cfg: ProfileConfig,
        inspect: bool,
        grab_enabled: bool,
        editor_mode: bool,
        macro_tx: mpsc::UnboundedSender<MacroMsg>,
    ) -> Result<Self> {
        let mut toggle_grab_keys = Vec::new();
        for k in &cfg.general.toggle_grab_keys {
            if let Ok(TriggerInput::Key(kc)) = parse_trigger(k) { toggle_grab_keys.push(kc); }
        }
        let mut toggle_grab_chord = Vec::new();
        for k in &cfg.general.toggle_grab_chord {
            if let Ok(TriggerInput::Key(kc)) = parse_trigger(k) { toggle_grab_chord.push(kc); }
        }

        let inspect_key = match parse_trigger(&cfg.general.inspect_key)? {
            TriggerInput::Key(k) => k,
            _ => KeyCode::KEY_F11,
        };
        let shift_key = match parse_trigger(&cfg.general.shift_key)? {
            TriggerInput::Key(k) => k,
            _ => KeyCode::BTN_TL,
        };
        let move_keys = [
            parse_trigger(&cfg.left_stick.wasd_keys[0]).unwrap_or(TriggerInput::Key(KeyCode::KEY_W)),
            parse_trigger(&cfg.left_stick.wasd_keys[1]).unwrap_or(TriggerInput::Key(KeyCode::KEY_A)),
            parse_trigger(&cfg.left_stick.wasd_keys[2]).unwrap_or(TriggerInput::Key(KeyCode::KEY_S)),
            parse_trigger(&cfg.left_stick.wasd_keys[3]).unwrap_or(TriggerInput::Key(KeyCode::KEY_D)),
        ];
        let walk_trig = parse_trigger(&cfg.left_stick.walk_key).ok();
        let sprint_trig = if cfg.left_stick.sprint_key.trim().is_empty() { None } else { parse_trigger(&cfg.left_stick.sprint_key).ok() };
        let ads_trig = parse_trigger(&cfg.mouse_aim.ads_key).ok();
        let kbm_cursor_trig = if cfg.general.kbm_cursor_key.trim().is_empty() { None } else { parse_trigger(&cfg.general.kbm_cursor_key).ok() };
        let rs_cancel_trig = if cfg.right_stick_cam.cancel_key.trim().is_empty() { None } else { parse_trigger(&cfg.right_stick_cam.cancel_key).ok() };

        let cursor_toggle_trig = parse_trigger(&cfg.cursor.toggle_key).ok();
        let cursor_click_trig = parse_trigger(&cfg.cursor.click_key).ok();
        let cursor_alt_click_trig = if cfg.cursor.alt_click_key.trim().is_empty() { None } else { parse_trigger(&cfg.cursor.alt_click_key).ok() };
        let cursor_right_click_trig = if cfg.cursor.right_click_key.trim().is_empty() { None } else { parse_trigger(&cfg.cursor.right_click_key).ok() };

        let ls_ax_x = parse_axis(&cfg.left_stick.axis_x)?;
        let ls_ax_y = parse_axis(&cfg.left_stick.axis_y)?;
        let rs_ax_x = parse_axis(&cfg.right_stick_cam.axis_x)?;
        let rs_ax_y = parse_axis(&cfg.right_stick_cam.axis_y)?;
        let trig_l_ax = parse_axis(&cfg.general.trigger_l_axis)?;
        let trig_r_ax = parse_axis(&cfg.general.trigger_r_axis)?;

        let mut binds = Vec::with_capacity(cfg.binds.len());
        for b in &cfg.binds {
            match parse_trigger_chord(&b.input) {
                Ok(inputs) => {
                    let mut points = Vec::with_capacity(1 + b.extra_pos.len());
                    points.push(b.pos);
                    points.extend_from_slice(&b.extra_pos);
                    binds.push(CompiledBind {
                        inputs,
                        layer: b.layer,
                        switch_to_layer: b.switch_to_layer,
                        points,
                        swipe_to: b.swipe_to,
                        swipe_ms: b.swipe_ms,
                        on_release: b.on_release,
                        system: b.system.clone(),
                        shift: b.shift,
                        turbo_ms: b.turbo_ms,
                        mode: b.mode,
                        multi_mode: b.multi_mode,
                        seq_delay_ms: b.seq_delay_ms,
                        seq_hold_ms: b.seq_hold_ms,
                    });
                }
                Err(e) => println!("[warn] Skipping bind {}: {e}", b.input),
            }
        }

        let mut extra_sticks = Vec::with_capacity(cfg.extra_sticks.len());
        for es in &cfg.extra_sticks {
            match parse_trigger_chord(&es.trigger) {
                Ok(triggers) => extra_sticks.push(CompiledExtraStick {
                    triggers,
                    target_left: es.target == "left",
                    mode: es.mode,
                    center: es.center,
                    radius: es.radius,
                    min_aim_radius: es.min_aim_radius,
                    shift: es.shift,
                }),
                Err(e) => println!("[warn] Skipping extra stick {}: {e}", es.trigger),
            }
        }

        let mut macros = Vec::with_capacity(cfg.macros.len());
        for m in &cfg.macros {
            match parse_trigger_chord(&m.input) {
                Ok(inputs) => macros.push(CompiledMacro {
                    inputs,
                    shift: m.shift,
                    steps: m.steps.clone(),
                }),
                Err(e) => println!("[warn] Skipping macro {}: {e}", m.input),
            }
        }

        let mouse_x = cfg.mouse_aim.center[0];
        let mouse_y = cfg.mouse_aim.center[1];
        let rs_cur_x = cfg.right_stick_cam.center[0];
        let rs_cur_y = cfg.right_stick_cam.center[1];

        Ok(Self {
            cfg,
            inspect,
            grab_enabled,
            editor_mode,
            cursor_active: false,
            cursor_x: 0.5,
            cursor_y: 0.5,
            active_layer: 0,
            layer_hold_origin: None,
            last_input_name: String::new(),
            last_input_seq: 0,
            toggle_grab_keys,
            toggle_grab_chord,
            held_keys: HashSet::new(),
            chord_triggered: false,
            inspect_key,
            shift_key,
            move_keys,
            walk_trig,
            sprint_trig,
            ads_trig,
            kbm_cursor_trig,
            rs_cancel_trig,
            cursor_toggle_trig,
            cursor_click_trig,
            cursor_alt_click_trig,
            cursor_right_click_trig,
            virtual_cursor: None,
            cursor_slot: None,
            cursor_smooth_x: 0.0,
            cursor_smooth_y: 0.0,
            cur_rem_x: 0.0,
            cur_rem_y: 0.0,
            last_scroll_at: Instant::now(),
            scroll_slot: None,
            scroll_y: 0.5,
            ls_ax_x,
            ls_ax_y,
            rs_ax_x,
            rs_ax_y,
            trig_l_ax,
            trig_r_ax,
            binds,
            extra_sticks,
            held_extra_right: None,
            held_extra_left: None,
            toggled_extra_right: None,
            toggled_extra_left: None,
            macros,
            active_binds: HashMap::new(),
            macro_slots: HashMap::new(),
            next_macro_tag: 1,
            macro_tx,
            held_triggers: HashSet::new(),
            shift_held: false,
            ls_slot: None,
            ls_raw_x: 0.0,
            ls_raw_y: 0.0,
            ls_smooth_x: 0.0,
            ls_smooth_y: 0.0,
            move_held: [false; 4],
            walk_held: false,
            sprint_held: false,
            mouse_slot: None,
            mouse_x,
            mouse_y,
            mouse_dx_acc: 0.0,
            mouse_dy_acc: 0.0,
            jitter_phase: 1,
            ads_held: false,
            mouse_last_move: None,
            rs_slot: None,
            rs_raw_x: 0.0,
            rs_raw_y: 0.0,
            rs_smooth_x: 0.0,
            rs_smooth_y: 0.0,
            rs_cur_x,
            rs_cur_y,
            rs_wait_ticks: 0,
            rs_canceled: false,
            rs_aim_history: VecDeque::with_capacity(32),
            hat_x: 0,
            hat_y: 0,
            trig_l_pressed: false,
            trig_r_pressed: false,
        })
    }

    pub fn reload_profile(&mut self, cfg: ProfileConfig, touch: &mut TouchScreen) -> Result<()> {
        self.clear_all(touch)?;
        let prev_seq = self.last_input_seq;
        let prev_name = self.last_input_name.clone();
        let mut rebuilt = Self::build_inner(cfg, self.inspect, self.grab_enabled, self.editor_mode, self.macro_tx.clone())?;
        rebuilt.last_input_seq = prev_seq;
        rebuilt.last_input_name = prev_name;
        *self = rebuilt;
        Ok(())
    }

    pub fn set_input_mode(&mut self, mode: InputMode, touch: &mut TouchScreen) -> Result<()> {
        self.clear_all(touch)?;
        self.cfg.general.input_mode = mode;
        println!("[*] Input mode -> {:?}", mode);
        Ok(())
    }

    fn record_last_input(&mut self, trig: TriggerInput) {
        self.last_input_name = trig.to_config_name();
        self.last_input_seq = self.last_input_seq.wrapping_add(1);
    }

    pub fn clear_all(&mut self, touch: &mut TouchScreen) -> Result<()> {
        self.active_binds.clear();
        self.active_layer = 0;
        self.layer_hold_origin = None;
        self.macro_slots.clear();
        self.held_triggers.clear();
        self.held_keys.clear();
        self.chord_triggered = false;
        self.held_extra_right = None;
        self.held_extra_left = None;
        self.toggled_extra_right = None;
        self.toggled_extra_left = None;
        self.ls_slot = None;
        self.mouse_slot = None;
        self.rs_slot = None;
        self.cursor_slot = None;
        self.scroll_slot = None;
        self.rs_wait_ticks = 0;
        self.rs_canceled = false;
        self.rs_aim_history.clear();
        self.move_held = [false; 4];
        self.walk_held = false;
        self.sprint_held = false;
        self.ads_held = false;
        self.shift_held = false;
        self.cursor_active = false;
        self.virtual_cursor = None;
        self.mouse_dx_acc = 0.0;
        self.mouse_dy_acc = 0.0;
        touch.release_all()
    }

    fn toggle_cursor_mode(&mut self, touch: &mut TouchScreen) -> Result<()> {
        if self.cfg.general.input_mode == InputMode::Gamepad && !self.cfg.cursor.enabled { return Ok(()); }
        self.cursor_active = !self.cursor_active;
        if self.cursor_active {
            if let Some(s) = self.ls_slot.take() { let _ = touch.free_slot(s); }
            if let Some(s) = self.rs_slot.take() { let _ = touch.free_slot(s); }
            if let Some(s) = self.mouse_slot.take() { let _ = touch.free_slot(s); }
            self.rs_aim_history.clear();
            self.cursor_x = 0.5;
            self.cursor_y = 0.5;
            self.cur_rem_x = 0.0;
            self.cur_rem_y = 0.0;

            if self.cfg.general.input_mode == InputMode::Gamepad && self.cfg.cursor.mode == CursorMode::Native {
                match VirtualCursor::new() {
                    Ok(mut vc) => { let _ = vc.move_rel(1, 0); self.virtual_cursor = Some(vc); }
                    Err(e) => println!("[cursor] Failed to create uinput mouse: {e}"),
                }
            }
            println!("[*] Cursor mode: ON ({:?})", self.cfg.general.input_mode);
        } else {
            if let Some(s) = self.cursor_slot.take() { let _ = touch.free_slot(s); }
            if let Some(s) = self.scroll_slot.take() { let _ = touch.free_slot(s); }
            self.virtual_cursor = None;
            println!("[*] Cursor mode: OFF");
        }
        Ok(())
    }

    fn handle_cursor_button(&mut self, trig: TriggerInput, pressed: bool, touch: &mut TouchScreen) -> Result<bool> {
        let is_kbm = self.cfg.general.input_mode == InputMode::Kbm;
        let is_left = if is_kbm { trig == TriggerInput::Key(KeyCode::BTN_LEFT) } else { self.cursor_click_trig == Some(trig) || self.cursor_alt_click_trig == Some(trig) };
        let is_right = if is_kbm { trig == TriggerInput::Key(KeyCode::BTN_RIGHT) } else { self.cursor_right_click_trig == Some(trig) };
        if !is_left && !is_right { return Ok(false); }

        if !is_kbm && self.cfg.cursor.mode == CursorMode::Native {
            if let Some(vc) = &mut self.virtual_cursor {
                let _ = vc.button(if is_left { KeyCode::BTN_LEFT } else { KeyCode::BTN_RIGHT }, pressed);
            }
        } else if is_left {
            if pressed {
                if self.cursor_slot.is_none() {
                    if let Some(s) = touch.alloc_slot() { self.cursor_slot = Some(s); touch.touch_norm(s, self.cursor_x, self.cursor_y)?; }
                }
            } else if let Some(s) = self.cursor_slot.take() {
                touch.free_slot(s)?;
            }
        } else if is_right && pressed {
            run_android_keyevent("KEYCODE_BACK");
        }
        Ok(true)
    }

    fn active_right_params(&self) -> ([f32; 2], f32, f32) {
        let idx = self.held_extra_right.or(self.toggled_extra_right);
        if let Some(i) = idx {
            if let Some(es) = self.extra_sticks.get(i) { return (es.center, es.radius, es.min_aim_radius); }
        }
        (self.cfg.right_stick_cam.center, self.cfg.right_stick_cam.radius, self.cfg.right_stick_cam.min_aim_radius)
    }

    fn active_left_params(&self) -> ([f32; 2], f32) {
        let idx = self.held_extra_left.or(self.toggled_extra_left);
        if let Some(i) = idx {
            if let Some(es) = self.extra_sticks.get(i) { return (es.center, es.radius); }
        }
        (self.cfg.left_stick.center, self.cfg.left_stick.radius)
    }

    pub fn on_macro_msg(&mut self, msg: MacroMsg, touch: &mut TouchScreen) -> Result<()> {
        if !self.grab_enabled || self.editor_mode || self.cursor_active { return Ok(()); }
        match msg {
            MacroMsg::Touch { tag, pos, down } => {
                if down {
                    if let Some(&slot) = self.macro_slots.get(&tag) {
                        touch.touch_norm(slot, pos[0], pos[1])?;
                    } else if let Some(slot) = touch.alloc_slot() {
                        self.macro_slots.insert(tag, slot);
                        touch.touch_norm(slot, pos[0], pos[1])?;
                    }
                } else if let Some(slot) = self.macro_slots.remove(&tag) {
                    touch.free_slot(slot)?;
                }
            }
        }
        Ok(())
    }

    pub fn on_key(&mut self, code: KeyCode, pressed: bool, touch: &mut TouchScreen) -> Result<KeyResult> {
        if self.inspect { println!("[inspect] KEY {:?} -> {}", code, if pressed { "DOWN" } else { "UP" }); }

        if pressed {
            self.held_keys.insert(code);
            self.record_last_input(TriggerInput::Key(code));
        } else {
            self.held_keys.remove(&code);
            if self.toggle_grab_chord.contains(&code) { self.chord_triggered = false; }
        }

        if pressed && code == self.inspect_key {
            self.inspect = !self.inspect;
            println!("[*] Inspect mode: {}", if self.inspect { "ON" } else { "OFF" });
            return Ok(KeyResult { toggle_grab: None, consumed: true });
        }

        let single_toggle = pressed && self.toggle_grab_keys.contains(&code);
        let chord_toggle = pressed
            && !self.toggle_grab_chord.is_empty()
            && self.toggle_grab_chord.contains(&code)
            && !self.chord_triggered
            && self.toggle_grab_chord.iter().all(|k| self.held_keys.contains(k));

        if single_toggle || chord_toggle {
            if chord_toggle { self.chord_triggered = true; }
            self.grab_enabled = !self.grab_enabled;
            if !self.grab_enabled { self.clear_all(touch)?; }
            println!("[*] Grab: {}", if self.grab_enabled { "ON" } else { "OFF" });
            return Ok(KeyResult { toggle_grab: Some(self.grab_enabled), consumed: true });
        }

        if !self.grab_enabled || self.editor_mode {
            return Ok(KeyResult { toggle_grab: None, consumed: false });
        }

        let trig = TriggerInput::Key(code);
        let is_kbm = self.cfg.general.input_mode == InputMode::Kbm;
        let mut consumed = false;

        if is_kbm {
            if self.kbm_cursor_trig == Some(trig) {
                if pressed { self.toggle_cursor_mode(touch)?; }
                return Ok(KeyResult { toggle_grab: None, consumed: true });
            }
            if self.cursor_active && self.handle_cursor_button(trig, pressed, touch)? {
                return Ok(KeyResult { toggle_grab: None, consumed: true });
            }
            if self.walk_trig == Some(trig) { self.walk_held = pressed; let _ = self.update_left_stick(touch); consumed = true; }
            if self.sprint_trig == Some(trig) { self.sprint_held = pressed; let _ = self.update_left_stick(touch); consumed = true; }
            if self.ads_trig == Some(trig) { self.ads_held = pressed; consumed = true; }

            if self.cfg.left_stick.enabled && self.cfg.left_stick.wasd {
                let mut changed = false;
                for i in 0..4 {
                    if self.move_keys[i] == trig { self.move_held[i] = pressed; changed = true; consumed = true; }
                }
                if changed { self.update_left_stick(touch)?; }
            }
        } else {
            if self.cursor_toggle_trig == Some(trig) {
                if pressed { self.toggle_cursor_mode(touch)?; }
                return Ok(KeyResult { toggle_grab: None, consumed: true });
            }
            if self.cursor_active && self.handle_cursor_button(trig, pressed, touch)? {
                return Ok(KeyResult { toggle_grab: None, consumed: true });
            }
            if pressed && self.rs_cancel_trig == Some(trig) && self.rs_slot.is_some() {
                if let Some(slot) = self.rs_slot.take() {
                    let (c, _, _) = self.active_right_params();
                    let _ = touch.touch_norm(slot, c[0], c[1]);
                    let _ = touch.free_slot(slot);
                    self.rs_canceled = true;
                    self.rs_aim_history.clear();
                }
                return Ok(KeyResult { toggle_grab: None, consumed: true });
            }
        }

        if code == self.shift_key { self.shift_held = pressed; consumed = true; }
        if self.handle_trigger(trig, pressed, touch)? { consumed = true; }
        Ok(KeyResult { toggle_grab: None, consumed })
    }

    pub fn on_mouse_move(&mut self, dx: i32, dy: i32, touch: &mut TouchScreen) -> Result<()> {
        if !self.grab_enabled || self.editor_mode || self.cfg.general.input_mode != InputMode::Kbm { return Ok(()); }
        let (sw, sh) = touch.screen_aspect();
        let aspect = sw / sh;
        let sx_sign = if self.cfg.mouse_aim.invert_x { -1.0 } else { 1.0 };
        let sy_sign = if self.cfg.mouse_aim.invert_y { -1.0 } else { 1.0 };

        if self.cursor_active {
            let ndx = (dx as f32) * self.cfg.mouse_aim.sens_x * 0.85 * sx_sign;
            let ndy = (dy as f32) * self.cfg.mouse_aim.sens_y * 0.85 * aspect * sy_sign;
            self.cursor_x = (self.cursor_x + ndx).clamp(0.01, 0.99);
            self.cursor_y = (self.cursor_y + ndy).clamp(0.01, 0.99);
            if let Some(slot) = self.cursor_slot { touch.touch_norm(slot, self.cursor_x, self.cursor_y)?; }
            return Ok(());
        }

        if !self.cfg.mouse_aim.enabled { return Ok(()); }
        let mult = if self.ads_held { self.cfg.mouse_aim.ads_mult } else { 1.0 };

        let accel = self.cfg.mouse_aim.accel.clamp(0.5, 2.5);
        let speed_mag = ((dx * dx + dy * dy) as f32).sqrt();
        let accel_mult = if (accel - 1.0).abs() > 0.01 && speed_mag > 1.0 {
            (speed_mag / 6.0).powf(accel - 1.0).clamp(0.6, 2.2)
        } else {
            1.0
        };

        let mut ndx = (dx as f32) * self.cfg.mouse_aim.sens_x * mult * accel_mult * sx_sign;
        let ndy = (dy as f32) * self.cfg.mouse_aim.sens_y * mult * accel_mult * aspect * sy_sign;

        if self.cfg.mouse_aim.jitter > 0 {
            self.jitter_phase = -self.jitter_phase;
            let j = (self.cfg.mouse_aim.jitter.min(3) as f32) / sw;
            ndx += j * self.jitter_phase as f32;
        }

        let alpha = self.cfg.mouse_aim.smoothing.clamp(0.0, 0.85);
        if alpha > 0.01 {
            self.mouse_dx_acc = self.mouse_dx_acc * alpha + ndx * (1.0 - alpha);
            self.mouse_dy_acc = self.mouse_dy_acc * alpha + ndy * (1.0 - alpha);
            self.mouse_x += self.mouse_dx_acc;
            self.mouse_y += self.mouse_dy_acc;
        } else {
            self.mouse_x += ndx;
            self.mouse_y += ndy;
        }
        self.mouse_last_move = Some(Instant::now());

        let cx = self.cfg.mouse_aim.center[0];
        let cy = self.cfg.mouse_aim.center[1];
        let r = self.cfg.mouse_aim.box_radius;

        if (self.mouse_x - cx).abs() > r || (self.mouse_y - cy).abs() > r {
            if let Some(slot) = self.mouse_slot.take() { touch.free_slot(slot)?; }
            self.mouse_x = cx + ndx;
            self.mouse_y = cy + ndy;
        }

        let slot = match self.mouse_slot {
            Some(s) => s,
            None => match touch.alloc_slot() {
                Some(s) => { self.mouse_slot = Some(s); touch.touch_norm(s, cx, cy)?; return Ok(()); }
                None => return Ok(()),
            },
        };
        touch.touch_norm(slot, self.mouse_x, self.mouse_y)?;
        Ok(())
    }

    pub fn on_mouse_wheel(&mut self, delta: i32, touch: &mut TouchScreen) -> Result<()> {
        if delta == 0 || !self.grab_enabled || self.editor_mode || self.cfg.general.input_mode != InputMode::Kbm { return Ok(()); }
        let trig = if delta > 0 { TriggerInput::WheelUp } else { TriggerInput::WheelDown };
        self.record_last_input(trig);

        if self.cursor_active {
            let dir = if delta > 0 { 0.14 } else { -0.14 };
            let cx = self.cursor_x;
            let cy = self.cursor_y;
            let mtx = self.macro_tx.clone();
            let tag = self.next_macro_tag;
            self.next_macro_tag = self.next_macro_tag.wrapping_add(1).max(1);
            tokio::spawn(async move {
                let _ = mtx.send(MacroMsg::Touch { tag, pos: [cx, cy], down: true });
                tokio::time::sleep(Duration::from_millis(16)).await;
                let _ = mtx.send(MacroMsg::Touch { tag, pos: [cx, (cy + dir).clamp(0.05, 0.95)], down: true });
                tokio::time::sleep(Duration::from_millis(16)).await;
                let _ = mtx.send(MacroMsg::Touch { tag, pos: [cx, cy], down: false });
            });
            return Ok(());
        }

        self.handle_trigger(trig, true, touch)?;
        self.handle_trigger(trig, false, touch)?;
        Ok(())
    }

    pub fn on_axis(
        &mut self,
        code: AbsoluteAxisCode,
        value: i32,
        min: i32,
        max: i32,
        touch: &mut TouchScreen,
    ) -> Result<()> {
        if self.inspect && code != AbsoluteAxisCode::ABS_MT_POSITION_X {
            let norm = if max > min { 2.0 * ((value - min) as f32 / (max - min) as f32) - 1.0 } else { 0.0 };
            if norm.abs() > 0.25 || code == AbsoluteAxisCode::ABS_HAT0X || code == AbsoluteAxisCode::ABS_HAT0Y {
                println!("[inspect] AXIS {:?} raw={} (min={}, max={}, norm={:.2})", code, value, min, max, norm);
            }
        }
        if self.cfg.general.input_mode != InputMode::Gamepad { return Ok(()); }

        if code == AbsoluteAxisCode::ABS_HAT0X {
            if value != self.hat_x {
                self.hat_x = value;
                if value < 0 { self.record_last_input(TriggerInput::DpadLeft); }
                if value > 0 { self.record_last_input(TriggerInput::DpadRight); }
                if self.grab_enabled && !self.editor_mode && !self.cursor_active {
                    self.handle_trigger(TriggerInput::DpadLeft, value < 0, touch)?;
                    self.handle_trigger(TriggerInput::DpadRight, value > 0, touch)?;
                }
            }
            return Ok(());
        }
        if code == AbsoluteAxisCode::ABS_HAT0Y {
            if value != self.hat_y {
                self.hat_y = value;
                if value < 0 { self.record_last_input(TriggerInput::DpadUp); }
                if value > 0 { self.record_last_input(TriggerInput::DpadDown); }
                if self.grab_enabled && !self.editor_mode && !self.cursor_active {
                    self.handle_trigger(TriggerInput::DpadUp, value < 0, touch)?;
                    self.handle_trigger(TriggerInput::DpadDown, value > 0, touch)?;
                }
            }
            return Ok(());
        }

        if code == self.trig_l_ax {
            let v = if max > min { (value - min) as f32 / (max - min) as f32 } else { 0.0 };
            let pressed = v >= self.cfg.general.trigger_threshold;
            if pressed != self.trig_l_pressed {
                self.trig_l_pressed = pressed;
                if pressed { self.record_last_input(TriggerInput::TriggerLeft); }
                if self.grab_enabled && !self.editor_mode {
                    if pressed && self.cursor_toggle_trig == Some(TriggerInput::TriggerLeft) {
                        self.toggle_cursor_mode(touch)?;
                    } else if self.cursor_active {
                        let _ = self.handle_cursor_button(TriggerInput::TriggerLeft, pressed, touch)?;
                    } else {
                        self.handle_trigger(TriggerInput::TriggerLeft, pressed, touch)?;
                    }
                }
            }
            return Ok(());
        }
        if code == self.trig_r_ax {
            let v = if max > min { (value - min) as f32 / (max - min) as f32 } else { 0.0 };
            let pressed = v >= self.cfg.general.trigger_threshold;
            if pressed != self.trig_r_pressed {
                self.trig_r_pressed = pressed;
                if pressed { self.record_last_input(TriggerInput::TriggerRight); }
                if self.grab_enabled && !self.editor_mode {
                    if pressed && self.cursor_toggle_trig == Some(TriggerInput::TriggerRight) {
                        self.toggle_cursor_mode(touch)?;
                    } else if self.cursor_active {
                        let _ = self.handle_cursor_button(TriggerInput::TriggerRight, pressed, touch)?;
                    } else {
                        self.handle_trigger(TriggerInput::TriggerRight, pressed, touch)?;
                    }
                }
            }
            return Ok(());
        }

        if !self.grab_enabled || self.editor_mode { return Ok(()); }

        let norm = if max > min { 2.0 * ((value - min) as f32 / (max - min) as f32) - 1.0 } else { 0.0 };
        if code == self.ls_ax_x { self.ls_raw_x = if self.cfg.left_stick.invert_x { -norm } else { norm }; }
        else if code == self.ls_ax_y { self.ls_raw_y = if self.cfg.left_stick.invert_y { -norm } else { norm }; }
        if code == self.rs_ax_x { self.rs_raw_x = if self.cfg.right_stick_cam.invert_x { -norm } else { norm }; }
        else if code == self.rs_ax_y { self.rs_raw_y = if self.cfg.right_stick_cam.invert_y { -norm } else { norm }; }
        Ok(())
    }

    pub fn on_tick(&mut self, touch: &mut TouchScreen) -> Result<()> {
        if !self.grab_enabled || self.editor_mode { return Ok(()); }
        let now = Instant::now();
        let is_kbm = self.cfg.general.input_mode == InputMode::Kbm;

        if self.cursor_active && !is_kbm {
            let alpha = self.cfg.cursor.smoothing.clamp(0.0, 0.9);
            self.cursor_smooth_x = self.cursor_smooth_x * alpha + self.rs_raw_x * (1.0 - alpha);
            self.cursor_smooth_y = self.cursor_smooth_y * alpha + self.rs_raw_y * (1.0 - alpha);
            let mut rx = self.cursor_smooth_x;
            let mut ry = self.cursor_smooth_y;
            if self.cfg.cursor.invert_x { rx = -rx; }
            if self.cfg.cursor.invert_y { ry = -ry; }
            let (sx, sy) = shape_stick(rx, ry, self.cfg.cursor.deadzone, 0.0, self.cfg.cursor.curve);

            if self.cfg.cursor.mode == CursorMode::Native {
                if sx.abs() > 0.001 || sy.abs() > 0.001 {
                    let px_speed = if self.cfg.cursor.speed < 1.0 { self.cfg.cursor.speed * 2000.0 } else { self.cfg.cursor.speed };
                    let tx = sx * px_speed + self.cur_rem_x;
                    let ty = sy * px_speed + self.cur_rem_y;
                    let dx = tx.trunc() as i32;
                    let dy = ty.trunc() as i32;
                    self.cur_rem_x = tx - dx as f32;
                    self.cur_rem_y = ty - dy as f32;
                    if let Some(vc) = &mut self.virtual_cursor { let _ = vc.move_rel(dx, dy); }
                }
                if self.cfg.cursor.scroll_with_left_stick && self.ls_raw_y.abs() > 0.35 && now.duration_since(self.last_scroll_at) >= Duration::from_millis(110) {
                    self.last_scroll_at = now;
                    if let Some(vc) = &mut self.virtual_cursor { let _ = vc.scroll(if self.ls_raw_y < 0.0 { 1 } else { -1 }); }
                }
            } else {
                if sx.abs() > 0.001 || sy.abs() > 0.001 {
                    let (sw, sh) = touch.screen_aspect();
                    let aspect = sw / sh;
                    let n_speed = if self.cfg.cursor.speed > 0.5 { self.cfg.cursor.speed * 0.00045 } else { self.cfg.cursor.speed };
                    self.cursor_x = (self.cursor_x + sx * n_speed).clamp(0.01, 0.99);
                    self.cursor_y = (self.cursor_y + sy * n_speed * aspect).clamp(0.01, 0.99);
                    if let Some(slot) = self.cursor_slot { touch.touch_norm(slot, self.cursor_x, self.cursor_y)?; }
                }
                if self.cfg.cursor.scroll_with_left_stick {
                    if self.ls_raw_y.abs() > 0.30 {
                        let slot = match self.scroll_slot {
                            Some(s) => s,
                            None => match touch.alloc_slot() {
                                Some(s) => { self.scroll_slot = Some(s); self.scroll_y = 0.5; touch.touch_norm(s, 0.5, 0.5)?; s }
                                None => return Ok(()),
                            },
                        };
                        self.scroll_y -= self.ls_raw_y * 0.012;
                        if self.scroll_y < 0.2 || self.scroll_y > 0.8 { touch.free_slot(slot)?; self.scroll_slot = None; } else { touch.touch_norm(slot, 0.5, self.scroll_y)?; }
                    } else if let Some(s) = self.scroll_slot.take() { touch.free_slot(s)?; }
                }
            }
            return Ok(());
        }

        if is_kbm {
            if self.cfg.mouse_aim.enabled && !self.cursor_active {
                if let Some(last) = self.mouse_last_move {
                    if now.duration_since(last) >= Duration::from_millis(self.cfg.mouse_aim.reset_idle_ms) {
                        if let Some(slot) = self.mouse_slot.take() { touch.free_slot(slot)?; }
                        self.mouse_x = self.cfg.mouse_aim.center[0];
                        self.mouse_y = self.cfg.mouse_aim.center[1];
                        self.mouse_last_move = None;
                    }
                }
            }
        } else {
            if self.cfg.left_stick.enabled {
                let alpha = self.cfg.left_stick.smoothing.clamp(0.0, 0.9);
                self.ls_smooth_x = self.ls_smooth_x * alpha + self.ls_raw_x * (1.0 - alpha);
                self.ls_smooth_y = self.ls_smooth_y * alpha + self.ls_raw_y * (1.0 - alpha);
                self.update_left_stick(touch)?;
            }
            if self.cfg.right_stick_cam.enabled {
                let alpha = self.cfg.right_stick_cam.smoothing.clamp(0.0, 0.9);
                self.rs_smooth_x = self.rs_smooth_x * alpha + self.rs_raw_x * (1.0 - alpha);
                self.rs_smooth_y = self.rs_smooth_y * alpha + self.rs_raw_y * (1.0 - alpha);
                if self.cfg.right_stick_cam.mode == RightStickMode::Camera && self.held_extra_right.is_none() && self.toggled_extra_right.is_none() {
                    self.tick_right_stick_camera(touch)?;
                } else {
                    self.tick_right_stick_moba(touch, now)?;
                }
            }
        }

        for b in self.active_binds.values_mut() {
            if b.turbo_ms > 0 && now.duration_since(b.last_toggle) >= Duration::from_millis(b.turbo_ms) {
                b.last_toggle = now;
                b.down = !b.down;
                for (i, &slot) in b.slots.iter().enumerate() {
                    if b.down { let p = b.points[i]; touch.touch_norm(slot, p[0], p[1])?; } else { touch.touch_up(slot)?; }
                }
            }
        }
        Ok(())
    }

    fn tick_right_stick_camera(&mut self, touch: &mut TouchScreen) -> Result<()> {
        let (sx, sy) = shape_stick(self.rs_smooth_x, self.rs_smooth_y, self.cfg.right_stick_cam.deadzone, self.cfg.right_stick_cam.anti_deadzone, self.cfg.right_stick_cam.curve);
        if sx.abs() > 0.001 || sy.abs() > 0.001 {
            if self.rs_wait_ticks > 0 { self.rs_wait_ticks -= 1; }
            else if self.rs_slot.is_none() {
                self.rs_cur_x = self.cfg.right_stick_cam.center[0];
                self.rs_cur_y = self.cfg.right_stick_cam.center[1];
                if let Some(s) = touch.alloc_slot() { self.rs_slot = Some(s); touch.touch_norm(s, self.rs_cur_x, self.rs_cur_y)?; }
            } else {
                let (sw, sh) = touch.screen_aspect();
                let aspect = sw / sh;
                self.rs_cur_x += sx * self.cfg.right_stick_cam.speed;
                self.rs_cur_y += sy * self.cfg.right_stick_cam.speed * aspect;
                let cx = self.cfg.right_stick_cam.center[0];
                let cy = self.cfg.right_stick_cam.center[1];
                if (self.rs_cur_x - cx).abs() > self.cfg.right_stick_cam.box_x || (self.rs_cur_y - cy).abs() > self.cfg.right_stick_cam.box_y {
                    if let Some(s) = self.rs_slot.take() { touch.free_slot(s)?; }
                    self.rs_wait_ticks = self.cfg.right_stick_cam.recenter_pause_ticks;
                } else if let Some(slot) = self.rs_slot { touch.touch_norm(slot, self.rs_cur_x, self.rs_cur_y)?; }
            }
        } else if let Some(s) = self.rs_slot.take() {
            touch.free_slot(s)?;
            self.rs_cur_x = self.cfg.right_stick_cam.center[0];
            self.rs_cur_y = self.cfg.right_stick_cam.center[1];
            self.rs_wait_ticks = 0;
        }
        Ok(())
    }

    fn tick_right_stick_moba(&mut self, touch: &mut TouchScreen, now: Instant) -> Result<()> {
        let raw_mag = (self.rs_raw_x * self.rs_raw_x + self.rs_raw_y * self.rs_raw_y).sqrt();
        let engage_dz = self.cfg.right_stick_cam.engage_deadzone.max(self.cfg.right_stick_cam.deadzone);
        if self.rs_canceled { if raw_mag < self.cfg.right_stick_cam.deadzone { self.rs_canceled = false; } return Ok(()); }

        let (center, radius, min_r_cfg) = self.active_right_params();
        let (sw, sh) = touch.screen_aspect();
        let short = sw.min(sh);
        let rx = radius * (short / sw);
        let ry = radius * (short / sh);
        let cx = center[0];
        let cy = center[1];

        if raw_mag >= engage_dz {
            let (sx, sy) = shape_stick(self.rs_smooth_x, self.rs_smooth_y, self.cfg.right_stick_cam.deadzone, self.cfg.right_stick_cam.anti_deadzone, self.cfg.right_stick_cam.curve);
            let mag = (sx * sx + sy * sy).sqrt();
            if mag > 0.01 {
                let min_r = min_r_cfg.clamp(0.0, 0.9);
                let scaled_mag = min_r + mag * (1.0 - min_r);
                let fx = (sx / mag) * scaled_mag;
                let fy = (sy / mag) * scaled_mag;
                while let Some((_, _, _, t)) = self.rs_aim_history.front() {
                    if now.duration_since(*t) > Duration::from_millis(120) { self.rs_aim_history.pop_front(); } else { break; }
                }
                self.rs_aim_history.push_back((fx, fy, scaled_mag, now));
                let mut draw_x = fx;
                let mut draw_y = fy;
                if self.cfg.right_stick_cam.anti_springback {
                    if let Some(&(hx, hy, hm, _)) = self.rs_aim_history.iter().rev().find(|(_, _, m, t)| now.duration_since(*t) >= Duration::from_millis(35) && *m > 0.45) {
                        if hm - scaled_mag > 0.20 { draw_x = hx; draw_y = hy; }
                    }
                }
                let tx = cx + draw_x * rx;
                let ty = cy + draw_y * ry;
                let slot = match self.rs_slot {
                    Some(s) => s,
                    None => match touch.alloc_slot() {
                        Some(s) => { self.rs_slot = Some(s); touch.touch_norm(s, cx, cy)?; return Ok(()); }
                        None => return Ok(()),
                    },
                };
                touch.touch_norm(slot, tx, ty)?;
            }
        } else if let Some(slot) = self.rs_slot.take() {
            if self.cfg.right_stick_cam.anti_springback {
                if let Some(&(hx, hy, _, _)) = self.rs_aim_history.iter().find(|(_, _, m, t)| now.duration_since(*t) <= Duration::from_millis(95) && *m >= 0.42) {
                    let _ = touch.touch_norm(slot, cx + hx * rx, cy + hy * ry);
                }
            }
            touch.free_slot(slot)?;
            self.rs_aim_history.clear();
        }
        Ok(())
    }

    fn update_left_stick(&mut self, touch: &mut TouchScreen) -> Result<()> {
        let is_kbm = self.cfg.general.input_mode == InputMode::Kbm;
        let (ax, ay) = if is_kbm {
            (0.0, 0.0)
        } else {
            shape_stick(self.ls_smooth_x, self.ls_smooth_y, self.cfg.left_stick.deadzone, self.cfg.left_stick.anti_deadzone, self.cfg.left_stick.curve)
        };

        let (mut wx, mut wy) = if is_kbm && self.cfg.left_stick.wasd {
            (
                (self.move_held[3] as i32 - self.move_held[1] as i32) as f32,
                (self.move_held[2] as i32 - self.move_held[0] as i32) as f32,
            )
        } else {
            (0.0, 0.0)
        };
        let wmag = (wx * wx + wy * wy).sqrt();
        if wmag > 1.0 { wx /= wmag; wy /= wmag; }
        if self.walk_held {
            wx *= self.cfg.left_stick.walk_scale;
            wy *= self.cfg.left_stick.walk_scale;
        } else if self.sprint_held {
            wx *= self.cfg.left_stick.sprint_scale;
            wy *= self.cfg.left_stick.sprint_scale;
        } else {
            wx *= self.cfg.left_stick.base_scale;
            wy *= self.cfg.left_stick.base_scale;
        }

        let fx = ax + wx;
        let fy = ay + wy;
        let fmag = (fx * fx + fy * fy).sqrt();

        if fmag > 0.01 {
            let (center, radius) = self.active_left_params();
            let (sw, sh) = touch.screen_aspect();
            let short = sw.min(sh);
            let rx = radius * (short / sw);
            let ry = radius * (short / sh);
            let tx = center[0] + fx * rx;
            let ty = center[1] + fy * ry;
            let slot = match self.ls_slot {
                Some(s) => s,
                None => match touch.alloc_slot() {
                    Some(s) => { self.ls_slot = Some(s); s }
                    None => return Ok(()),
                },
            };
            touch.touch_norm(slot, tx, ty)?;
        } else if let Some(slot) = self.ls_slot.take() {
            touch.free_slot(slot)?;
        }
        Ok(())
    }

    fn chord_ready(&self, inputs: &[TriggerInput], current: TriggerInput) -> bool {
        inputs.contains(&current) && inputs.iter().all(|t| self.held_triggers.contains(t))
    }

    fn execute_bind(&mut self, idx: usize, b_is_press: bool, touch: &mut TouchScreen) -> Result<()> {
        let b = &self.binds[idx];
        if let Some(sys) = &b.system {
            if b_is_press {
                match sys.as_str() {
                    "home" => run_android_keyevent("KEYCODE_HOME"),
                    "back" => run_android_keyevent("KEYCODE_BACK"),
                    "recents" => run_android_keyevent("KEYCODE_APP_SWITCH"),
                    other => println!("[warn] Unknown system action: {other}"),
                }
            }
            return Ok(());
        }
        if let Some(end) = b.swipe_to {
            let start = b.points[0];
            let ms = b.swipe_ms.max(24);
            let tag = self.next_macro_tag;
            self.next_macro_tag = self.next_macro_tag.wrapping_add(1).max(1);
            let mtx = self.macro_tx.clone();
            tokio::spawn(async move {
                let steps = (ms / 8).max(3);
                for s in 0..=steps {
                    let t = s as f32 / steps as f32;
                    let px = start[0] + (end[0] - start[0]) * t;
                    let py = start[1] + (end[1] - start[1]) * t;
                    let _ = mtx.send(MacroMsg::Touch { tag, pos: [px, py], down: true });
                    tokio::time::sleep(Duration::from_millis(8)).await;
                }
                let _ = mtx.send(MacroMsg::Touch { tag, pos: end, down: false });
            });
            return Ok(());
        }
        if b.points.len() > 1 && b.multi_mode == MultiMode::Sequence {
            let tag = self.next_macro_tag;
            self.next_macro_tag = self.next_macro_tag.wrapping_add(1).max(1);
            let pts = b.points.clone();
            let hold_ms = b.seq_hold_ms.max(10);
            let delay_ms = b.seq_delay_ms;
            let mtx = self.macro_tx.clone();
            tokio::spawn(async move {
                for pt in pts {
                    let _ = mtx.send(MacroMsg::Touch { tag, pos: pt, down: true });
                    tokio::time::sleep(Duration::from_millis(hold_ms)).await;
                    let _ = mtx.send(MacroMsg::Touch { tag, pos: pt, down: false });
                    if delay_ms > 0 { tokio::time::sleep(Duration::from_millis(delay_ms)).await; }
                }
            });
            return Ok(());
        }
        if b.on_release {
            let tag = self.next_macro_tag;
            self.next_macro_tag = self.next_macro_tag.wrapping_add(1).max(1);
            let pts = b.points.clone();
            let mtx = self.macro_tx.clone();
            tokio::spawn(async move {
                if let Some(&pt) = pts.first() {
                    let _ = mtx.send(MacroMsg::Touch { tag, pos: pt, down: true });
                    tokio::time::sleep(Duration::from_millis(35)).await;
                    let _ = mtx.send(MacroMsg::Touch { tag, pos: pt, down: false });
                }
            });
            return Ok(());
        }
        if b.mode == BindMode::Toggle {
            if let Some(ab) = self.active_binds.remove(&idx) {
                for slot in ab.slots { touch.free_slot(slot)?; }
                return Ok(());
            }
        }
        if !self.active_binds.contains_key(&idx) {
            let mut slots = Vec::with_capacity(b.points.len());
            let mut used_pts = Vec::with_capacity(b.points.len());
            for &pt in &b.points {
                if let Some(slot) = touch.alloc_slot() {
                    touch.touch_norm(slot, pt[0], pt[1])?;
                    slots.push(slot);
                    used_pts.push(pt);
                }
            }
            if !slots.is_empty() {
                self.active_binds.insert(idx, ActiveBind {
                    inputs: b.inputs.clone(),
                    slots,
                    points: used_pts,
                    turbo_ms: b.turbo_ms,
                    mode: b.mode,
                    down: true,
                    last_toggle: Instant::now(),
                });
            }
        }
        Ok(())
    }

    fn release_active_bind_touches(&mut self, touch: &mut TouchScreen) -> Result<()> {
        let keys: Vec<usize> = self.active_binds.keys().copied().collect();
        for idx in keys {
            if let Some(ab) = self.active_binds.remove(&idx) {
                for slot in ab.slots { touch.free_slot(slot)?; }
            }
        }
        Ok(())
    }

    fn collect_layer_matches(&self, layer: usize, input: TriggerInput) -> Vec<usize> {
        let has_shift = self.shift_held && self.binds.iter().any(|b| b.switch_to_layer.is_none() && b.layer == layer && b.shift && self.chord_ready(&b.inputs, input));
        let has_chord = self.binds.iter().any(|b| b.switch_to_layer.is_none() && b.layer == layer && b.shift == has_shift && b.inputs.len() > 1 && self.chord_ready(&b.inputs, input));
        let mut out = Vec::new();
        for (idx, b) in self.binds.iter().enumerate() {
            if b.switch_to_layer.is_none() && b.layer == layer && !b.on_release && b.shift == has_shift && self.chord_ready(&b.inputs, input) && (b.inputs.len() > 1 || !has_chord) {
                out.push(idx);
            }
        }
        out
    }

    fn handle_trigger(&mut self, input: TriggerInput, pressed: bool, touch: &mut TouchScreen) -> Result<bool> {
        let mut used = false;
        if pressed {
            if !self.held_triggers.insert(input) { return Ok(false); }

            // 0. Переключатели слоёв (работают из любого слоя; повтор на активном слое -> в 0, на другой -> в нужный слой)
            let has_sw_chord = self.binds.iter().any(|b| b.switch_to_layer.is_some() && b.inputs.len() > 1 && self.chord_ready(&b.inputs, input));
            let mut sw_hit: Option<(usize, BindMode, Vec<TriggerInput>)> = None;
            for b in &self.binds {
                if let Some(target) = b.switch_to_layer {
                    if self.chord_ready(&b.inputs, input) && (b.inputs.len() > 1 || !has_sw_chord) {
                        sw_hit = Some((target, b.mode, b.inputs.clone()));
                        break;
                    }
                }
            }
            if let Some((target, mode, inputs)) = sw_hit {
                self.release_active_bind_touches(touch)?;
                if mode == BindMode::Hold {
                    if self.layer_hold_origin.is_none() {
                        self.layer_hold_origin = Some((self.active_layer, inputs));
                    }
                    self.active_layer = target;
                } else {
                    self.layer_hold_origin = None;
                    self.active_layer = if self.active_layer == target { 0 } else { target };
                }
                println!("[*] Active layer -> {}", self.active_layer);
                return Ok(true);
            }

            // 1. 3-й и доп. стики геймпада (работают независимо от слоёв)
            if self.cfg.general.input_mode == InputMode::Gamepad {
                let has_es_shift = self.shift_held && self.extra_sticks.iter().any(|e| e.shift && self.chord_ready(&e.triggers, input));
                let has_es_chord = self.extra_sticks.iter().any(|e| e.shift == has_es_shift && e.triggers.len() > 1 && self.chord_ready(&e.triggers, input));
                for (idx, es) in self.extra_sticks.iter().enumerate() {
                    if es.shift == has_es_shift && self.chord_ready(&es.triggers, input) && (es.triggers.len() > 1 || !has_es_chord) {
                        used = true;
                        if es.target_left {
                            if let Some(s) = self.ls_slot.take() { touch.free_slot(s)?; }
                            if es.mode == BindMode::Toggle { self.toggled_extra_left = if self.toggled_extra_left == Some(idx) { None } else { Some(idx) }; }
                            else { self.held_extra_left = Some(idx); }
                        } else {
                            if let Some(s) = self.rs_slot.take() { touch.free_slot(s)?; self.rs_aim_history.clear(); }
                            if es.mode == BindMode::Toggle { self.toggled_extra_right = if self.toggled_extra_right == Some(idx) { None } else { Some(idx) }; }
                            else { self.held_extra_right = Some(idx); }
                        }
                    }
                }
            }

            // 2. Бинды текущего слоя (если не задано на текущем слое и включено наследование -> берём со Слоя 0)
            let mut matched = self.collect_layer_matches(self.active_layer, input);
            if matched.is_empty() && self.active_layer > 0 && self.cfg.general.layer_inherit {
                let has_any_on_cur = self.binds.iter().any(|b| b.switch_to_layer.is_none() && b.layer == self.active_layer && self.chord_ready(&b.inputs, input));
                if !has_any_on_cur {
                    matched = self.collect_layer_matches(0, input);
                }
            }
            for idx in matched { used = true; self.execute_bind(idx, true, touch)?; }

            let has_macro_shift = self.shift_held && self.macros.iter().any(|m| m.shift && self.chord_ready(&m.inputs, input));
            let has_macro_chord = self.macros.iter().any(|m| m.shift == has_macro_shift && m.inputs.len() > 1 && self.chord_ready(&m.inputs, input));
            for m in &self.macros {
                if m.shift == has_macro_shift && self.chord_ready(&m.inputs, input) && (m.inputs.len() > 1 || !has_macro_chord) {
                    used = true;
                    let tag = self.next_macro_tag;
                    self.next_macro_tag = self.next_macro_tag.wrapping_add(1).max(1);
                    let steps = m.steps.clone();
                    let mtx = self.macro_tx.clone();
                    tokio::spawn(async move {
                        for step in steps {
                            let _ = mtx.send(MacroMsg::Touch { tag, pos: step.pos, down: true });
                            tokio::time::sleep(Duration::from_millis(step.hold_ms.max(10))).await;
                            let _ = mtx.send(MacroMsg::Touch { tag, pos: step.pos, down: false });
                            if step.wait_after_ms > 0 { tokio::time::sleep(Duration::from_millis(step.wait_after_ms)).await; }
                        }
                    });
                }
            }
        } else {
            if let Some((prev_layer, ref hold_inputs)) = self.layer_hold_origin {
                if hold_inputs.contains(&input) {
                    self.release_active_bind_touches(touch)?;
                    self.active_layer = prev_layer;
                    self.layer_hold_origin = None;
                    println!("[*] Active layer -> {}", self.active_layer);
                    used = true;
                }
            }
            let mut rel_matched = Vec::new();
            for (idx, b) in self.binds.iter().enumerate() {
                if b.switch_to_layer.is_none() && b.layer == self.active_layer && b.on_release && self.chord_ready(&b.inputs, input) {
                    rel_matched.push(idx);
                }
            }
            if rel_matched.is_empty() && self.active_layer > 0 && self.cfg.general.layer_inherit {
                for (idx, b) in self.binds.iter().enumerate() {
                    if b.switch_to_layer.is_none() && b.layer == 0 && b.on_release && self.chord_ready(&b.inputs, input) {
                        rel_matched.push(idx);
                    }
                }
            }
            for idx in rel_matched { used = true; self.execute_bind(idx, false, touch)?; }

            self.held_triggers.remove(&input);
            if let Some(idx) = self.held_extra_right {
                if self.extra_sticks.get(idx).is_some_and(|e| e.triggers.contains(&input)) {
                    if let Some(slot) = self.rs_slot.take() { touch.free_slot(slot)?; self.rs_aim_history.clear(); }
                    self.held_extra_right = None;
                }
            }
            if let Some(idx) = self.held_extra_left {
                if self.extra_sticks.get(idx).is_some_and(|e| e.triggers.contains(&input)) {
                    if let Some(slot) = self.ls_slot.take() { touch.free_slot(slot)?; }
                    self.held_extra_left = None;
                }
            }
            let to_remove: Vec<usize> = self
                .active_binds
                .iter()
                .filter(|(_, ab)| ab.mode == BindMode::Hold && ab.inputs.contains(&input))
                .map(|(idx, _)| *idx)
                .collect();
            for idx in to_remove {
                used = true;
                if let Some(ab) = self.active_binds.remove(&idx) {
                    for slot in ab.slots { touch.free_slot(slot)?; }
                }
            }
        }
        Ok(used)
    }
}
