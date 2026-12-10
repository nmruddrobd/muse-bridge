#!/usr/bin/env python3
"""Muse Bridge caller: SSH to the phone through the owner's Sheet.

Flow: request_connect (payload carries a session id) -> phone service
answers and bridges sshd bytes via Stream-tab chunks -> this script
speaks SSH (paramiko) over a chunk transport.

Usage: bridge_ssh.py [command...]   (default: whoami; hostname; date)
Reads URL+token from ../bridge-access.json (mode 600, never committed).
"""
import base64
import json
import os
import socket
import sys
import threading
import time
import urllib.request
import uuid

import paramiko

HERE = os.path.dirname(os.path.abspath(__file__))
CFG = json.load(open(os.path.join(HERE, "..", "bridge-access.json")))


def call(action, **kw):
    body = json.dumps({"token": CFG["token"], "action": action, **kw}).encode()
    req = urllib.request.Request(
        CFG["url"], data=body, headers={"Content-Type": "application/json"})
    last = None
    for attempt in range(4):
        try:
            with urllib.request.urlopen(req, timeout=40) as r:
                return json.loads(r.read().decode())
        except Exception as e:
            last = e
            time.sleep(3)
    raise last


class ChunkSocket:
    """Socket-like adapter paramiko can run over."""

    def __init__(self, session):
        self.session = session
        self.seq = 0
        self.after = 0
        self.buf = bytearray()
        self.closed = False
        self._closed = False
        self.lock = threading.Lock()
        self.poller = threading.Thread(target=self._poll, daemon=True)
        self.poller.start()
        self.send_queue = []
        self.sender = threading.Thread(target=self._sender, daemon=True)
        self.sender.start()

    def _poll(self):
        while not self.closed:
            try:
                res = call("get_chunks", session=self.session, after=self.after)
                for ch in res.get("chunks", []):
                    if ch["seq"] > self.after:
                        self.after = ch["seq"]
                        with self.lock:
                            self.buf += base64.b64decode(ch["data"])
            except Exception as e:
                print(f"[poll error] {e}", file=sys.stderr)
            time.sleep(0.9)

    def _sender(self):
        # Serialized, retrying sender: paramiko never blocks on the
        # script endpoint and chunk order is preserved.
        while not self.closed:
            item = None
            with self.lock:
                if self.send_queue:
                    item = self.send_queue.pop(0)
            if item is None:
                time.sleep(0.05)
                continue
            seq, data = item
            while not self.closed:
                try:
                    call("send_chunk", session=self.session, seq=seq,
                         data=base64.b64encode(data).decode())
                    break
                except Exception as e:
                    print(f"[send retry] {e}", file=sys.stderr)
                    time.sleep(2)

    def send(self, data):
        self.seq += 1
        with self.lock:
            self.send_queue.append((self.seq, bytes(data)))
        return len(data)

    def sendall(self, data):
        self.send(data)

    def recv(self, n):
        deadline = time.time() + 90
        while time.time() < deadline:
            with self.lock:
                if self.buf:
                    out = bytes(self.buf[:n])
                    del self.buf[:n]
                    return out
            if self.closed:
                return b""
            time.sleep(0.15)
        raise socket.timeout("bridge recv timeout")

    def settimeout(self, t):
        pass

    def gettimeout(self):
        return None

    def fileno(self):
        return -1

    def close(self):
        self.closed = True
        self._closed = True
        try:
            call("close_session", session=self.session)
        except Exception:
            pass


def main():
    cmd = " ".join(sys.argv[1:]) or "whoami; hostname; date; uname -a"
    session = uuid.uuid4().hex[:16]
    print(f"[bridge] requesting session {session} …", file=sys.stderr)
    res = call("request_connect",
               payload=json.dumps({"transport": "sheet-stream", "session": session}))
    if not res.get("ok"):
        sys.exit(f"request_connect failed: {res}")
    rid = res["request_id"]
    deadline = time.time() + 120
    while time.time() < deadline:
        st = call("get_request", request_id=rid)
        print(f"[bridge] status={st.get('status')}", file=sys.stderr)
        if st.get("status") == "answered":
            break
        if st.get("status") in ("expired", "ssh_asleep"):
            sys.exit(f"bridge not available: {st.get('status')}")
        time.sleep(1.5)
    else:
        sys.exit("timed out waiting for phone to answer (bridge ON?)")

    sock = ChunkSocket(session)
    transport = paramiko.Transport(sock)
    transport.banner_timeout = 90
    transport.auth_timeout = 90
    key = paramiko.Ed25519Key.from_private_key_file(
        os.path.expanduser("~/.ssh/id_ed25519"))
    print("[bridge] SSH handshake over sheet-stream …", file=sys.stderr)
    transport.connect(username="u0_a490", pkey=key)
    print("[bridge] SSH authenticated ✓", file=sys.stderr)
    # Batch mode: commands separated by ";;" run one after another in
    # the SAME session, so the slow session-open is paid only once.
    for one in [c.strip() for c in cmd.split(";;") if c.strip()]:
        t0 = time.time()
        chan = transport.open_session(timeout=60)
        chan.settimeout(120)
        chan.exec_command(one)
        out = b""
        while True:
            data = chan.recv(65536)
            if not data:
                break
            out += data
        err = b""
        while chan.recv_stderr_ready():
            err += chan.recv_stderr(65536)
        print(out.decode(errors="replace"), end="")
        if err:
            print(err.decode(errors="replace"), file=sys.stderr, end="")
        print(f"[bridge] exit={chan.recv_exit_status()} "
              f"({time.time() - t0:.1f}s) :: {one[:60]}", file=sys.stderr)
        chan.close()
    transport.close()
    sock.close()


if __name__ == "__main__":
    main()
