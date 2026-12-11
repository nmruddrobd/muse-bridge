#!/usr/bin/env python3
"""Muse Bridge fast-lane caller: SSH via the owner's Firebase RTDB.
Control plane (request/answer) still goes through the Sheet script;
data plane is RTDB REST polling at ~250ms.
Usage: fast_ssh.py [command...]"""
import base64, hashlib, json, os, socket, sys, threading, time
import urllib.request, uuid
import paramiko

HERE = os.path.dirname(os.path.abspath(__file__))
CFG = json.load(open(os.path.join(HERE, "..", "bridge-access.json")))

def call(action, **kw):
    body = json.dumps({"token": CFG["token"], "action": action, **kw}).encode()
    req = urllib.request.Request(CFG["url"], data=body,
        headers={"Content-Type": "application/json"})
    for attempt in range(4):
        try:
            with urllib.request.urlopen(req, timeout=40) as r:
                return json.loads(r.read().decode())
        except Exception:
            if attempt == 3: raise
            time.sleep(3)

def http(method, url, data=None):
    req = urllib.request.Request(url, method=method,
        data=json.dumps(data).encode() if data is not None else None,
        headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=15) as r:
        t = r.read().decode()
        return json.loads(t) if t and t != "null" else None

class FastSocket:
    def __init__(self, base):
        self.base = base; self.seq = 0; self.pseq = 0
        self.buf = bytearray(); self.lock = threading.Lock()
        self.alive = True; self.timeout = None; self._closed = False
        threading.Thread(target=self._poll, daemon=True).start()
    def _poll(self):
        while self.alive:
            try:
                obj = http("GET", f"{self.base}/p.json") or {}
                for k in sorted((int(x) for x in obj if x.isdigit())):
                    if k == self.pseq + 1:
                        with self.lock:
                            self.buf += base64.b64decode(obj[str(k)])
                        self.pseq = k
            except Exception:
                pass
            time.sleep(0.25)
    def sendall(self, data):
        self.seq += 1
        http("PUT", f"{self.base}/c/{self.seq}.json",
             base64.b64encode(data).decode())
        return len(data)
    send = sendall
    def recv(self, n):
        deadline = time.time() + (self.timeout or 120)
        while time.time() < deadline:
            with self.lock:
                if self.buf:
                    out = bytes(self.buf[:n]); del self.buf[:n]; return out
            time.sleep(0.05)
        raise socket.timeout("fast lane recv timeout")
    def settimeout(self, t): self.timeout = t
    def close(self):
        self.alive = False; self._closed = True
        try: http("PUT", f"{self.base}/c/closed.json", "1")
        except Exception: pass

def main():
    t0 = time.time()
    info = call("info")["info"]
    fb = info["fb_url"].rstrip("/")
    lane = hashlib.sha256(CFG["token"].encode()).hexdigest()
    session = str(uuid.uuid4())
    # Firebase-first start (~1s), Sheet request as fallback.
    http("PUT", f"{fb}/s/{lane}/request.json",
         {"session": session, "transport": "fast", "label": "Muse",
          "answered": False})
    answered = False
    while time.time() - t0 < 15:
        r = http("GET", f"{fb}/s/{lane}/request.json")
        if r and r.get("answered") is True:
            answered = True; break
        if r and r.get("answered") == "ssh_asleep":
            raise SystemExit("SSH asleep on phone")
        time.sleep(0.5)
    if not answered:
        payload = json.dumps({"session": session, "transport": "fast"})
        rid = call("request_connect", payload=payload)["request_id"]
        while True:
            st = call("get_request", request_id=rid)
            if st["status"] == "answered": break
            if st["status"] not in ("pending",): raise SystemExit(st)
            time.sleep(1.5)
    print(f"[answered in {time.time()-t0:.1f}s]", file=sys.stderr)
    sock = FastSocket(f"{fb}/s/{lane}/{session}")
    client = paramiko.SSHClient()
    client.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    client.connect(hostname="phone", sock=sock, username="u0_a490",
        key_filename=os.path.expanduser("~/.ssh/id_ed25519"),
        timeout=60, banner_timeout=60, auth_timeout=60)
    print(f"[ssh up in {time.time()-t0:.1f}s]", file=sys.stderr)
    cmd = " ".join(sys.argv[1:]) or "whoami; hostname; date"
    _, out, err = client.exec_command(cmd, timeout=120)
    sys.stdout.write(out.read().decode())
    sys.stderr.write(err.read().decode())
    client.close(); sock.close()
    print(f"[done in {time.time()-t0:.1f}s]", file=sys.stderr)

if __name__ == "__main__":
    main()
