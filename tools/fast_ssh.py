#!/usr/bin/env python3
"""Muse Bridge caller: SSH via the owner's Firebase RTDB.

Speed design (2026-12-14, goal: beat fresh Tailscale SSH ~5.3s):
- fb_url is cached in bridge-access.json, so the slow Apps Script
  `info` call (~3s) is off the hot path; it only runs on first use
  or when a cached address stops answering.
- Firebase HTTP uses persistent keep-alive connections (one per
  thread, through the runtime proxy when present) instead of a new
  TLS handshake per chunk.
- Phone chunks arrive by Firebase SSE streaming (p.json,
  text/event-stream): push latency measured 0-12ms after the
  phone's PUT, keep-alive every ~30s. Next-chunk polling
  (p/<seq>.json) remains as fallback whenever the stream is
  unhealthy, and chunks are deduped by sequence so a reconnect
  snapshot can never deliver a byte twice.
- Chunk nodes are parsed as both JSON array and object: RTDB
  returns purely numeric keys as an array ([null, chunk]).
- Consumed chunks are pruned during the session (receiver deletes
  what it already delivered, in batches), so an SSE reconnect
  snapshot stays tiny instead of re-downloading the whole session
  and burning Firebase quota. The phone prunes c/<seq> the same
  way; old peers are unaffected because neither side ever re-reads
  a delivered chunk.
- 500 KB law (owner rule): this SSH session rides Firebase, so it
  is for terminal bytes only. A byte counter (sent + received
  plain bytes) warns at ~400 KB and hard-aborts past 500 KB, per
  command and per session, with a Drive-lane error. File-shaped
  work must not start here at all: >500 KB or unknown size goes
  via bulk_push.py / bulk_pull.py (Google Drive), never cat/SFTP/
  screencap over this session. Firebase writes use print=silent
  so RTDB echoes do not burn download quota.

Usage: fast_ssh.py [command...]
"""
import base64, hashlib, json, os, socket, sys
import http.client as http_client
import threading, time, urllib.parse, urllib.request, uuid
import paramiko
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

HERE = os.path.dirname(os.path.abspath(__file__))
CFG_PATH = os.path.join(HERE, "..", "bridge-access.json")
CFG = json.load(open(CFG_PATH))


import re
_SCRIPT_RE = re.compile(
    r"^https://script\.google\.com/macros/s/[A-Za-z0-9_-]+/exec$")
_FB_RE = re.compile(
    r"^https://[a-z0-9-]+(-default-rtdb)?\."
    r"(firebaseio\.com|[a-z0-9-]+\.firebasedatabase\.app)$")


def _save_cfg():
    tmp = CFG_PATH + ".tmp"
    with open(tmp, "w") as f:
        json.dump(CFG, f)
    os.chmod(tmp, 0o600)
    os.replace(tmp, CFG_PATH)


def call(action, **kw):
    if not _SCRIPT_RE.match(CFG.get("url", "")):
        raise SystemExit("bridge-access.json url is not a "
                         "script.google.com deployment URL")
    body = json.dumps({"token": CFG["token"], "action": action, **kw}).encode()
    req = urllib.request.Request(CFG["url"], data=body,
        headers={"Content-Type": "application/json"})
    for attempt in range(4):
        try:
            with urllib.request.urlopen(req, timeout=40) as r:
                return json.loads(r.read().decode())
        except Exception:
            if attempt == 3:
                raise
            time.sleep(3)


def _key():
    return hashlib.sha256(
        f"muse-bridge-enc-v1:{CFG['token']}".encode()).digest()


def encrypt(plain):
    iv = os.urandom(12)
    ct = AESGCM(_key()).encrypt(iv, plain, None)
    return "enc1:" + base64.b64encode(iv + ct).decode()


def decrypt(value):
    if not value.startswith("enc1:"):
        raise ValueError("unencrypted chunk refused")
    packed = base64.b64decode(value[len("enc1:"):])
    return AESGCM(_key()).decrypt(packed[:12], packed[12:], None)


