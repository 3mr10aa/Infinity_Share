#!/usr/bin/env python3
"""CONTINUUM Share Phase 0 exit-gate harness.

Runs the real CLI binaries: two instances discover + pair, a 1 GiB transfer
with hash verification, a second 1 GiB transfer killed mid-way and resumed,
and LocalSend v2 compatibility send/text against our receiver.

This proves protocol/core behavior on loopback. It does not prove Windows,
Android, hotspot, BLE, or Wi-Fi Direct behavior.
"""

from __future__ import annotations

import hashlib
import json
import os
import shutil
import signal
import subprocess
import sys
import tempfile
import urllib.error
import urllib.request
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
BIN = ROOT / "target" / "release" / "continuum-share"
GIB = 1024 * 1024 * 1024


def run(cmd: list[str], timeout: int = 300) -> dict:
    started = time.time()
    proc = subprocess.run(cmd, text=True, capture_output=True, timeout=timeout)
    elapsed = time.time() - started
    if proc.returncode != 0:
        raise RuntimeError(
            f"command failed ({proc.returncode}): {' '.join(cmd)}\n"
            f"stdout:\n{proc.stdout}\nstderr:\n{proc.stderr}"
        )
    try:
        value = json.loads(proc.stdout)
    except json.JSONDecodeError as exc:
        raise RuntimeError(f"non-JSON output from {' '.join(cmd)}:\n{proc.stdout}") from exc
    if isinstance(value, dict):
        value["_wallSeconds"] = elapsed
    return value


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        while True:
            chunk = handle.read(8 * 1024 * 1024)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def make_file(path: Path, size: int) -> None:
    remaining = size
    with path.open("wb") as handle:
        while remaining:
            chunk = os.urandom(min(remaining, 8 * 1024 * 1024))
            handle.write(chunk)
            remaining -= len(chunk)


