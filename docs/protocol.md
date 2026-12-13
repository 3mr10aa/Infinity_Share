# CONTINUUM Share protocol notes (Phase 0)

## Transports

One TCP/TLS listener serves both protocols, selected by ALPN:

- `continuum-share/1` — our paired-device protocol
- `http/1.1` or no ALPN — LocalSend v2 HTTP compatibility and the reciprocal
  TCP discovery probe

Default TCP port: 53317 (same default as LocalSend). Discovery uses UDP
multicast group `224.0.0.168:53318` for our signed announcements,
`224.0.0.167:53317` for LocalSend announcements, and mDNS on
`224.0.0.251:5353`.

## Discovery stages

Refresh runs, in order:

1. Signed multicast announcement + LocalSend announcement + mDNS query.
2. Brief wait for multicast/mDNS answers.
3. UDP subnet probe (bounded target count).
4. TCP subnet probe to the configured discovery ports and known endpoints.
   The probe body is our `DeviceInfo`; the response is the peer `DeviceInfo`,
   so discovery is reciprocal even when only one side can probe the other.
5. Diagnostics report counts and errors for every stage.

Announcements are Ed25519-signed. A paired device whose announced key or TLS
fingerprint differs from the paired record is ignored and reported in
diagnostics.

## Pairing

Pairing is opened by the receiver with a one-time code. Neither side sends the
code. Both sides exchange nonces and device identities, prove knowledge of the
code with domain-separated SHA-256 proofs, and sign the transcript with their
Ed25519 identity keys. The code is consumed only after successful verification.
The resulting known-device record pins the peer public key and TLS fingerprint.

## Transfer

1. Sender authenticates with a server nonce signed by its paired Ed25519 key;
   the TLS client-certificate fingerprint must match the paired record.
2. Sender offers a payload descriptor (slot kind, name, MIME type, size,
   whole-payload SHA-256, metadata), chunk size, and per-chunk SHA-256 list.
3. Receiver creates or resumes a session and returns its have-bitmap plus a
   short-lived session token.
4. Sender uploads missing chunks over parallel TLS streams. Each chunk is
   hash-verified, written at its offset, synced, and recorded in the persisted
   manifest before acknowledgement.
5. When the bitmap is complete, the receiver verifies the whole-payload hash
   and atomically moves the partial file into the inbox.

Transfer IDs are deterministic for sender + payload kind + size + content
hash + payload name + metadata, so retrying the same send resumes instead
of restarting, while identical files at different folder paths stay distinct.

Folder payloads use kind `folder` with metadata
`{"folder": <root name>, "relativePath": <relative path>, "directory": bool}`.
The receiver re-sanitizes every path component (absolute paths, drive
prefixes and `..` are rejected) and rebuilds the tree under
`inbox/<folder>/`; empty directories travel as zero-byte directory entries.

Pairing also derives a 6-digit SAS code from the transcript and both public
keys (`sas_code`); both UIs show it for visual comparison. It complements,
never replaces, the one-time code proof and transcript signatures.

Direct-IP injection (`add-peer --ip`) runs the same reciprocal discovery
probe against one explicit endpoint — the escape hatch when multicast/mDNS
are filtered (hotspot AP isolation). Diagnostics mention it, plus the
Android emulator host bridge `10.0.2.2`, whenever discovery comes up empty.

## WebDrop portal

Explicitly enabled plain-HTTP portal for browser-only devices. Every route
requires the 128-bit per-session token (`?token=…`, embedded in the QR
code); sessions expire (default 15 minutes) and uploads are path-sanitized
into the inbox with SHA-256 reported per file. Routes: `GET /` (portal),
`GET /api/files`, `GET /download/<index>`, `POST /upload?name=…` (raw body),
`POST /text`. Plain HTTP is a deliberate trade-off (self-signed TLS blocks
phone browsers); token + expiry + explicit enable are the guardrails.

## LocalSend v2 compatibility

Implemented endpoints:

- `POST /api/localsend/v2/register`
- `GET /api/localsend/v2/info`
- `POST /api/localsend/v2/prepare-upload`
- `POST /api/localsend/v2/upload`
- `POST /api/localsend/v2/cancel`

The client presents its device certificate (mTLS) so the certificate
fingerprint matches the announced LocalSend fingerprint. Download API is not
advertised (`download: false`) in Phase 0.
