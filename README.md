# ∞ Infinity

Cross-device send/share: one file, no install. The app itself is nameless — the ∞ mark is the identity; `Infinity` / `Infinity Share` is the project name.

Arabic README: [README.ar.md](README.ar.md)

Nameless cross-device send/share application. The approved glass infinity-loop icon is the public identity; `continuum-share` remains only an internal/technical name. Inside the app, a family section presents CONTINUUM. Phase 0 is the shared Rust core and CLI
test harness; there is intentionally no GUI in this phase.

## What Phase 0 contains

- Persistent device identity (Ed25519 signing key + self-signed TLS identity)
- One-time-code pairing with mutual code proof and signatures
- Known-devices store with presence states:
  `online-nearby`, `online-remote`, `offline-last-seen`, `nearby-unpaired`
- Layered LAN discovery:
  - signed UDP multicast announcements
  - mDNS/DNS-SD advertisement and query
  - UDP subnet probe
  - TCP subnet-probe fallback (reciprocal discovery probe)
  - interface-change watcher that rejoins multicast and re-announces
  - diagnostics that explain empty discovery results instead of silent failure
- Chunked, resumable, parallel-stream transfer over TLS
  - 4 MiB default chunks, per-chunk SHA-256, whole-payload SHA-256
  - receiver have-bitmap persisted in a transfer manifest
  - payload kinds for the four UI slots: images, files, clipboard, text
- LocalSend protocol v2 compatibility:
  - multicast announcement listening/sending
  - `register`, `info`, `prepare-upload`, `upload`, `cancel`
  - mTLS client certificate whose fingerprint matches the announced identity
  - send files/text to a LocalSend-v2 peer and receive from one
- Folder send: recursive, relative paths preserved (re-sanitized on the
  receiver), empty directories recreated, symlinks skipped, per-file
  progress + per-file resume
- Pairing SAS: both sides derive the same 6-digit code from the pairing
  transcript for visual comparison (in addition to the one-time code proof)
- Direct-IP injection (`add-peer --ip`) as the discovery escape hatch, with
  an Android-emulator host-bridge (10.0.2.2) hint in diagnostics
- WebDrop browser portal: explicitly enabled, 128-bit per-session token in
  the URL/QR code, session expiry, upload/download/text for devices with
  only a browser (iPhone/Mac/guest) — off by default
- CLI harness (internal name): `continuum-share`

## Layout

```text
crates/continuum-send-core/   Shared Rust core (neutral crate name)
crates/continuum-send-cli/    continuum-share CLI/test harness
crates/continuum-share-ffi/   UniFFI bindings used by the Android app
crates/infinity-app/          ∞ single-file app (browser UI + USB sneakernet)
apps/desktop/                 Tauri desktop shell
apps/android/                 Android app (Kotlin/Compose + Rust core via UniFFI)
assets/                       Approved ∞ icon originals and generated sizes
docs/                         Phase plans and protocol notes
scripts/                      Build and gate scripts (phase0_gate.py is the exit gate)
localsend-audit.md            Defect/architecture audit this build follows
```

## Build and test

```bash
export PATH="$HOME/.cargo/bin:$PATH"
cargo test --workspace
cargo build --release --workspace
python3 scripts/phase0_gate.py
```

The gate starts two real CLI instances on loopback, discovers and pairs them
(asserting the 6-digit SAS code), probes by direct IP, transfers 1 GiB with
hash verification, kills a second 1 GiB sender mid-way and resumes it,
exercises LocalSend v2 send/text compatibility, sends a nested folder
(interrupted, then resumed, tree hash-verified), and runs a WebDrop session
(no/wrong token refused; upload, download and text hash-verified). Results
are written to `phase0-gate-results.json`.

## CLI examples

Receiver:

```bash
continuum-share serve \
  --data-dir .continuum-share-b \
  --alias "PC" \
  --port 53317 \
  --pair-code 123456 \
  --accept-localsend
```

Sender:

```bash
continuum-share discover --data-dir .continuum-share-a --alias "Phone"
continuum-share pair --data-dir .continuum-share-a --peer 192.168.1.20:53317 --code 123456
continuum-share send-file --data-dir .continuum-share-a --peer <device-id> --file photo.jpg --kind image
continuum-share send-text --data-dir .continuum-share-a --peer <device-id> --text "hello"
continuum-share devices --data-dir .continuum-share-a
continuum-share send-folder --data-dir .continuum-share-a --peer <device-id> --folder ./proj
continuum-share add-peer --data-dir .continuum-share-a --ip 192.168.1.20
continuum-share webdrop --data-dir .continuum-share-a --share report.pdf --ttl-secs 900
```

## Security model (Phase 0)

- Pairing is opened explicitly with a one-time code. The code itself is not
  sent; both sides prove knowledge of it and sign the pairing transcript.
- Paired transfers require the paired Ed25519 key and the pinned TLS
  certificate fingerprint. Chunk streams additionally require a short-lived
  per-transfer session token.
- LocalSend compatibility follows the LocalSend trust model: self-signed TLS
  identity, fingerprint pinning where a peer is known, optional PIN, and
  explicit `--accept-localsend` before this core accepts compatibility uploads.
- WebDrop is plain HTTP on the LAN (a self-signed TLS warning would block
  phone browsers), so it is off by default, explicitly enabled per session,
  guarded by a 128-bit token in the URL/QR, and expires automatically.
  Anyone holding the link during the session can use it — treat it like a
  pairing code.
- Identity private keys are stored in the app data directory; on Unix the
  identity file is mode `0600`. Platform keystore integration is Phase 1 work.

## Honest limits

Proven here only after the gate passes: loopback discovery/pairing/transfer/
resume and spec-faithful LocalSend v2 behavior against our own receiver.

Not proven in this environment: stock LocalSend binary interop, Windows
execution/firewall behavior, Android behavior, real Wi-Fi/hotspot discovery,
BLE, Wi-Fi Direct, cloud presence/relay, and iPhone behavior. Those belong to
later phases and real-device gates.

The audit and phase plan are in `localsend-audit.md`.
