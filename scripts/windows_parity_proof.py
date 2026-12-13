#!/usr/bin/env python3
"""End-to-end proof for the infinity-app (Windows exe shell) on Linux:
two real instances, pairing+SAS, settings persistence, every slot,
folder, WebDrop upload/download, USB export/import, kill+resume.
Exits nonzero on any failure; prints one PASS line per feature."""
import hashlib, json, os, re, shutil, signal, subprocess, sys, time, urllib.request, urllib.error
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
BIN = ROOT / "target/release/infinity"
WORK = ROOT / ".proof-win"
RESULTS = []

def check(name, cond, detail=""):
    RESULTS.append((name, bool(cond), detail))
    print(("PASS " if cond else "FAIL ") + name + (f" — {detail}" if detail else ""))
    if not cond:
        raise SystemExit(f"FAILED: {name} {detail}")

def sha(p): return hashlib.sha256(Path(p).read_bytes()).hexdigest()

class Inst:
    def __init__(self, name, port, ui_port, alias):
        self.name, self.port, self.ui_port = name, port, ui_port
        self.dir = WORK / name
        self.data, self.inbox = self.dir / "data", self.dir / "inbox"
        self.alias = alias
        self.proc = None; self.token = None
    def start(self, extra=()):
        args = [str(BIN), "--data-dir", str(self.data), "--port", str(self.port),
                "--ui-port", str(self.ui_port), "--no-open", *extra]
        self.log = open(self.dir / "log.txt", "ab")
        self.proc = subprocess.Popen(args, stdout=self.log, stderr=subprocess.STDOUT)
        for _ in range(100):
            time.sleep(0.1)
            txt = (self.dir / "log.txt").read_text(errors="ignore")
            m = re.findall(r"\?t=([0-9a-f]+)", txt)
            if m:
                self.token = m[-1]
                try:
                    self.state(); return
                except Exception: pass
        raise RuntimeError(f"{self.name} did not start: {(self.dir/'log.txt').read_text(errors='ignore')}")
    def stop(self, kill=False):
        if self.proc and self.proc.poll() is None:
            self.proc.send_signal(signal.SIGKILL if kill else signal.SIGTERM)
            self.proc.wait(timeout=10)
    def req(self, method, path, body=None, raw=None, headers=None):
        url = f"http://127.0.0.1:{self.ui_port}{path}"
        data = raw if raw is not None else (json.dumps(body).encode() if body is not None else None)
        r = urllib.request.Request(url, data=data, method=method)
        r.add_header("X-Token", self.token)
        if body is not None: r.add_header("Content-Type", "application/json")
        for k, v in (headers or {}).items(): r.add_header(k, v)
        try:
            with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(r, timeout=30) as resp:
                b = resp.read()
                return resp.status, (json.loads(b) if b[:1] in b"[{" else b)
        except urllib.error.HTTPError as e:
            b = e.read()
            try: return e.code, json.loads(b)
            except Exception: return e.code, b
    def state(self):
        st, v = self.req("GET", "/api/state"); assert st == 200, v; return v
    def wait_job(self, job_id, timeout=120):
        t0 = time.time()
        while time.time() - t0 < timeout:
            for j in self.state()["jobs"]:
                if j["id"] == job_id and j["status"] != "running":
                    return j
            time.sleep(0.2)
        raise RuntimeError(f"job {job_id} timeout")
    def wait_file(self, path, timeout=30):
        t0 = time.time()
        while time.time() - t0 < timeout:
            if Path(path).exists(): return True
            time.sleep(0.2)
        return False

