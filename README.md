# OpenMapper

Open-source low-latency Android input mapper with **Root (evdev + uinput)** and **Shizuku** modes, Material You UI, and a floating overlay editor.

> **Test Build:** Currently works reliably with **USB / Bluetooth gamepads**. Full keyboard & mouse support is coming soon.

## Features
- **Root (evdev + uinput)** 10-slot multitouch daemon in Rust + rootless **Shizuku** mode
- **Material You UI** with System / Light / Dark + Deep Black (AMOLED) toggle
- **Languages:** English (default), Russian, Polish, German
- **Visual Overlay Editor** directly on top of games
- **MOBA / Brawl Stars Ready:** anti-springback, curve, deadzone, anti-deadzone, smoothing, invert X/Y, cancel key, and **3+ extra sticks** (Hold/Toggle)
- **Button Chords & Multi-Touch:** combos (BTN_LB+BTN_A) and 2+ simultaneous or sequential taps per button
- **Touch Cursor Mode:** pointer driven by the right stick
- **Global & Per-App Profiles:** import/export .toml / .json configs, non-system app picker with system toggle

## Build (Arch Linux / Fish)
    rustup target add aarch64-unknown-linux-musl
    ./build_all.fish

## License
MIT License — Copyright (c) 2026 [xnstk](https://github.com/xnstk)