# --- persistent Firebase HTTP (keep-alive, proxy aware) ---

_tls = threading.local()


def _connection(host):
    conns = getattr(_tls, "conns", None)
    if conns is None:
        conns = _tls.conns = {}
    conn = conns.get(host)
    if conn is None:
        proxy = (os.environ.get("HTTPS_PROXY")
                 or os.environ.get("https_proxy") or "")
        if proxy:
            p = urllib.parse.urlparse(proxy)
            conn = http_client.HTTPSConnection(
                p.hostname, p.port or 3128, timeout=15)
            headers = {}
            if p.username:
                cred = base64.b64encode(
                    f"{urllib.parse.unquote(p.username)}:"
                    f"{urllib.parse.unquote(p.password or '')}"
                    .encode()).decode()
                headers["Proxy-Authorization"] = f"Basic {cred}"
            conn.set_tunnel(host, 443, headers=headers)
        else:
            conn = http_client.HTTPSConnection(host, 443, timeout=15)
        conns[host] = conn
    return conn


# 500 KB law: warn at ~400 KB, hard-abort past 500 KB of plain
# SSH bytes (sent + received), per command and per session.
BUDGET_WARN_BYTES = 400 * 1024
BUDGET_CAP_BYTES = 500 * 1024
BUDGET_ERROR = (
    "SSH byte budget exceeded (>500 KB over Firebase). This "
    "session is for terminal bytes only: move files via the "
    "Google Drive lane (tools/bulk_push.py VM->phone, "
    "tools/bulk_pull.py phone->VM), never cat/SFTP/screencap "
    "over SSH. No fallback was used.")
_last_budget_abort = 0.0  # monotonic time of the last abort here


class BudgetExceeded(IOError):
    """The 500 KB Firebase byte budget was exceeded; the session
    was closed. Callers must NOT retry the command over SSH —
    retrying would burn the same bytes again. Use the Drive lane."""


def http(method, url, data=None):
    """One Firebase REST call on a reused connection.

    Retries once on a stale keep-alive connection; every call here
    is idempotent (same path, same value), so retry is safe.
    Writes use print=silent: RTDB otherwise echoes the written
    value back and that echo counts as download quota.
    """
    if method in ("PUT", "PATCH", "DELETE") and "print=" not in url:
        url += ("&" if "?" in url else "?") + "print=silent"
    parts = urllib.parse.urlsplit(url)
    path = parts.path + (f"?{parts.query}" if parts.query else "")
    body = json.dumps(data).encode() if data is not None else None
    last = None
    for _ in range(2):
        conn = _connection(parts.hostname)
        try:
            conn.request(method, path, body=body,
                         headers={"Content-Type": "application/json"})
            resp = conn.getresponse()
            text = resp.read().decode()
            if resp.status >= 400:
                raise IOError(f"HTTP {resp.status}: {text[:120]}")
            return json.loads(text) if text and text != "null" else None
        except (http_client.HTTPException, ConnectionError,
                socket.timeout, OSError) as e:
            last = e
            try:
                conn.close()
            except Exception:
                pass
            _tls.conns.pop(parts.hostname, None)
    raise last


def sse_chunks(event, data):
    """Yield (seq, raw) chunk pairs from one Firebase SSE event.

    Handles the shapes RTDB actually sends: initial snapshot
    put path=/ with data as array [null, chunk, ...] or object
    {"1": chunk}, later put path=/<seq>, and patch with
    data {"/<seq>": chunk}. Non-numeric keys (dummy x, closed)
    are ignored here.
    """
    if not isinstance(data, dict):
        return
    path = data.get("path") or "/"
    inner = data.get("data")
    if path == "/":
        if isinstance(inner, list):
            for i, value in enumerate(inner):
                if i >= 1 and isinstance(value, str) and value:
                    yield i, value
        elif isinstance(inner, dict):
            for key, value in inner.items():
                seq = key.lstrip("/")
                if seq.isdigit() and isinstance(value, str) and value:
                    yield int(seq), value
    else:
        seq = path.lstrip("/")
        if seq.isdigit() and isinstance(inner, str) and inner:
            yield int(seq), inner


