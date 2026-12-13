# LocalSend Audit — Basis for a New Cross-Device Send App

Date: 2026-12-12. Method: read-only audit of a shallow clone of
[localsend/localsend](https://github.com/localsend/localsend) at commit `6220ad6`
(app version 1.19.1, 2026-12-11), its README/CHANGELOG/code, the
[protocol repo](https://github.com/localsend/protocol), and GitHub issues.
No code was built or modified. Numbers from issues/docs are cited; anything
else is marked *(estimate)* or *(unknown)*.

User requirements being audited against: send app between any two devices
(Windows, Linux, Android, iPhone eventually), local server + cloud server,
Wi-Fi / Bluetooth / Wi-Fi Direct, every known client visible online or
offline with refresh, UI slots (images, files, clipboard paste, text),
fastest possible transfer, two versions (Rust PC app with a normal simple
Windows feel + mobile), shared Rust core preferred.

User complaints to verify: LocalSend is weak, slow, often fails to connect
over Wi-Fi/hotspot, and when devices are offline nothing sends and devices
do not even appear.

---

## 1. LocalSend architecture today

### 1.1 Languages and frameworks per platform

- **One Flutter (Dart) app** for Android, iOS, Windows, macOS, Linux, Fire OS
  (`app/` in the repo; `app/pubspec.yaml` requires Flutter ^3.41 / Dart ^3.11).
  Minimum versions per README: Android 7.0, iOS 13, macOS 11, Windows 10.
- **A Rust core** (`packages/core`, crate name `localsend`, version 0.1.0 —
  internal, not a published stable library) containing: multicast discovery,
  staged discovery with subnet fallback scan, HTTP client/server for protocol
  v2 and a newer v3, crypto (self-signed cert generation, fingerprinting),
  and WebRTC data-channel transfer with WebSocket signaling. Feature flags:
  `crypto`, `discovery`, `http`, `multicast`, `webrtc`, `full`
  (`packages/core/Cargo.toml`, `packages/core/src/lib.rs`).
- **Bridge**: `packages/localsend_isolates` connects Dart isolates to the Rust
  core; the Flutter UI orchestrates state (providers under `app/lib/provider/`).
- **CLI**: `cli/` — a Rust terminal client speaking protocol v2
  (`localsend-cli send …`), Linux/macOS.
- **Signaling server**: `server/` — a Rust WebSocket signaling server for the
  WebRTC path. The app defaults to `wss://public.localsend.org/v1/ws` and
  `stun:stun.localsend.org:3478`
  (`app/lib/provider/network/webrtc/signaling_provider.dart`). Clients are
  grouped into "rooms" by public IP address (`server/README.md`) — i.e. the
  cloud piece finds devices behind the same NAT/public IP; it is not an
  account system, not presence for known devices, and not a file relay.
  No TURN server is configured by default (STUN only), so WebRTC will fail
  across symmetric NAT / different networks in many cases *(inference from
  config; exact failure rate unknown)*.

So the "Flutter app with a Dart networking stack" picture is outdated:
since v1.16.0 ("improve transfer speed … by using Rust as HTTP client and
multithreading", CHANGELOG) and through 1.18/1.19, networking has moved into
Rust. The UI and platform glue are still Flutter/Dart plus small native bits
(e.g. Kotlin `MainActivity.kt`, `FastDocumentFile.kt` on Android).

### 1.2 Protocol

Documented at [localsend/protocol](https://github.com/localsend/protocol)
(v2.2; the core also implements a v3 HTTP variant).

- **Discovery**: UDP multicast announcement to group `224.0.0.167`, port
  `53317` (chosen inside `224.0.0.0/24` because some Android devices reject
  other groups — `packages/core/src/multicast/mod.rs`), plus a parallel IPv6
  group `ff12::fd3a:e420`. Announcements are JSON: alias, version, device
  model/type, fingerprint, port, protocol (http/https). Receivers answer by
  HTTP `POST /api/localsend/v2/register` to the announcer.
- **Fallback discovery**: staged scan — multicast + direct probes of favorite
  devices immediately; if nothing is confirmed within 1 second, an HTTP
  subnet scan probes addresses on local interfaces (max 3 interfaces,
  `app/lib/provider/network/scan_facade.dart`,
  `packages/core/src/discovery/mod.rs`). Manual IP entry and hashtag codes
  also exist; favorites are probed directly at their saved address.
- **Transfer**: REST over HTTPS on TCP `53317`. Sender posts metadata to
  `/api/localsend/v2/prepare-upload` (names, sizes, MIME, optional SHA-256,
  preview; optional PIN), receiver accepts some/all/none, returns a
  `sessionId` and one token per file; sender POSTs each file's raw bytes to
  `/api/localsend/v2/upload?sessionId=…&fileId=…&token=…`. Uploads of
  different files may run in parallel; a single file is one HTTP request
  body on one TCP connection. Hash mismatch returns 422. Checksums became
  opt-in in 1.19.0 (they cost CPU/IO on both ends).
- **Encryption**: every device generates its own self-signed TLS certificate;
  the device fingerprint is the SHA-256 of that certificate, used for
  self-recognition, favorites, and (since 1.19.1) verification when sending
  to a favorite. Encryption can be disabled in settings — the README's own
  speed advice is "use 5 GHz; disable encryption on both devices".
- **Share via link**: sender serves a web page; receiver downloads in a
  browser over **plain HTTP** (browsers reject self-signed certs) — a
  deliberate security downgrade for guest devices.
- **WebRTC path**: signaling via the cloud server above + STUN; data channel
  transfer in chunks (`packages/core/src/webrtc/`). This is the closest thing
  LocalSend has to a "cloud server", and it still assumes both devices share
  a public IP room.

### 1.3 License

**Apache-2.0** (`LICENSE` in repo root). Forking, modifying, and commercial
use are permitted with attribution/NOTICE preservation. The LocalSend name
and branding are not licensed by Apache-2.0 — a fork must rebrand.

---

## 2. Defect analysis

### 2.1 "Slow"

Verified as a long-running, real complaint, with several stacked causes:

1. **Wi-Fi band/link is usually the ceiling.** 2.4 GHz Wi-Fi realistically
   delivers roughly 8–12 MB/s; 5 GHz roughly 40–80 MB/s in typical home
   conditions *(estimates, environment-dependent)*. The README's first
   speed fix is literally "Use 5 GHz".
2. **One TCP stream per file.** Protocol v2 uploads each file as a single
   HTTP request. Parallelism exists *across* files, not *within* a file
   (no Range/chunked parallel streams in the v2 API; the client API docs say
   "can be called in parallel for multiple files",
   `packages/core/src/http/client/v2.rs`). A single large file therefore
   cannot fill a fast link when per-connection throughput is limited by
   latency, Wi-Fi retransmissions, or receiver write speed. Issue
   [#384 "Accelerate large file transfer speed"](https://github.com/localsend/localsend/issues/384)
   (2023, 41 comments) reports ~20 MB/s on 5 GHz Wi-Fi where FTP reached
   ~50–100 MB/s on the same hardware.
3. **Android receive path.** README troubleshooting lists "Speed too slow →
   Android: known issue" pointing at
   [flutter-cavalry/saf_stream#4](https://github.com/flutter-cavalry/saf_stream/issues/4):
   writing received files through Android's Storage Access Framework /
   MediaStore (gallery) is slow. This is a platform-API bottleneck in the
   save path, not the network.
4. **TLS + HTTP overhead and checksum hashing** on weak CPUs; the project
   itself suggests disabling encryption for speed, and made checksums opt-in
   in 1.19.0. The move of the HTTP client to Rust (1.16.0) and "improve file
   transfer throughput" (1.18.2) show the Dart stack was a real bottleneck
   historically; how much remains on current versions is *(unknown — needs
   benchmarking on the user's devices)*.
5. **Pathological cases exist**: issue
   [#2582](https://github.com/localsend/localsend/issues/2582) (open, 2025)
   reports transfers freezing after 2–3 s or dropping to 500–700 KB/s
   PC→Android. Root cause not established in the issue.

### 2.2 "Weak / fails to connect over Wi-Fi and hotspot"

This is the project's single biggest support burden. Issue
[#527 "Cannot discover other devices"](https://github.com/localsend/localsend/issues/527)
is a pinned catch-all because, in the maintainer's words, "there are just too
many issues opened by users" about discovery. Root causes, in order:

1. **Discovery depends on multicast reaching the peer.** AP isolation
   (guest/hotel/office Wi-Fi) forbids device-to-device traffic entirely;
   many routers filter or rate-limit multicast; some Android devices only
   accept multicast in `224.0.0.0/24` (hence the group choice). When
   multicast is silent, LocalSend falls back to subnet probing — but that
   only helps if unicast between devices is allowed.
2. **Hotspot specifics**: issue #527's own guidance says "if you share via
   hotspot, restart LocalSend" — interface changes after app start are a
   known weak spot (the app binds multicast sockets per interface; a hotspot
   created afterwards may not be picked up until restart; 1.18.2 added
   auto-restart of the HTTP/multicast server when it dies or the app
   resumes, which mitigates but does not eliminate this). Android hotspots
   also vary: some isolate clients, some block multicast, band/channel
   choice affects speed. There is **no Wi-Fi Direct mode** to bypass all
   this — requested in
   [#2591](https://github.com/localsend/localsend/issues/2591) (closed
   without implementation) — and **no Bluetooth discovery** —
   [#850](https://github.com/localsend/localsend/issues/850) (open since
   2023). AirDrop/Quick Share feel "stronger" precisely because BLE
   discovery + direct Wi-Fi link creation do not depend on the router.
3. **Windows network profile/firewall**: on a "Public" network profile
   Windows blocks the incoming TCP/UDP 53317 listener; the README
   troubleshooting table leads with AP isolation, then Windows private
   profile, macOS/iOS Local Network permission, and VPNs blocking LAN.
   1.19.0 added per-device inbound/outbound reachability badges to help
   diagnose this — an admission that silent invisibility was undebuggable
   for normal users.
4. **Multiple interfaces** (VPN, virtual adapters, Ethernet+Wi-Fi): scan is
   capped at 3 interfaces; wrong-interface announcements/probes are a
   recurring class of "device not visible" reports *(frequency unknown)*.

### 2.3 "Offline devices don't appear, nothing sends"

True by design, and it is the deepest mismatch with the user's requirement:

- LocalSend has **no presence model**. The device list is "who answered
  discovery just now". Favorites exist (saved name/IP/fingerprint, probed
  directly during scan, quick-save trust), and history exists, but there is
  no persistent known-devices list with online/offline/last-seen state
  shown regardless of reachability.
- If the peer app is closed, backgrounded-and-killed (common on Android
  OEM battery managers; iOS suspends background apps), on another network,
  or simply not on the same LAN, it is invisible and unsendable. There is
  no store-and-forward, no wake-up, no queue-for-later.
- The cloud signaling server does not fix this: rooms are keyed by public
  IP, membership is ephemeral, and there is no identity/account pairing
  between *your* devices across networks, and no TURN relay by default.

### 2.4 Other significant limitations

- **No resume.** Interrupted transfer restarts the file from byte zero.
  Requested in [#1191](https://github.com/localsend/localsend/issues/1191)
  (open since 2024). Protocol v2 has no offset/range upload semantics.
- **No per-file parallel streams** (see 2.1.2) — large single files are the
  worst case, exactly the user's "weak" impression.
- **Clipboard is manual text sending, not sync.** You can send text/links
  and paste files/images from clipboard on desktop; there is no shared
  clipboard that updates both devices, and Android 10+ blocks background
  clipboard reads anyway. The user's Ctrl+V/Ctrl+C slot idea goes beyond
  what LocalSend does.
- **No NAT/remote transfer** as a product feature: LAN-only by design;
  WebRTC+STUN covers same-public-IP cases; no TURN relay, no accounts.
- **App must be open** on the receiver (foreground on iOS; effectively
  foreground/recent on many Android OEMs). No background receive service.
- **Share-via-link is plain HTTP** (see 1.2).
- **No auto-update** for direct downloads (README recommends stores/package
  managers) — version skew between devices is a real support issue, partly
  mitigated by protocol compatibility work in 1.18.2.

What LocalSend is genuinely good at, for balance: zero-account LAN transfer,
documented open protocol with third-party clients, self-signed-cert identity
with fingerprint pinning, favorites + PIN + quick-save trust model, history,
text messages, and a maintained Rust core that already solved several of the
historical Dart-era performance problems.

---

## 3. What "fixing all its defects" realistically means

### Option A — Fork and patch the Flutter app

- Pros: instant iOS/Android/Windows/macOS/Linux coverage; mature UI,
  translations, store presence patterns; Apache-2.0 allows it (rebrand +
  attribution). Discovery/transfer fixes land in the existing Rust core.
- Cons: the product the user asked for is *not* this app. A "normal simple
  Windows program" in Rust, slot-based UI (images/files/clipboard/text),
  persistent presence with offline devices, cloud presence/relay, BLE
  discovery, Wi-Fi Direct, resume, parallel streams — each is either a
  protocol extension (breaking stock interop anyway) or a platform-native
  feature Flutter makes awkward (BLE advertising, Wi-Fi Direct group
  management, Android foreground service, Windows tray/firewall UX).
  Forking means inheriting a large Flutter codebase to then fight it.
- License: fine under Apache-2.0 with NOTICE/attribution; no trademark use.

### Option B — Rewrite: shared Rust core + per-platform UI (recommended)

- One Rust core crate (discovery, presence, transfer engine, crypto,
  storage) used by: Windows app (Rust UI, e.g. egui or native-feel Win32
  shell — "normal Windows program"), Linux app (same codebase), Android app
  (Kotlin/Compose UI + Rust core via JNI/UniFFI, foreground service), iOS
  later (Swift UI + Rust core via UniFFI, reduced feature set — see §5).
- **Interop**: speak LocalSend protocol v2 as a *compatibility mode* so our
  app can still send to/receive from stock LocalSend devices on the LAN
  (discovery + prepare-upload + upload are documented and simple). Between
  two of *our* devices, negotiate our extended protocol (resume, parallel
  streams, presence, clipboard slots). This is the best of both: no
  isolation, no inherited UI constraints.
- Reuse vs rewrite of code: Apache-2.0 permits adapting `packages/core`
  code with attribution, but it is an internal 0.1.0 crate shaped around
  LocalSend's protocol; treat it as reference/parts bin, not as our core's
  foundation. Protocol *knowledge* (multicast group choice, fingerprint
  identity, staged scan) is the valuable inheritance.
- License: our own code, our own name; attribution only where code is
  actually copied.

**Verdict: Option B.** The defects the user feels most (invisibility,
offline absence, hotspot fragility, single-stream speed, no resume) are
architectural/protocol-level, not bug-level. Patching the fork fixes the
least important layer and keeps the wrong UI/platform shape. A Rust-core
rewrite with LocalSend-v2 compatibility mode fixes the architecture while
keeping interoperability.

---

## 4. Proposed architecture for our version

### 4.1 Identity and presence (fixes "offline devices don't appear")

- Each device generates a long-term identity keypair on first run; device ID
  = hash of public key (same spirit as LocalSend's cert fingerprint).
  Pairing between the user's own devices via QR code / short code once;
  paired devices are **known devices**, stored persistently.
- Device list always shows known devices with state: **online-nearby**
  (LAN/BLE reachable now), **online-remote** (cloud presence heartbeat),
  **offline — last seen <time>**, plus a Refresh button that re-runs all
  discovery stages. Sending to an offline known device queues the item
  (store-and-forward via cloud relay when it returns, or direct when it
  reappears nearby) — the user never faces an empty list.
- Unpaired nearby devices still appear in a separate "nearby" section
  (LocalSend-style, accept/PIN flow) so ad-hoc sending keeps working.

### 4.2 Discovery (fixes hotspot/router fragility)

Layered, cheapest first, all feeding the same presence store:

1. **LAN multicast** announcement (same `224.0.0.167:53317`-style approach;
   our own group/port, plus LocalSend group listening for compat mode).
2. **mDNS/DNS-SD** service advertisement as a second LAN channel (some
   networks pass mDNS but filter other multicast, and vice versa).
3. **Subnet probe fallback** (staged, like LocalSend's, but triggered
   faster and covering known-device last-known IPs first).
4. **Bluetooth LE advertising/scanning** for physical-presence discovery
   with no shared network at all (AirDrop/Quick Share model): tiny payload
   (rotating ephemeral ID + capability flags), used to *find* and *wake*,
   never to carry files. Android + Windows + Linux; iOS foreground-only
   (see §5).
5. **Wi-Fi Direct (Android↔Android, Android↔PC where supported)** to create
   a direct high-speed link when there is no usable router/hotspot —
   the direct answer to hotspot failures. On Android this is
   `WifiP2pManager`; Google's Nearby Connections API is an alternative
   abstraction (BLE+Bluetooth+Wi-Fi) but ties us to Play services and its
   own behavior changes, so prefer raw APIs in the platform layer
   ([Android connectivity docs](https://developer.android.com/develop/connectivity/wifi),
   [Nearby Connections overview](https://developers.google.com/nearby/connections/overview)).
6. **Cloud presence** (see 4.4) for known devices on other networks.
7. **Interface-change watcher**: rebind/re-announce automatically when
   Wi-Fi/hotspot/VPN state changes (kills the "restart the app after
   hotspot" class of failure), plus in-UI diagnostics ("device seen via
   Bluetooth but LAN blocked — likely AP isolation") instead of silent
   emptiness.

### 4.3 Transfer engine (fixes slow + no resume)

- **Chunked, resumable, parallel**: file split into chunks (e.g. 4–8 MiB
  *(tunable)*), manifest with per-chunk hashes, receiver reports a
  have-bitmap, sender uploads missing chunks over **multiple parallel
  streams** (e.g. 4–8 connections *(tunable)*), resume after interruption,
  app restart, or network switch by re-exchanging the bitmap. This is the
  single biggest speed/robustness upgrade over protocol v2.
- **Transport**: TLS 1.3 with pinned device identity keys (no CA, no
  plaintext mode for paired devices); HTTP/2 or a small custom framing over
  TCP — decide in phase 1 by benchmark; QUIC is a candidate for stream
  multiplexing + connection migration (Wi-Fi→hotspot switch mid-transfer)
  but adds implementation risk on Android/iOS *(evaluate, don't promise)*.
- **Fast save path on Android**: write to app-owned storage / MediaStore
  with buffered large writes, avoid the SAF per-chunk overhead that makes
  LocalSend slow on Android; gallery insertion as a final step, not the
  write path.
- **Adaptive**: measure link throughput, cap parallelism on weak links,
  checksum verification per chunk (cheap, incremental) instead of whole-file
  re-hash; optional compression only for compressible types, off by default
  for media.
- **Path selection**: prefer LAN direct → Wi-Fi Direct → cloud relay
  (TURN-like) → store-and-forward queue. Show the user which path is in use
  in plain language.

### 4.4 Local server + cloud server roles

- **Local server** = the app itself on each device (discovery responder +
  transfer server), exactly like LocalSend. No separate install.
- **Cloud server** (small Rust service we operate or self-host):
  presence heartbeat for paired devices, signaling for NAT traversal
  (STUN + TURN relay for when direct fails), store-and-forward queue for
  offline known devices (encrypted blobs, size/TTL capped), and update
  checks. Files are end-to-end encrypted to the recipient device key; the
  server never sees plaintext. Account = device pairing, not email/password,
  for the simple-user requirement; optional account later for multi-device
  sync of the known-devices list.

### 4.5 UI slots

Home screen = device list (known + nearby, with state) and four big slots:
**Images** (gallery picker / drag-drop / paste image), **Files** (picker /
drag-drop / folder), **Clipboard** (paste with Ctrl+V, copy received items
with Ctrl+C; one-tap "send my clipboard", received clipboard offered as
"copy" — not silent sync, respecting Android 10+ background-clipboard
rules), **Text** (type/paste, links). Plus: Refresh button, transfer queue
with per-item state (waiting / sending / paused / done / failed-retry),
history. PC version: normal window + tray icon, drag-and-drop, right-click
"Send to…" shell integration later. Mobile: share-sheet target, foreground
service during transfers with progress notification.

### 4.6 Platform plan

- **Phase 1 platforms: Windows + Android** (the user's pair), Linux from the
  same PC codebase almost free.
- Rust core shared everywhere; UI per platform (Rust egui/native-feel on PC,
  Kotlin/Compose on Android). BLE/Wi-Fi Direct/hotspot control live in thin
  platform layers behind core traits.
- **iPhone later**, reduced: LAN + cloud paths, foreground discovery,
  share extension; no Wi-Fi Direct, limited BLE background (see §5).

---

## 5. Honest limits

- **iOS**: no public Wi-Fi Direct API; Apple's peer-to-peer Wi-Fi /
  MultipeerConnectivity is Apple-only and cannot talk to Android/Windows;
  BLE background advertising is stripped to a service UUID and background
  scanning is rate-limited; no foreground-service equivalent, so background
  receive/presence is fundamentally limited; Local Network permission can
  silently break discovery; distribution needs Apple Developer account +
  App Store review. An iPhone version can do LAN + cloud sending/receiving
  while the app is open — it cannot match Android/PC behavior.
  ([iOS P2P limits overview](https://www.offlineprotocol.com/learning/resilience/ble-vs-wi-fi-direct-vs-wi-fi-aware),
  [Thali iOS P2P analysis](https://thaliproject.org/iOSp2p/))
- **Truly-offline discovery is impossible.** A powered-off / radio-off /
  app-killed device emits nothing to discover. The honest equivalent of the
  user's requirement is: known devices always *listed* with last-seen
  state, sends queue and deliver when the device returns, and BLE finds
  devices that are on but network-less. Anyone promising more is lying.
- **Bluetooth bandwidth**: BLE is ~1–3 Mbps class, Bluetooth Classic
  ~2–3 Mbps practical *(estimates)* — minutes per photo, hours per video.
  Bluetooth is for discovery/wake-up/handshake only; files always move over
  Wi-Fi (LAN, Direct, or relay). Quick Share/AirDrop work exactly this way.
- **Hotspot/AP-isolation networks** can still block LAN unicast; Wi-Fi
  Direct and cloud relay are the bypasses, and both need the peer's
  cooperation (accept prompt, permissions). Some Android OEMs restrict
  Wi-Fi Direct group creation or kill background services aggressively —
  per-device quirks will exist *(unknown until tested on user's devices)*.
- **Cloud relay costs bandwidth** and is the slowest path; it is a
  correctness fallback, not the fast path. Operating it has a real (if
  small) hosting cost; self-host option should exist.
- **Speed ceilings are physics**: 2.4 GHz Wi-Fi, weak signal, and slow
  phone storage cap throughput regardless of protocol. Parallel streams and
  resume fix *our* overhead, not the radio.

---

## 6. Phased build plan with exit gates

**Phase 0 — Protocol + core skeleton (no UI).**
Rust core: identity keys, pairing, presence store, LAN discovery
(multicast + subnet probe), chunked resumable parallel transfer over TLS,
LocalSend-v2 compatibility send/receive. CLI harness for testing.
*Exit gate:* two core instances on one LAN discover each other, pair, and
transfer a ≥1 GB file; kill the transfer mid-way, restart, resume completes
with hash-verified result; stock LocalSend app can receive from and send to
our core (compat mode proven).

**Phase 1 — PC (Windows) + Android apps, LAN only.**
Slot UI (images/files/clipboard/text), known+nearby device list with state
and Refresh, transfer queue, history, Android foreground service, Windows
tray + firewall-rule installer prompt, interface-change watcher, in-UI
diagnostics for AP isolation/firewall.
*Exit gate:* user sends photo, file, clipboard, and text both directions
Windows↔Android on home Wi-Fi and on phone hotspot, including after
toggling hotspot on while apps are already open (no restart); a large file
(≥1 GB) completes faster than stock LocalSend on the same devices/network
(measured, both numbers recorded) and survives a mid-transfer Wi-Fi drop
via resume.

**Phase 2 — BLE discovery + Wi-Fi Direct (Android) + presence polish.**
BLE advertise/scan for network-less discovery and wake-up; Wi-Fi Direct
link creation Android↔Android and Android↔PC where supported; last-seen
states, queued sends to offline known devices delivered on reappearance.
*Exit gate:* two Android devices with Wi-Fi off (airplane mode + BLE/Wi-Fi
Direct on) discover each other and transfer a photo with no router/hotspot;
offline known device shows "last seen", queued file delivers automatically
when it returns.

**Phase 3 — Cloud presence/signaling/relay.**
Small Rust cloud service: presence heartbeat, NAT traversal signaling,
TURN-style relay, encrypted store-and-forward. Path selection
LAN → Direct → relay → queue.
*Exit gate:* Windows at home sends to Android on mobile data (different
networks) end-to-end encrypted; send to a powered-off known device queues
and delivers after it powers on; relay path clearly labeled in UI.

**Phase 4 — Linux polish + iPhone (reduced) + hardening.**
Linux packaging; iOS app (LAN + cloud, foreground, share extension);
auto-update; signed installers; battery/background behavior audit on
several Android OEMs.
*Exit gate:* iPhone↔Windows LAN send/receive works with app open; update
from previous version preserves pairing/history; documented per-platform
capability matrix matches observed behavior.

Unknowns to resolve in Phase 0/1, not by assumption: user's exact devices
and Android OEM background behavior, home router/hotspot characteristics,
real throughput numbers on his hardware vs stock LocalSend, and whether
QUIC earns its complexity over TCP+parallel streams.

---

## Sources

- LocalSend repo (code, README, CHANGELOG, LICENSE): https://github.com/localsend/localsend
- LocalSend protocol: https://github.com/localsend/protocol
- Issue #527 cannot discover / hotspot restart: https://github.com/localsend/localsend/issues/527
- Issue #384 large-file speed: https://github.com/localsend/localsend/issues/384
- Issue #850 Bluetooth discovery: https://github.com/localsend/localsend/issues/850
- Issue #2591 Wi-Fi Direct request: https://github.com/localsend/localsend/issues/2591
- Issue #1191 resume request: https://github.com/localsend/localsend/issues/1191
- Issue #2582 transfer freezes / <1 MBps: https://github.com/localsend/localsend/issues/2582
- Android SAF slow-save known issue: https://github.com/flutter-cavalry/saf_stream/issues/4
- Android connectivity / Wi-Fi P2P: https://developer.android.com/develop/connectivity/wifi
- Nearby Connections overview: https://developers.google.com/nearby/connections/overview
- iOS P2P limits: https://www.offlineprotocol.com/learning/resilience/ble-vs-wi-fi-direct-vs-wi-fi-aware
- Thali iOS P2P analysis: https://thaliproject.org/iOSp2p/
