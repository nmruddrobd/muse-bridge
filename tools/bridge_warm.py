#!/usr/bin/env python3
"""Warm Muse Bridge SSH session daemon + CLI.

This daemon keeps one authenticated SSH session alive with one
persistent shell channel on it. Repeat commands are written to
that shell with an end marker, so they cost one Firebase round
trip instead of a fresh channel open/exec/close sequence (each
round trip carries the phone's ~400ms chunk-PUT latency).
Stderr is merged into stdout. Any shell failure falls back to
a fresh exec channel on a reconnected session. SSH keepalives
every 20s keep the phone app's 90s session inactivity timeout
from closing the session.

Usage (with the caller venv python, which has paramiko):
  bridge_warm.py 'whoami; date'   # starts daemon if needed
  bridge_warm.py --stop           # close session and daemon

Local Unix socket only, in a 0700 directory; no network listener.
The daemon exits after 30 minutes idle.
"""
import json, os, re, socket, subprocess, sys, threading, time, uuid

import fast_ssh

CACHE = os.path.expanduser("~/.cache/muse-bridge")
SOCK_PATH = os.path.join(CACHE, "warm.sock")
LOG_PATH = os.path.join(CACHE, "warm.log")
IDLE_S = 1800


def _send(sock, obj):
    sock.sendall((json.dumps(obj) + "\n").encode())


def _recv(sock):
    buf = b""
    while not buf.endswith(b"\n"):
        part = sock.recv(65536)
        if not part:
            break
        buf += part
    return json.loads(buf.decode()) if buf.strip() else {}


class Warm:
    def __init__(self):
        self.client = None
        self.sock = None
        self.shell = None
        self.lock = threading.Lock()
        self.last_used = time.time()

    def ensure(self):
        transport = self.client.get_transport() if self.client else None
        if transport is not None and transport.is_active() and \
                self.shell is not None and not self.shell.closed:
            return False  # warm
        self.close()
        self.client, self.sock = fast_ssh.connect_ssh()
        transport = self.client.get_transport()
        if transport is not None:
            transport.set_keepalive(20)
        # One persistent shell channel (no PTY: no echo, no
        # prompt). Commands run in it with an end marker.
        self.shell = transport.open_session()
        self.shell.exec_command("sh")
        return True  # cold connect happened

    def close(self):
        for obj in (self.shell, self.client, self.sock):
            try:
                if obj is not None:
                    obj.close()
            except Exception:
                pass
        self.shell = self.client = self.sock = None

    def _run_shell(self, cmd, timeout):
        marker = f"__MB_DONE_{uuid.uuid4().hex[:12]}__"
        payload = ("{ " + cmd + "\n} 2>&1\n"
                   f"echo {marker}$?\n")
        self.shell.sendall(payload.encode())
        pattern = re.compile(
            rb"(?:^|\n)" + marker.encode() + rb"(\d+)\r?\n")
        buf = b""
        deadline = time.time() + timeout
        while time.time() < deadline:
            if self.shell.recv_ready():
                data = self.shell.recv(65536)
                if not data:
                    raise IOError("shell channel closed")
                buf += data
                match = pattern.search(buf)
                if match:
                    out = buf[:match.start()]
                    if out and not out.endswith(b"\n"):
                        out += b"\n"
                    return (out.decode(errors="replace"), "",
                            int(match.group(1)))
            elif self.shell.closed:
                raise IOError("shell channel closed")
            else:
                time.sleep(0.01)
        raise TimeoutError(f"warm shell timeout after {timeout}s")

    def run(self, cmd, timeout=120):
        with self.lock:
            t0 = time.time()
            cold = self.ensure()
            try:
                if "__MB_DONE_" in cmd:
                    raise ValueError("marker collision")
                out, err, code = self._run_shell(cmd, timeout)
            except Exception:
                # Shell/session died or timed out: reconnect once
                # and run on a fresh exec channel. A timed-out
                # command is not retried (it may have run).
                timed_out = sys.exc_info()[0] is TimeoutError
                self.close()
                cold = self.ensure()
                if timed_out:
                    out, err, code = "", "warm shell timeout", 124
                else:
                    out, err, code = fast_ssh.run_command(
                        self.client, cmd, timeout=timeout)
            self.last_used = time.time()
            return {"out": out, "err": err, "code": code,
                    "cold": cold,
                    "ms": int((time.time() - t0) * 1000)}


def serve():
    os.makedirs(CACHE, mode=0o700, exist_ok=True)
    os.chmod(CACHE, 0o700)
    if os.path.exists(SOCK_PATH):
        try:
            if ask({"ping": True}).get("ok"):
                return  # another daemon is already serving
        except Exception:
            pass
        try:
            os.unlink(SOCK_PATH)  # stale socket file
        except OSError:
            pass
    server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    server.bind(SOCK_PATH)
    os.chmod(SOCK_PATH, 0o600)
    server.listen(8)
    server.settimeout(30)
    warm = Warm()
    try:
        while time.time() - warm.last_used < IDLE_S:
            try:
                conn, _ = server.accept()
            except socket.timeout:
                continue
            with conn:
                try:
                    req = _recv(conn)
                    if req.get("ping"):
                        _send(conn, {"ok": True})
                        continue
                    if req.get("stop"):
                        _send(conn, {"out": "", "err": "", "code": 0,
                                     "cold": False, "ms": 0})
                        break
                    _send(conn, warm.run(req.get("cmd", ""),
                                         req.get("timeout", 120)))
                except Exception as e:
                    try:
                        _send(conn, {"out": "",
                                     "err": f"warm daemon: {e}",
                                     "code": 1, "cold": False,
                                     "ms": 0})
                    except Exception:
                        pass
    finally:
        warm.close()
        server.close()
        try:
            os.unlink(SOCK_PATH)
        except OSError:
            pass


def ask(req):
    sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    sock.settimeout(180)
    sock.connect(SOCK_PATH)
    with sock:
        _send(sock, req)
        return _recv(sock)


def ensure_daemon():
    try:
        # A bare connect/close probe used to be read by the
        # daemon as an empty command, queueing real work behind
        # it. Ping properly instead.
        if ask({"ping": True}).get("ok"):
            return
    except Exception:
        pass
    os.makedirs(CACHE, mode=0o700, exist_ok=True)
    log = open(LOG_PATH, "ab")
    subprocess.Popen([sys.executable, os.path.abspath(__file__),
                      "--serve"],
                     stdout=log, stderr=log, start_new_session=True)
    deadline = time.time() + 10
    while time.time() < deadline:
        if os.path.exists(SOCK_PATH):
            return
        time.sleep(0.1)
    raise SystemExit("warm daemon did not start; see " + LOG_PATH)


def main():
    if sys.argv[1:] == ["--serve"]:
        serve()
        return
    ensure_daemon()
    if sys.argv[1:] == ["--stop"]:
        ask({"stop": True})
        print("[warm session stopped]", file=sys.stderr)
        return
    cmd = " ".join(sys.argv[1:]) or "whoami; hostname; date"
    t0 = time.time()
    result = ask({"cmd": cmd})
    sys.stdout.write(result.get("out", ""))
    sys.stderr.write(result.get("err", ""))
    kind = "cold" if result.get("cold") else "warm"
    print(f"[{kind} command in {time.time() - t0:.1f}s]",
          file=sys.stderr)
    raise SystemExit(result.get("code", 1))


if __name__ == "__main__":
    main()