class FastSocket:
    """SSH byte stream over Firebase chunk nodes c/<seq>, p/<seq>.

    Receiving is SSE-first with polling fallback; both paths feed
    _deliver, which dedupes by sequence and holds out-of-order
    chunks until the gap fills.
    """

    def __init__(self, base):
        self.base = base
        self.seq = 0
        self.pseq = 0
        self.pruned_pseq = 0
        self._pruning = False
        self.buf = bytearray()
        self.pending = {}
        self.lock = threading.Lock()
        self.alive = True
        self.timeout = None
        self._closed = False
        self._stream_ok = False
        self._stream_seen = 0.0
        # 500 KB law counters: plain bytes sent + received.
        self.session_bytes = 0
        self.command_bytes = 0
        self._warned_session = False
        self._warned_command = False
        self._budget_error = None
        threading.Thread(target=self._stream, daemon=True).start()
        threading.Thread(target=self._poll, daemon=True).start()

    # Prune consumed p/<seq> chunks in batches of this many, so a
    # reconnect snapshot holds at most a batch, not the session.
    PRUNE_EVERY = 8

    def reset_command_budget(self):
        """Start a fresh per-command count (run_command calls this;
        the per-session count keeps running)."""
        with self.lock:
            self.command_bytes = 0
            self._warned_command = False

    def _count_locked(self, n):
        """Add n plain bytes; warn ~400 KB, abort past 500 KB.
        Caller holds self.lock. Returns True if still in budget."""
        self.session_bytes += n
        self.command_bytes += n
        if self.session_bytes > BUDGET_CAP_BYTES or \
                self.command_bytes > BUDGET_CAP_BYTES:
            if self._budget_error is None:
                self._budget_error = BudgetExceeded(BUDGET_ERROR)
                print(f"[fast_ssh] {BUDGET_ERROR}", file=sys.stderr)
            return False
        if self.session_bytes >= BUDGET_WARN_BYTES and \
                not self._warned_session:
            self._warned_session = True
            print(f"[fast_ssh] warning: session at "
                  f"{self.session_bytes // 1024} KB of the 500 KB "
                  "Firebase budget; use the Drive lane for files",
                  file=sys.stderr)
        if self.command_bytes >= BUDGET_WARN_BYTES and \
                not self._warned_command:
            self._warned_command = True
            print(f"[fast_ssh] warning: command at "
                  f"{self.command_bytes // 1024} KB of the 500 KB "
                  "Firebase budget; use the Drive lane for files",
                  file=sys.stderr)
        return True

    def _abort_budget(self):
        """Close the session after a budget abort (idempotent)."""
        global _last_budget_abort
        _last_budget_abort = time.monotonic()
        self.alive = False
        if not self._closed:
            self._closed = True
            try:
                http("PUT", f"{self.base}/c/closed.json", "1")
            except Exception:
                pass

    def _deliver(self, seq, raw):
        over = False
        with self.lock:
            if seq <= self.pseq or seq in self.pending:
                return
            self.pending[seq] = raw
            while self.pseq + 1 in self.pending:
                chunk = decrypt(self.pending.pop(self.pseq + 1))
                self.pseq += 1
                if not self._count_locked(len(chunk)):
                    # Past the cap: do not deliver this chunk (or
                    # any later one); recv() raises BudgetExceeded
                    # once the already-buffered bytes drain.
                    over = True
                    break
                self.buf += chunk
        if over:
            self._abort_budget()
            return
        self._maybe_prune()

    def _maybe_prune(self):
        with self.lock:
            if self._pruning or \
                    self.pseq - self.pruned_pseq < self.PRUNE_EVERY:
                return
            self._pruning = True
            upto = self.pseq
        threading.Thread(target=self._prune, args=(upto,),
                         daemon=True).start()

    def _prune(self, upto):
        ok = False
        try:
            with self.lock:
                start = self.pruned_pseq + 1
            if start <= upto:
                # One multi-path PATCH deletes the whole batch;
                # null values delete keys in RTDB.
                http("PATCH", f"{self.base}/p.json",
                     {str(i): None for i in range(start, upto + 1)})
                with self.lock:
                    self.pruned_pseq = max(self.pruned_pseq, upto)
                ok = True
        except Exception:
            pass  # retried on a later chunk; never blocks delivery
        finally:
            with self.lock:
                self._pruning = False
        if ok and self.alive:
            self._maybe_prune()  # more may have piled up meanwhile

    def _stream(self):
        # One dedicated connection per attempt (never the shared
        # keep-alive pool). Reconnect with backoff; the initial
        # snapshot on reconnect is deduped by _deliver.
        backoff = 0.5
        parts = urllib.parse.urlsplit(f"{self.base}/p.json")
        while self.alive:
            conn = None
            try:
                conn = _connection(parts.hostname)
                conn.request("GET", parts.path, headers={
                    "Accept": "text/event-stream",
                    "Cache-Control": "no-cache",
                })
                resp = conn.getresponse()
                if resp.status != 200:
                    raise IOError(f"stream HTTP {resp.status}")
                self._stream_ok = True
                self._stream_seen = time.time()
                backoff = 0.5
                event, lines = None, []
                while self.alive:
                    line = resp.readline()
                    if not line:
                        raise IOError("stream eof")
                    self._stream_seen = time.time()
                    text = line.decode(errors="replace").rstrip("\r\n")
                    if text == "":
                        if event in ("put", "patch") and lines:
                            try:
                                data = json.loads("\n".join(lines))
                            except Exception:
                                data = None
                            for seq, raw in sse_chunks(event, data):
                                self._deliver(seq, raw)
                        event, lines = None, []
                    elif text.startswith("event:"):
                        event = text[6:].strip()
                    elif text.startswith("data:"):
                        lines.append(text[5:].strip())
            except Exception:
                pass
            finally:
                self._stream_ok = False
                if conn is not None:
                    try:
                        conn.close()
                    except Exception:
                        pass
                    conns = getattr(_tls, "conns", None)
                    if conns is not None:
                        conns.pop(parts.hostname, None)
            if self.alive:
                time.sleep(backoff)
                backoff = min(backoff * 2, 5.0)

    def _poll(self):
        # Fallback only: while the SSE stream is healthy (event or
        # keep-alive within 45s) this thread just watches health.
        # When the stream is down it polls only the next chunk,
        # fast while chunks flow, slower for an idle warm session.
        last_chunk = time.time()
        while self.alive:
            if self._stream_ok and time.time() - self._stream_seen < 45:
                time.sleep(0.25)
                continue
            try:
                with self.lock:
                    want = self.pseq + 1
                value = http("GET", f"{self.base}/p/{want}.json")
                if isinstance(value, str) and value:
                    self._deliver(want, value)
                    last_chunk = time.time()
                    continue  # next chunk may already be there
            except Exception:
                pass
            time.sleep(0.05 if time.time() - last_chunk < 10 else 0.3)

    def sendall(self, data):
        with self.lock:
            if self._budget_error is not None:
                raise self._budget_error
            in_budget = self._count_locked(len(data))
        if not in_budget:
            # Refuse before the chunk is written: the bytes that
            # would cross 500 KB never reach Firebase.
            self._abort_budget()
            raise self._budget_error
        self.seq += 1
        http("PUT", f"{self.base}/c/{self.seq}.json", encrypt(data))
        return len(data)

    send = sendall

    def recv(self, n):
        deadline = time.time() + (self.timeout or 120)
        while time.time() < deadline:
            with self.lock:
                if self.buf:
                    out = bytes(self.buf[:n])
                    del self.buf[:n]
                    return out
                if self._budget_error is not None:
                    raise self._budget_error
            time.sleep(0.01)
        raise socket.timeout("fast lane recv timeout")

    def settimeout(self, t):
        self.timeout = t

    def close(self):
        self.alive = False
        if self._closed:
            return
        self._closed = True
        try:
            http("PUT", f"{self.base}/c/closed.json", "1")
        except Exception:
            pass


