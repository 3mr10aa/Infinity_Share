# Provenance and attribution

Public identity: **nameless** — the approved glass infinity-loop icon alone. `continuum-share` is an internal/technical name only. Approved icon originals are kept untouched in `assets/`; derived transparent sizes live in `assets/generated-v2/`.

## Adapted code

No third-party source code had been copied into this repository before the
`quickshare-p0` branch; that branch imports the Bada Quick Share modules
documented below. The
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

## Quick Share modules from Bada (branch `quickshare-p0`, 2026-12-14)

Four Gradle modules under `apps/android/` are copied unchanged from
[kyujin-cho/Bada](https://github.com/kyujin-cho/Bada) at commit
`8f92b7a2a85ee5747a114ed12bef3ac1cd57bdc3` (2026-12-07):

- `core-protocol` — Kotlin/JVM Quick Share protocol implementation
- `core-protocol-test` — shared fixtures and known-answer test vectors
- `discovery-android` — NsdManager, BLE and Wi-Fi Direct discovery
- `service-android` — foreground receiver service, notifications, MediaStore writes

Bada is licensed GPL-3.0-or-later; every imported file keeps its original
SPDX header and copyright line. The protobuf definitions under
`apps/android/core-protocol/src/main/proto/` are Google LLC's, licensed
Apache-2.0, and keep their Apache headers; they are distributed here as part
of a GPL-3.0-or-later work. `apps/android/quickshare-p0/` is new code
written for this project, also GPL-3.0-or-later.

## License of this repository

From the `quickshare-p0` branch onward the repository is licensed
GPL-3.0-or-later; see `LICENSE`. Builds published before that branch remain
under the terms they were published with.

## Trademarks

Quick Share and Nearby Share are trademarks of Google LLC; Samsung is a
trademark of Samsung Electronics Co., Ltd. This project is not affiliated
with, endorsed by, or sponsored by Google or Samsung.
