#!/usr/bin/env fish
cd ~/dev/rootmapper

cargo zigbuild --release --target aarch64-unknown-linux-musl
or exit 1

cp target/aarch64-unknown-linux-musl/release/rootmapper overlay-app/app/src/main/assets/rootmapper
or exit 1

if test -f profile.toml
    cp profile.toml overlay-app/app/src/main/assets/default_profile.toml
end

cd overlay-app
./gradlew assembleDebug
or exit 1

echo ">>> APK ready: ~/dev/rootmapper/overlay-app/app/build/outputs/apk/debug/app-debug.apk"
if adb get-state >/dev/null 2>&1
    adb install -r app/build/outputs/apk/debug/app-debug.apk
end
