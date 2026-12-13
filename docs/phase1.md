# Phase 1 — Windows + Android LAN apps

Public identity: **nameless**. The approved glass infinity-loop icon (v2) is
the identity; launcher/title surfaces show the icon or `∞` only. Inside the
app, a family section presents CONTINUUM. `continuum-share` is an internal
technical name (crates, package ids, exe filename).

## What exists now

- `apps/desktop/` — Tauri v2 shell (transparent window, RTL Arabic glass UI,
  four slots, known-devices list with presence + Refresh, family section,
  diagnostics strip) wired to the core via Tauri commands
  (`identity/devices/refresh/pair/set_pair_code/send_file/send_text/send_clipboard/
  send_folder/add_peer/webdrop_start/webdrop_stop/pairing_sas`). The UI shows
  the WebDrop QR session panel, direct-IP add, and the pairing SAS code.
  `apps/desktop/ui-mockup.html` is the approval mockup; `apps/desktop/src/`
  is the same design as the live frontend.
- `crates/continuum-share-ffi/` — UniFFI facade over the core (coarse JSON /
  path API). Compiles here (`cargo check -p continuum-share-ffi`).
- `apps/android/` — Kotlin/Compose RTL shell over the UniFFI handle:
  devices + Refresh, four slots, text send, family section, share-sheet
  intent filters, `dataSync` foreground-service declaration.
- `scripts/build-android.sh` — cargo-ndk + uniffi-bindgen + Gradle pipeline.

## Honest status / blockers in this environment

- Desktop: Tauri's supported Windows path is MSVC via `cargo-xwin` (downloads
  the Windows SDK) or a Windows CI runner. The GNU target installed here is
  unsupported for Tauri, and `x86_64-w64-mingw32-gcc` is not present in this
  environment, so the Windows exe has **not** been built or run here. The
  frontend and command layer are written against the real core API; the
  core itself is proven by the Phase 0 gate.
- Android: no JDK/Android SDK/NDK in this environment, so no APK has been
  built here. Toolchain needed: OpenJDK 17 + cmdline-tools +
  `platforms;android-35` + build-tools + NDK 27/28 + `cargo-ndk` + Rust
  Android targets (~1.5–2.5 GB download). Debug APK then sideloads to the
  user's phone for the real-device gate.
- UI is **not final** until the user approves the mockup/screenshots.
  Screenshot rendering of the mockup failed here (headless Chrome policy);
  the HTML mockup itself is the review artifact.

## Phase 1 exit gate (needs real devices)

Photo/file/clipboard/text both directions Windows ↔ Android on home Wi-Fi
and on phone hotspot, hotspot toggled while apps stay open (no restart),
≥1 GB transfer measured faster than stock LocalSend on the same
devices/network, and resume after a mid-transfer Wi-Fi drop.

## Design decisions (from Phase 1 research)

- Windows: Tauri v2 — DWM acrylic/mica ladder for true backdrop blur,
  Chromium Arabic shaping + RTL for free, tray/drag-drop/clipboard plugins.
  WebView2 RAM on floor hardware (i5 5th gen / 8 GB / M1000) must be
  measured on the real machine; native Win32 remains the escape hatch.
- Android: UniFFI + cargo-ndk, Compose RTL, MediaStore publish after
  temp-file hash verification, explicit clipboard send (Android 10+ blocks
  background clipboard reads — no silent sync promise).
- BLE/Wi-Fi Direct are Phase 2 (design: `docs/phase2-ble-hotspot.md`);
  cloud presence/relay Phase 3.