def fb_url(refresh=False):
    """Firebase base URL, cached in bridge-access.json (mode 600)."""
    if not refresh and CFG.get("fb_url"):
        fb = CFG["fb_url"].rstrip("/")
        if not _FB_RE.match(fb):
            raise SystemExit("cached fb_url is not a Firebase "
                             "database URL; refusing to use it")
        return fb, True
    fb = call("info")["info"]["fb_url"].rstrip("/")
    if not _FB_RE.match(fb):
        raise SystemExit("info returned a non-Firebase fb_url; "
                         "refusing to use it")
    if CFG.get("fb_url") != fb:
        CFG["fb_url"] = fb
        _save_cfg()
    return fb, False


def request_session(fb, lane, session, wait_s=20):
    """Write the connect request; return answered value or None.

    On timeout, leave a closed marker in the session node so a
    phone that started the session but whose answered flag was
    lost releases the bridge at once instead of blocking it
    until the idle timeout.
    """
    http("PUT", f"{fb}/s/{lane}/request.json",
         {"session": session, "transport": "fast", "label": "Muse",
          "answered": False})
    deadline = time.time() + wait_s
    while time.time() < deadline:
        r = http("GET", f"{fb}/s/{lane}/request.json")
        if isinstance(r, dict) and r.get("session") == session and \
                r.get("answered") not in (False, None):
            return r["answered"]
        time.sleep(0.1)
    try:
        http("PUT", f"{fb}/s/{lane}/{session}/c/closed.json", "1")
    except Exception:
        pass
    return None


