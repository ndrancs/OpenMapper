#!/usr/bin/env fish
cargo zigbuild --release --target aarch64-unknown-linux-musl
or exit 1

adb push target/aarch64-unknown-linux-musl/release/rootmapper /data/local/tmp/rootmapper
or exit 1

if test -f profile.toml
    adb push profile.toml /data/local/tmp/profile.toml
    or exit 1
end

adb shell chmod +x /data/local/tmp/rootmapper
or exit 1

echo ">>> Running on 1+ 10T (Ctrl+C to exit)..."
adb shell -t "su -c /data/local/tmp/rootmapper"