def main() -> int:
    if not BIN.exists():
        print(f"missing release binary: {BIN}", file=sys.stderr)
        print("build first: cargo build --release --workspace", file=sys.stderr)
        return 2

    gate_parent = ROOT / ".gate-work"
    gate_parent.mkdir(exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix="run-", dir=gate_parent))
    a_dir = work / "a"
    b_dir = work / "b"
    results: dict = {"workDir": str(work)}
    server = None
    try:
        server = subprocess.Popen(
            [
                str(BIN),
                "serve",
                "--data-dir",
                str(b_dir),
                "--alias",
                "Gate B",
                "--bind",
                "127.0.0.1",
                "--port",
                "53319",
                "--pair-code",
                "123456",
                "--accept-localsend",
            ],
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
        assert server.stdout is not None
        ready_line = server.stdout.readline()
        if not ready_line:
            stderr = server.stderr.read() if server.stderr else ""
            raise RuntimeError(f"server did not become ready: {stderr}")
        ready = json.loads(ready_line)
        b_id = ready["device"]["deviceId"]
        results["receiver"] = ready["device"]

        discovery = run(
            [
                str(BIN),
                "discover",
                "--data-dir",
                str(a_dir),
                "--alias",
                "Gate A",
                "--bind",
                "127.0.0.1",
                "--port",
                "53317",
                "--discovery-port",
                "53319",
                "--wait-ms",
                "3000",
            ],
            timeout=60,
        )
        observed_ids = [d["info"]["deviceId"] for d in discovery["observed"]]
        results["discovery"] = {
            "observedDeviceIds": observed_ids,
            "diagnostics": discovery["diagnostics"],
        }
        if b_id not in observed_ids:
            raise RuntimeError(f"discovery did not observe receiver {b_id}: {discovery}")

        pairing = run(
            [
                str(BIN),
                "pair",
                "--data-dir",
                str(a_dir),
                "--alias",
                "Gate A",
                "--bind",
                "127.0.0.1",
                "--port",
                "53317",
                "--peer",
                "127.0.0.1:53319",
                "--code",
                "123456",
            ],
            timeout=60,
        )
        results["pairing"] = pairing
        if len(str(pairing.get("sasCode", ""))) != 6:
            raise RuntimeError(f"pairing did not report a 6-digit SAS code: {pairing}")

        direct = run(
            [
                str(BIN), "add-peer",
                "--data-dir", str(a_dir), "--alias", "Gate A",
                "--bind", "127.0.0.1", "--port", "53317",
                "--ip", "127.0.0.1", "--peer-port", "53319",
            ],
            timeout=60,
        )
        if direct["observed"]["via"] != "direct-ip":
            raise RuntimeError(f"direct-IP probe failed: {direct}")
        results["directIp"] = direct["observed"]

        first = work / "gate-1gib.bin"
        make_file(first, GIB)
        first_hash = sha256_file(first)
        receipt = run(
            [
                str(BIN),
                "send-file",
                "--data-dir",
                str(a_dir),
                "--alias",
                "Gate A",
                "--bind",
                "127.0.0.1",
                "--port",
                "53317",
                "--peer",
                b_id,
                "--file",
                str(first),
                "--streams",
                "4",
            ],
            timeout=600,
        )
        received_first = b_dir / "inbox" / first.name
        received_hash = sha256_file(received_first)
        results["oneGibTransfer"] = {
            "receipt": receipt,
            "sourceSha256": first_hash,
            "receivedSha256": received_hash,
            "hashMatches": first_hash == received_hash,
            "loopbackMiBPerSec": receipt["throughputBytesPerSec"] / (1024 * 1024),
        }
        if first_hash != received_hash:
            raise RuntimeError("1 GiB transfer hash mismatch")

        second = work / "gate-resume-1gib.bin"
        make_file(second, GIB)
        second_hash = sha256_file(second)
        sender = subprocess.Popen(
            [
                str(BIN),
                "send-file",
                "--data-dir",
                str(a_dir),
                "--alias",
                "Gate A",
                "--bind",
                "127.0.0.1",
                "--port",
                "53317",
                "--peer",
                b_id,
                "--file",
                str(second),
                "--streams",
                "4",
                "--chunk-delay-ms",
                "30",
            ],
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
        partial = None
        deadline = time.time() + 60
        while time.time() < deadline:
            if sender.poll() is not None:
                break
            for manifest_path in (b_dir / "transfers").glob("*/manifest.json"):
                try:
                    manifest = json.loads(manifest_path.read_text())
                except (OSError, json.JSONDecodeError):
                    continue
                if (
                    manifest["payload"]["name"] == second.name
                    and 0 < len(manifest["haveChunks"]) < len(manifest["chunkHashes"])
                ):
                    partial = manifest
                    break
            if partial is not None:
                break
            time.sleep(0.1)
        if sender.poll() is None:
            sender.send_signal(signal.SIGKILL)
        sender.wait(timeout=30)
        if partial is None:
            for manifest_path in (b_dir / "transfers").glob("*/manifest.json"):
                manifest = json.loads(manifest_path.read_text())
                if manifest["payload"]["name"] == second.name:
                    partial = manifest
                    break
        if partial is None:
            raise RuntimeError("resume manifest not found after killing sender")
        have_before = len(partial["haveChunks"])
        total_chunks = len(partial["chunkHashes"])
        if not (0 < have_before < total_chunks):
            raise RuntimeError(
                f"expected partial transfer, have {have_before}/{total_chunks} chunks"
            )

        resume_receipt = run(
            [
                str(BIN),
                "send-file",
                "--data-dir",
                str(a_dir),
                "--alias",
                "Gate A",
                "--bind",
                "127.0.0.1",
                "--port",
                "53317",
                "--peer",
                b_id,
                "--file",
                str(second),
                "--streams",
                "4",
            ],
            timeout=600,
        )
        received_second = b_dir / "inbox" / second.name
        received_second_hash = sha256_file(received_second)
        results["killAndResume"] = {
            "chunksBeforeKill": have_before,
            "totalChunks": total_chunks,
            "receipt": resume_receipt,
            "sourceSha256": second_hash,
            "receivedSha256": received_second_hash,
            "hashMatches": second_hash == received_second_hash,
        }
        if second_hash != received_second_hash:
            raise RuntimeError("resumed transfer hash mismatch")
        if resume_receipt["resumedChunks"] <= 0:
            raise RuntimeError("resume receipt did not report reused chunks")

        compat_file = work / "localsend-compat.bin"
        make_file(compat_file, 8 * 1024 * 1024)
        compat_hash = sha256_file(compat_file)
        compat = run(
            [
                str(BIN),
                "localsend-send",
                "--data-dir",
                str(a_dir),
                "--alias",
                "Gate A",
                "--bind",
                "127.0.0.1",
                "--port",
                "53317",
                "--peer",
                "127.0.0.1:53319",
                "--file",
                str(compat_file),
            ],
            timeout=120,
        )
        compat_received = b_dir / "inbox" / compat_file.name
        compat_received_hash = sha256_file(compat_received)
        text = run(
            [
                str(BIN),
                "localsend-text",
                "--data-dir",
                str(a_dir),
                "--alias",
                "Gate A",
                "--bind",
                "127.0.0.1",
                "--port",
                "53317",
                "--peer",
                "127.0.0.1:53319",
                "--text",
                "CONTINUUM Share LocalSend v2 gate",
            ],
            timeout=60,
        )
        results["localSendV2Compat"] = {
            "file": compat,
            "sourceSha256": compat_hash,
            "receivedSha256": compat_received_hash,
            "hashMatches": compat_hash == compat_received_hash,
            "text": text,
            "stockBinaryTested": False,
            "note": "Spec-faithful v2 implementation tested against our receiver; no stock LocalSend binary was run in this environment.",
        }
        if compat_hash != compat_received_hash:
            raise RuntimeError("LocalSend compat hash mismatch")

        # Folder send: nested tree + empty dir, interrupted then resumed.
        folder = work / "gate-folder"
        (folder / "src" / "deep").mkdir(parents=True)
        (folder / "empty").mkdir()
        (folder / "src" / "deep" / "a.txt").write_bytes(b"alpha" * 1000)
        (folder / "src" / "b.txt").write_bytes(b"alpha" * 1000)
        make_file(folder / "big.bin", 12 * 1024 * 1024)
        folder_hashes = {
            str(path.relative_to(folder)): sha256_file(path)
            for path in folder.rglob("*") if path.is_file()
        }
        interrupted = subprocess.run(
            [
                str(BIN), "send-folder",
                "--data-dir", str(a_dir), "--alias", "Gate A",
                "--bind", "127.0.0.1", "--port", "53317",
                "--peer", b_id, "--folder", str(folder),
                "--streams", "1", "--fail-after-chunks", "1",
            ],
            text=True, capture_output=True, timeout=300,
        )
        if interrupted.returncode == 0:
            raise RuntimeError("folder interruption simulation unexpectedly succeeded")
        folder_receipt = run(
            [
                str(BIN), "send-folder",
                "--data-dir", str(a_dir), "--alias", "Gate A",
                "--bind", "127.0.0.1", "--port", "53317",
                "--peer", b_id, "--folder", str(folder),
            ],
            timeout=300,
        )
        received_root = b_dir / "inbox" / "gate-folder"
        folder_ok = all(
            sha256_file(received_root / rel) == digest
            for rel, digest in folder_hashes.items()
        ) and (received_root / "empty").is_dir()
        results["folderSend"] = {
            "receipt": folder_receipt,
            "hashesMatch": folder_ok,
            "emptyDirRecreated": (received_root / "empty").is_dir(),
        }
        if not folder_ok or folder_receipt["resumedChunks"] <= 0:
            raise RuntimeError(f"folder send gate failed: {results['folderSend']}")

        # WebDrop: token required, upload + download + text round-trip.
        share_file = work / "webdrop-share.bin"
        make_file(share_file, 1024 * 1024)
        share_hash = sha256_file(share_file)
        webdrop = subprocess.Popen(
            [
                str(BIN), "webdrop",
                "--data-dir", str(work / "wd"), "--alias", "Gate WD",
                "--bind", "127.0.0.1", "--port", "53321",
                "--webdrop-port", "0", "--ttl-secs", "300",
                "--share", str(share_file),
            ],
            text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        try:
            ready = json.loads(webdrop.stdout.readline())
            url = ready["webdrop"]["urls"][0]
            base, token = url.split("/?token=")
            def http(method, path, body=None):
                req = urllib.request.Request(base + path, data=body, method=method)
                try:
                    with urllib.request.urlopen(req, timeout=30) as resp:
                        return resp.status, resp.read()
                except urllib.error.HTTPError as exc:
                    return exc.code, exc.read()
            no_token_status, _ = http("GET", "/")
            wrong_status, _ = http("GET", "/?token=wrong")
            portal_status, portal = http("GET", f"/?token={token}")
            upload_body = os.urandom(2 * 1024 * 1024)
            upload_status, upload_resp = http(
                "POST", f"/upload?name=phone%2Fphoto.bin&token={token}", upload_body
            )
            upload_json = json.loads(upload_resp)
            download_status, downloaded = http("GET", f"/download/0?token={token}")
            text_status, _ = http("POST", f"/text?token={token}", "مرحبا من المتصفح".encode())
            uploaded_path = work / "wd" / "inbox" / "phone" / "photo.bin"
            results["webdrop"] = {
                "noTokenStatus": no_token_status,
                "wrongTokenStatus": wrong_status,
                "portalStatus": portal_status,
                "portalHasInfinity": "∞" in portal.decode("utf-8", "replace"),
                "uploadStatus": upload_status,
                "uploadHashMatches": upload_json.get("sha256")
                == hashlib.sha256(upload_body).hexdigest()
                and sha256_file(uploaded_path) == hashlib.sha256(upload_body).hexdigest(),
                "downloadStatus": download_status,
                "downloadHashMatches": hashlib.sha256(downloaded).hexdigest() == share_hash,
                "textStatus": text_status,
                "qrSvgPresent": ready["webdrop"]["qrSvg"].startswith("<svg"),
            }
            wd = results["webdrop"]
            if not (
                wd["noTokenStatus"] == 401 and wd["wrongTokenStatus"] == 401
                and wd["portalStatus"] == 200 and wd["portalHasInfinity"]
                and wd["uploadStatus"] == 200 and wd["uploadHashMatches"]
                and wd["downloadStatus"] == 200 and wd["downloadHashMatches"]
                and wd["textStatus"] == 200 and wd["qrSvgPresent"]
            ):
                raise RuntimeError(f"webdrop gate failed: {wd}")
        finally:
            webdrop.terminate()
            try:
                webdrop.wait(timeout=10)
            except subprocess.TimeoutExpired:
                webdrop.kill()

        results["gate"] = "PASS"
        output = ROOT / "phase0-gate-results.json"
        output.write_text(json.dumps(results, indent=2, ensure_ascii=False) + "\n")
        print(json.dumps(results, indent=2, ensure_ascii=False))
        print(f"\nPhase 0 gate PASS. Results: {output}")
        return 0
    finally:
        if server is not None and server.poll() is None:
            server.terminate()
            try:
                server.wait(timeout=10)
            except subprocess.TimeoutExpired:
                server.kill()
        if os.environ.get("KEEP_GATE_WORK") != "1":
            shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    raise SystemExit(main())