class _PinnedHostKeyPolicy(paramiko.MissingHostKeyPolicy):
    """Trust-on-first-use host-key pinning: the first fingerprint
    seen is saved in bridge-access.json; a later mismatch fails
    closed instead of silently trusting a new key."""

    def missing_host_key(self, client, hostname, key):
        fp = hashlib.sha256(key.asbytes()).hexdigest()
        known = CFG.get("ssh_host_key_sha256")
        if known and known != fp:
            raise paramiko.SSHException(
                "SSH host key changed (pinned fingerprint "
                "mismatch) — refusing to connect. If you "
                "reinstalled Termux, remove ssh_host_key_sha256 "
                "from bridge-access.json and retry.")
        if not known:
            CFG["ssh_host_key_sha256"] = fp
            _save_cfg()
            print("[ssh host key pinned on first use]",
                  file=sys.stderr)
        client.get_host_keys().add(hostname, key.get_name(), key)


def connect_ssh(t0=None):
    """Open one Bridge SSH session; return (client, socket)."""
    t0 = t0 or time.time()
    fb, cached = fb_url()
    print(f"[fb {'cached' if cached else 'from info'} "
          f"in {time.time() - t0:.1f}s]", file=sys.stderr)
    lane = hashlib.sha256(CFG["token"].encode()).hexdigest()
    session = str(uuid.uuid4())
    answered = request_session(fb, lane, session)
    if answered is None and cached:
        # One retry on the cached address first: a lost answered
        # flag is likelier than a stale address, and refreshing
        # through Apps Script can itself fail.
        session = str(uuid.uuid4())
        answered = request_session(fb, lane, session)
    if answered is None and cached:
        try:
            fb, _ = fb_url(refresh=True)
            session = str(uuid.uuid4())
            answered = request_session(fb, lane, session)
        except Exception:
            pass  # fall through to the Sheet request path
    if answered == "busy":
        # A previous session is still held on the phone; the
        # app watchdog frees a stuck one within ~20-90s.
        print("[bridge busy: previous session held, "
              "waiting 25s and retrying once]", file=sys.stderr)
        time.sleep(25)
        session = str(uuid.uuid4())
        answered = request_session(fb, lane, session)
        if answered == "busy":
            raise SystemExit(
                "Bridge busy: a previous session is still held "
                "on the phone. Wait a minute and retry; if it "
                "persists, open Muse Bridge on the phone.")
    if answered == "ssh_asleep":
        raise SystemExit(
            "SSH asleep on phone: Termux/sshd is not running. "
            "Open Termux on the phone (sshd starts with it), "
            "then retry.")
    if isinstance(answered, str) and answered.startswith("token_"):
        raise SystemExit(
            f"Bridge refused: {answered}. The token was revoked "
            "or expired — ask the owner for a fresh pair from "
            "Connect Muse.")
    if answered is not True:
        raise SystemExit(
            "Bridge did not answer over Firebase. There is no "
            "Sheet fallback: check the app live map (Firebase "
            "problem / bridge OFF) and finish setup step 6.")
    print(f"[answered in {time.time() - t0:.1f}s]", file=sys.stderr)
    # No dummy keys: app and caller both parse the array shape
    # RTDB returns for numeric chunk keys (proven live).
    sock = FastSocket(f"{fb}/s/{lane}/{session}")
    client = paramiko.SSHClient()
    client.set_missing_host_key_policy(_PinnedHostKeyPolicy())
    if not CFG.get("ssh_user"):
        raise SystemExit("bridge-access.json needs ssh_user "
                         "(output of whoami in Termux)")
    client.connect(hostname="phone", sock=sock,
        username=CFG["ssh_user"],
        key_filename=os.path.expanduser("~/.ssh/id_ed25519"),
        timeout=60, banner_timeout=60, auth_timeout=60,
        look_for_keys=False, allow_agent=False)
    print(f"[ssh up in {time.time() - t0:.1f}s]", file=sys.stderr)
    client._fast_sock = sock  # for run_command's budget reset
    return client, sock


