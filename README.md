**English** | [Русский](README.ru.md)

# OpenMapper — Beta 1.0

Open-source Android input mapper (Shizuku + Root evdev/uinput) with Material You overlay editor.

> Test Build (Beta 1.0): bugs and breakages are possible.

## Architecture
- Root Mode: Linux Kernel evdev exclusive capture (EVIOCGRAB) + uinput Type-B multitouch (< 0.5 ms latency).
- Shizuku Mode: Rootless InputManager shell injection + optimized Accessibility service.

## Key Features
- Separated Modes: Independent pipelines and profile folders for Keyboard & Mouse and Gamepad.
- Keyboard & Mouse (FPS): Unbounded camera, ADS multiplier (RMB), EMA smoothing, accel, anti-cheat jitter, center crosshair overlay, Quick Alt loot-cursor, 4-key movement (WASD) + Walk/Sprint modifiers, wheel, MB4/MB5.
- Gamepad (MOBA / Brawl Stars): Right-stick camera vs twin-stick aiming, Anti-Springback algorithm, aim cancel key (BTN_B), 3+ extra virtual sticks (S1, S2...) with Hold/Toggle, deadzones, curves, smoothing.
- Multi-Layer System: Layers 0, 1, 2+ with Hold/Toggle switches and Layer 0 inheritance, live layer badge on floating bubble (OM*1).
- Chords & Gestures: Button combos (BTN_LB+BTN_A, Ctrl+1), multi-point taps (simultaneous/sequence), swipe gestures, on-release actions, rapid-fire turbo.
- UI & Configs: Material You dynamic theme (System/Light/Dark/AMOLED), 4 languages (RU/EN/PL/DE), config names & descriptions with expandable cards, non-system app picker.
- Single APK: Bundled root daemon inside assets/ with SHA-256 self-updater.

## Requirements
- Min Android: **Android 10 (API 29)** (12+ for Material You colors, 14+ recommended for Shizuku sticks/mouse)
- Modes: **Shizuku** (no Root, default on first launch) or **Root** (evdev + uinput)
- Default on first launch: **Shizuku + Keyboard & Mouse** (choice is saved)

## License
MIT License — Copyright (c) 2026 [xnstk](https://github.com/xnstk)
