# Phase 2 design note — BLE hotspot-credential exchange + Wi-Fi Direct

Status: **design only**. No radio code in this round. Informed by the
supplied reference implementation's transport-waterfall / radio-bridge idea
(learned from, not copied) and by the LocalSend audit: the real-world
failure is "two devices, no common network, discovery finds nothing."
Phase 2's job is to *create* the common network, then hand off to the
already-proven LAN core (discovery → pairing/SAS → chunked TLS transfer).

## Goal flow (user view)

1. Both apps open; user taps "قريب مني" (nearby) on the sender.
2. Devices find each other over Bluetooth LE — no network needed.
3. One side becomes the hotspot host (usually the phone), the other joins
   automatically after an explicit user confirmation showing the SAS code.
4. The existing LAN stack takes over: direct-IP probe to the host gateway,
   pairing (or known-device presence), transfer at Wi-Fi speed.
5. Hotspot is torn down / left as the user chooses; known-device record and
   last-seen remain.

BLE carries **only** discovery + credential exchange (tens of bytes).
It never carries file data.

## Credential exchange protocol (sketch)

- Advertiser (host candidate) broadcasts a BLE advertisement with:
  service UUID (ours), protocol version, a rotating ephemeral id, and a
  capability byte (can-host-hotspot, paired-known, platform).
  No alias, no SSID, no secrets in the advertisement.
- Scanner connects (GATT) and both sides run an ephemeral X25519 exchange;
  the shared secret keys an AEAD channel for the credential message.
  This is a *new* ephemeral exchange — it does not reuse identity keys and
  must use unique nonces per direction/message (the reference
  implementation's nonce=index reuse is explicitly rejected).
- Host sends, encrypted: SSID, passphrase (generated per session,
  ≥16 chars, never the user's personal hotspot password), host LAN IP,
  TCP port, and its Ed25519 public key + TLS fingerprint so the joiner can
  pin the exact peer it is about to meet on the LAN.
- Joiner shows: host alias + 6-digit SAS derived from the BLE transcript
  (same `sas_code` construction as pairing). User confirms → join network
  → direct-IP probe → normal pairing/presence flow. If already paired,
  the pinned key/fingerprint must match or the flow aborts with a
  diagnostics explanation.
- Credentials expire with the session; the generated hotspot passphrase is
  single-session and rotated every time.

## Platform implementation needs

### Android (Kotlin, over the UniFFI core)

- BLE: `BluetoothLeAdvertiser` + `BluetoothLeScanner`, GATT server/client;
  permissions `BLUETOOTH_SCAN/CONNECT/ADVERTISE` (API 31+), location
  permission only where the OS still requires it for scanning.
- Hotspot host: `WifiManager.startLocalOnlyHotspot` (no internet, no
  tethering-plan involvement; SSID/passphrase are system-generated and read
  back from the reservation callback — exactly what we then share via BLE).
- Joiner: `WifiNetworkSpecifier` + `ConnectivityManager.requestNetwork`
  (user confirmation dialog is OS-mandated; bind the process/socket to the
  new network so LAN traffic actually routes over it).
- Wi-Fi Direct alternative: `WifiP2pManager` group-owner flow where
  LocalOnlyHotspot is unavailable; note P2P group credentials are also
  system-generated and shareable the same way.
- Foreground service (`connectedDevice`/`dataSync`) for the duration;
  battery/thermal budget on floor hardware must be measured.

### Windows (Rust shell / WinRT)

- BLE: WinRT `Windows.Devices.Bluetooth.Advertisement` (publisher + watcher)
  and GATT via `Windows.Devices.Bluetooth.GenericAttributeProfile`;
  requires the Bluetooth capability in the package manifest and a BLE radio
  (present on most laptops; absent on many desktops — diagnostics must say
  so plainly and fall back to QR/manual hotspot).
- Hotspot host: `Windows.Networking.NetworkOperators.NetworkOperatorTetheringManager`
  (mobile hotspot) — availability depends on adapter/driver and Windows
  edition; credential read/write via `TetheringAccessPointConfiguration`.
- Joiner: `Windows.Devices.WiFi.WiFiAdapter.ConnectAsync` with the received
  SSID/passphrase; user consent rules apply.
- Wi-Fi Direct: WinRT `Windows.Devices.WiFiDirect` publisher/listener as the
  fallback where tethering is unavailable.
- All WinRT calls live in the desktop shell (or a small Windows-only crate),
  never in the shared core; the core only receives "peer reachable at
  IP:port with pinned key X" and proceeds as today.

### iPhone

- No Wi-Fi Direct and no hotspot control for third-party apps; BLE is
  available but background-restricted. The honest iPhone path remains
  WebDrop (browser, token session) on a network the other side creates —
  Phase 2 BLE can at most wake/identify, not join. Do not promise more.

## Failure modes diagnostics must explain

- No BLE radio / Bluetooth off / permission denied (per platform).
- Hotspot creation refused (driver, edition, carrier policy, another
  hotspot already active).
- Join refused or joined-but-no-route (bind-to-network step failed).
- SAS mismatch → abort, never retry silently with new credentials.
- AP isolation on the created hotspot (should not happen on
  LocalOnlyHotspot; verify in the real-device gate).

## Phase 2 exit gate (real devices)

Phone (Android) + Windows laptop, both off the home Wi-Fi: BLE discovery,
credential exchange, auto-join, 1 GB transfer with hash, SAS shown and
matched on both screens, hotspot teardown, and the same flow repeated with
roles reversed where the hardware allows. Plus the Phase 1 gate items
(hotspot toggled while apps stay open) re-run on the created network.