def run_command(client, cmd, timeout=120, sock=None):
    if _last_budget_abort and \
            time.monotonic() - _last_budget_abort < 60:
        # A command just blew the 500 KB budget in this process.
        # Warm-daemon style retry-on-failure would re-run it over a
        # fresh session and burn the same Firebase bytes again, so
        # refuse exec-channel retries for a minute. (The warm shell
        # path itself is unaffected; only this retry path is.)
        raise BudgetExceeded(BUDGET_ERROR)
    sock = sock or getattr(client, "_fast_sock", None)
    if sock is not None:
        sock.reset_command_budget()
    _, out, err = client.exec_command(cmd, timeout=timeout)
    stdout = out.read().decode(errors="replace")
    stderr = err.read().decode(errors="replace")
    return stdout, stderr, out.channel.recv_exit_status()


def main():
    t0 = time.time()
    client, sock = connect_ssh(t0)
    cmd = " ".join(sys.argv[1:]) or "whoami; hostname; date"
    try:
        stdout, stderr, code = run_command(client, cmd, sock=sock)
    except Exception:
        sock.close()
        if sock._budget_error is not None:
            # Paramiko may wrap the socket error; the budget
            # message is the one the user must see.
            raise SystemExit(BUDGET_ERROR)
        raise
    sys.stdout.write(stdout)
    sys.stderr.write(stderr)
    client.close()
    sock.close()
    print(f"[done in {time.time() - t0:.1f}s]", file=sys.stderr)
    raise SystemExit(code)


if __name__ == "__main__":
    main()
