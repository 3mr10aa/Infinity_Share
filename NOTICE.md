# Provenance and attribution

Public identity: **nameless** — the approved glass infinity-loop icon alone. `continuum-share` is an internal/technical name only. Approved icon originals are kept untouched in `assets/`; derived transparent sizes live in `assets/generated-v2/`.

## Adapted code

No third-party source code has been copied into this repository. The
WebDrop, folder-send, SAS-pairing, direct-IP and BLE-hotspot ideas were
informed by a reference implementation the user supplied
(`ContinuumShare_Complete__1.zip`, reviewed 2026-12-12) and reimplemented
from scratch in this architecture; its code, crypto and UI were not adopted.
The `qrcode` crate (MIT/Apache-2.0) is used for QR rendering.

## Protocol knowledge

- LocalSend protocol v2 compatibility was implemented from the public
  LocalSend protocol specification and audit notes in `localsend-audit.md`.
  LocalSend is Apache-2.0 licensed; if code is adapted in a later phase, the
  adapted files and license notices must be recorded here before merging.
- mDNS/DNS-SD packet encoding/decoding in the core is an original minimal
  implementation for the `_continuum-share._tcp.local` service.

## Dependencies

Rust dependencies are declared in the workspace `Cargo.toml` files and retain
their own licenses (primarily MIT/Apache-2.0). `Cargo.lock` records exact
versions used for gate builds.

## Phase 1 research provenance (learned from, not copied)

- LocalSend (Apache-2.0) — LAN discovery / prepare-upload patterns; also the
  compatibility target. No code copied.
- NearDrop (Unlicense) — Quick Share behavior / presence UX reference.
- window-vibrancy + Tauri plugins (MIT/Apache-2.0) — acrylic/mica, tray,
  clipboard building blocks for the desktop shell.
- croc (MIT), iroh (MIT/Apache-2.0) — later-phase pairing/relay references.
- Syncthing (MPL-2.0), KDE Connect / GSConnect (GPL), Warpinator / PairDrop /
  SnapDrop (GPL-3.0) — **learn only**; no code copied from these.
- SimpleBLE (noncommercial/paid) — avoided.
- Dependencies (Tauri, UniFFI, Compose, JNA) retain their own licences;
  Cargo.lock / Gradle files record exact versions.

## ∞ single-binary app (crates/infinity-app)

Integrated 2026-12-12 from a version another model built on top of this
project's own core (supplied by Amr): browser-UI shell, USB sneakernet
export/import. UI restyled to Amr's design language and spec (slots,
presence, family section, nameless identity); clipboard slot wired to the
core's PayloadKind::Clipboard.