def main():
    if WORK.exists(): shutil.rmtree(WORK)
    (WORK / "a").mkdir(parents=True); (WORK / "b").mkdir(parents=True)
    src = WORK / "src"; src.mkdir()
    a = Inst("a", 53401, 53411, "جهاز-أ")
    b = Inst("b", 53402, 53412, "جهاز-ب")
    try:
        a.start(["--alias", a.alias, "--inbox", str(a.inbox)])
        b.start(["--alias", b.alias, "--inbox", str(b.inbox)])
        check("instances start + state", a.state()["device"]["alias"] == a.alias)

        # UI surface: settings tab, theme, family, slots present in served HTML
        st, html = a.req("GET", "/")
        html = html.decode()
        check("UI has settings+theme+family+slots",
              all(x in html for x in ["t-settings", "themeSeg", "setInbox", "dirPicker",
                                      "t-family", "clipSlot", "dropImg", "data-theme"]))

        # Settings: apply live + persist across restart
        new_inbox = WORK / "a" / "downloads2"
        st, v = a.req("POST", "/api/settings", {"theme": "light", "language": "en",
                      "alias": "Amr-PC", "inbox": str(new_inbox), "localsend": True})
        check("settings apply live", st == 200 and v["alias"] == "Amr-PC"
              and v["inboxPath"] == str(new_inbox) and v["localsend"] is True, str(v)[:200])
        st, v = a.req("GET", f"/api/dirs?path={WORK}")
        check("directory picker endpoint", st == 200 and any(d["name"] == "src" for d in v["dirs"]))
        a.stop(); a.start()  # no alias/inbox flags: settings must win
        s = a.state()
        check("settings persist after restart",
              s["settings"]["theme"] == "light" and s["settings"]["language"] == "en"
              and s["device"]["alias"] == "Amr-PC" and s["inboxPath"] == str(new_inbox)
              and s["localsend"] is True, json.dumps(s["settings"]))
        a.inbox = new_inbox

        # Discovery + pairing + SAS
        a.req("POST", "/api/addpeer", {"ip": "127.0.0.1", "port": b.port})
        b.req("POST", "/api/addpeer", {"ip": "127.0.0.1", "port": a.port})
        st, v = a.req("POST", "/api/refresh", {})
        check("refresh endpoint", st == 200)
        devs = a.state()["devices"]
        check("devices+presence listed", any(d["alias"] == b.alias for d in devs),
              json.dumps([(d["alias"], d["presence"]) for d in devs], ensure_ascii=False))
        st, v = b.req("POST", "/api/paircode", {})
        code = v["code"]
        st, v = a.req("POST", "/api/pair", {"peer": f"127.0.0.1:{b.port}", "code": code})
        sas_a = v.get("sas")
        time.sleep(0.5)
        sas_b = (b.state().get("sas") or {}).get("sasCode")
        check("pairing + SAS match", st == 200 and sas_a and sas_a == sas_b, f"{sas_a} vs {sas_b}")
        peer = [d for d in a.state()["devices"] if d["alias"] == b.alias][0]["deviceId"]

        def send_upload(name, data, kind, mime=None):
            q = f"/api/upload?name={name}&peer={peer}&kind={kind}" + (f"&mime={mime}" if mime else "")
            st, v = a.req("POST", q, raw=data)
            assert st == 200, v
            return a.wait_job(v["job"])

        # File slot
        data = os.urandom(3 * 1024 * 1024)
        (src / "file.bin").write_bytes(data)
        j = send_upload("file.bin", data, "file")
        check("file slot + hash", j["status"] == "done" and sha(b.inbox / "file.bin") == hashlib.sha256(data).hexdigest(), j["message"])
        # Image slot (real PNG header bytes)
        png = bytes.fromhex("89504e470d0a1a0a") + os.urandom(200_000)
        j = send_upload("photo.png", png, "image")
        check("image slot + hash", j["status"] == "done" and sha(b.inbox / "photo.png") == hashlib.sha256(png).hexdigest())
        # Text slot (Arabic)
        st, v = a.req("POST", "/api/sendtext", {"peer": peer, "text": "سلام يا رئيس ∞"})
        j = a.wait_job(v["job"])
        check("text slot Arabic", j["status"] == "done" and "سلام يا رئيس" in (b.inbox / "message.txt").read_text())
        # Clipboard text + image
        st, v = a.req("POST", "/api/sendclipboard", {"peer": peer, "text": "clipboard-نص-123"})
        j = a.wait_job(v["job"])
        check("clipboard text", j["status"] == "done" and (b.inbox / "clipboard.txt").read_text() == "clipboard-نص-123")
        j = send_upload("clipboard.png", png, "clipboard", "image/png")
        check("clipboard image + hash", j["status"] == "done" and sha(b.inbox / "clipboard.png") == hashlib.sha256(png).hexdigest())
        # Folder via path
        folder = src / "proj"; (folder / "sub").mkdir(parents=True); (folder / "empty").mkdir()
        (folder / "a.txt").write_text("alpha"); (folder / "sub" / "b.bin").write_bytes(os.urandom(500_000))
        st, v = a.req("POST", "/api/sendpath", {"peer": peer, "path": str(folder)})
        j = a.wait_job(v["job"])
        check("folder send tree+empty", j["status"] == "done"
              and (b.inbox / "proj/a.txt").read_text() == "alpha"
              and sha(b.inbox / "proj/sub/b.bin") == sha(folder / "sub/b.bin")
              and (b.inbox / "proj/empty").is_dir(), j["message"])
        # Inbox listing + download endpoint
        names = [f["path"] for f in b.state()["inbox"]]
        st, body = b.req("GET", "/dl?p=file.bin")
        check("inbox list + download", "file.bin" in names and hashlib.sha256(body).hexdigest() == hashlib.sha256(data).hexdigest())

        # WebDrop: share download + upload, token enforced
        share = src / "shared.txt"; share.write_text("shared-download-محتوى")
        st, v = b.req("POST", "/api/webdrop", {"action": "start", "ttlMinutes": 5, "sharePath": str(share)})
        check("webdrop start+QR", st == 200 and v.get("qrSvg") and v.get("urls"), str(v)[:160])
        url = v["urls"][0]
        # Sandbox egress intercepts LAN IPs; same server answers on loopback.
        url = re.sub(r"http://[^:/]+", "http://127.0.0.1", url)
        base, token = url.split("?token=")
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        def raw_req(method, u, data=None):
            r = urllib.request.Request(u, data=data, method=method)
            try:
                with opener.open(r, timeout=15) as resp: return resp.status, resp.read()
            except urllib.error.HTTPError as e: return e.code, e.read()
        check("webdrop no-token 401", raw_req("GET", base)[0] == 401)
        check("webdrop portal 200", raw_req("GET", url)[0] == 200)
        st, body = raw_req("GET", f"{base}download/0?token={token}")
        check("webdrop download hash", st == 200 and body == share.read_bytes())
        up = os.urandom(400_000)
        st, body = raw_req("POST", f"{base}upload?name=wd-up.bin&token={token}", up)
        check("webdrop upload hash", st == 200 and b.wait_file(b.inbox / "wd-up.bin")
              and sha(b.inbox / "wd-up.bin") == hashlib.sha256(up).hexdigest())
        b.req("POST", "/api/webdrop", {"action": "stop"})

        # USB export/import
        usb_dir = WORK / "usb"; usb_dir.mkdir()
        st, v = a.req("POST", "/api/usb/export", {"dest": str(usb_dir),
                      "paths": [str(src / "file.bin"), str(folder)], "useStaged": False, "withApp": False})
        check("usb export", st == 200 and v["files"] >= 3, str(v)[:160])
        st, v = b.req("POST", "/api/usb/import", {"src": str(usb_dir), "force": True})
        ok = st == 200 and v["bundles"] and not v["bundles"][0]["errors"]
        check("usb import no errors", ok, str(v)[:200])

        # Diagnostics surface
        check("diagnostics present", "diagnostics" in a.state())

        # Kill + resume a large file
        big = src / "big.bin"; big.write_bytes(os.urandom(192 * 1024 * 1024))
        st, v = a.req("POST", "/api/sendpath", {"peer": peer, "path": str(big)})
        job = v["job"]
        killed = False
        t0 = time.time()
        while time.time() - t0 < 60:
            mans = list((b.data / "transfers").glob("*/manifest.json"))
            have = 0
            for m in mans:
                try:
                    d = json.loads(m.read_text())
                    if d["payload"]["name"] == "big.bin": have = len(d["haveChunks"])
                except Exception: pass
            if 3 <= have < 48:
                a.stop(kill=True); killed = True; break
            if (b.inbox / "big.bin").exists(): break
            time.sleep(0.05)
        check("killed sender mid-transfer", killed)
        a.start()
        # peer may need re-observation after restart
        a.req("POST", "/api/addpeer", {"ip": "127.0.0.1", "port": b.port})
        st, v = a.req("POST", "/api/sendpath", {"peer": peer, "path": str(big)})
        j = a.wait_job(v["job"], timeout=180)
        check("resume after kill + hash", j["status"] == "done" and "resumed" in j["message"]
              and sha(b.inbox / "big.bin") == sha(big), j["message"])
        print(f"\nALL {len(RESULTS)} CHECKS PASS")
    finally:
        a.stop(kill=True); b.stop(kill=True)

if __name__ == "__main__":
    main()
