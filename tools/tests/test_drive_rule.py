#!/usr/bin/env python3
"""500 KB Drive-rule guard tests: watcher + bulk_push mock + fast_ssh
budget. Run with the caller venv (cryptography):
    caller-venv/bin/python tools/tests/test_drive_rule.py
No network, no phone: Firebase and Drive are fakes.
"""
import base64
import hashlib
import io
import json
import os
import pathlib
import shutil
import sys
import tempfile
import threading
import time
import types
import zipfile

TOOLS = pathlib.Path(__file__).resolve().parent.parent
sys.path.insert(0, str(TOOLS))
import bulk_push          # noqa: E402
import vmfiles            # noqa: E402

TOKEN = "test-token-123"
PASS = []


def check(name, cond):
    assert cond, name
    PASS.append(name)
    print(f"ok - {name}")


def expect_op_error(name, fn, code):
    try:
        fn()
    except vmfiles.OpError as exc:
        check(name, str(exc) == code)
        return
    raise AssertionError(f"{name}: expected OpError {code}")


# ------------------------------------------------------------- watcher --
def watcher_tests(root: pathlib.Path):
    w = vmfiles.Watcher({"fb_url": "https://x.firebaseio.com",
                         "token": TOKEN, "key": "k", "root": str(root)})
    (root / "small.txt").write_bytes(b"hello world")
    (root / "big.bin").write_bytes(b"x" * (500 * 1024 + 1))
    (root / "exact.bin").write_bytes(b"y" * (500 * 1024))

    # op_read: large refused, negative/huge length clamped
    expect_op_error("read >500KB refused",
                    lambda: w.op_read("big.bin", {"len": 10}),
                    "large_file_drive_lane")
    r = w.op_read("small.txt", {"len": -1})
    check("read len=-1 clamps to 1 byte",
          len(base64.b64decode(r["data_b64"])) == 1)
    r = w.op_read("small.txt", {"len": 10 ** 9})
    check("read huge len clamped, small file ok",
          base64.b64decode(r["data_b64"]) == b"hello world")
    r = w.op_read("exact.bin", {"len": 5})
    check("read exactly 500KB allowed", r["size"] == 500 * 1024)

    # download_chunk: same guards
    expect_op_error("download_chunk >500KB refused",
                    lambda: w.op_download_chunk("big.bin", {"len": 10}),
                    "large_file_drive_lane")
    r = w.op_download_chunk("small.txt", {"len": -100})
    check("download_chunk negative len clamps to 1",
          len(base64.b64decode(r["data_b64"])) == 1)
    r = w.op_download_chunk("exact.bin", {"len": 10 ** 9})
    check("download_chunk len clamped to 48KB cap",
          len(base64.b64decode(r["data_b64"])) == 49152)

    # upload_begin: declared size required
    expect_op_error("upload_begin missing size -> Drive lane",
                    lambda: w.op_upload_begin("a.txt", {}),
                    "unknown_size_drive_lane")
    expect_op_error("upload_begin negative size -> Drive lane",
                    lambda: w.op_upload_begin("a.txt", {"size": -1}),
                    "unknown_size_drive_lane")
    expect_op_error("upload_begin >500KB -> Drive lane",
                    lambda: w.op_upload_begin(
                        "a.txt", {"size": 500 * 1024 + 1}),
                    "large_file_drive_lane")
    begin = w.op_upload_begin("a.txt", {"size": 5})
    uid = begin["upload_id"]
    expect_op_error(
        "upload_chunk over per-chunk cap refused",
        lambda: w.op_upload_chunk("a.txt", {
            "upload_id": uid, "offset": 0,
            "data_b64": base64.b64encode(b"z" * 49153).decode()}),
        "chunk_too_large")
    expect_op_error(
        "upload_chunk beyond declared size refused",
        lambda: w.op_upload_chunk("a.txt", {
            "upload_id": uid, "offset": 4,
            "data_b64": base64.b64encode(b"zz").decode()}),
        "size_mismatch")
    w.op_upload_chunk("a.txt", {
        "upload_id": uid, "offset": 0,
        "data_b64": base64.b64encode(b"hello").decode()})
    out = w.op_upload_commit("a.txt", {"upload_id": uid})
    check("small upload roundtrip", out["size"] == 5
          and (root / "a.txt").read_bytes() == b"hello")

    # drive_upload_commit: size required (already Drive lane)
    expect_op_error("drive commit missing size refused",
                    lambda: w.op_drive_upload_commit(
                        "b.bin", {"transfer_id": "abcd1234",
                                  "chunks": "[]"}),
                    "unknown_size_drive_lane")

    # metadata byte budget + pagination flag
    many = root / "many"
    many.mkdir()
    for i in range(400):
        (many / (f"file-{i:04d}-" + "n" * 180 + ".txt")).write_bytes(b"1")
    res = w.op_list("many", {"limit": 500})
    wire = vmfiles.enc1_encrypt(
        TOKEN, json.dumps({"ok": True, "result": res}, separators=(",", ":")).encode())
    check("list metadata wire <= 256KB",
          len(wire) <= vmfiles.METADATA_WIRE_BUDGET)
    check("list next_offset present",
          res["next_offset"] == len(res["entries"]))
    # Depth-2 preload is the real budget risk: 20 subfolders x 200
    # long-named files must trim children, never blow the budget.
    tree = root / "tree"
    for d in range(20):
        sub = tree / f"sub-{d:02d}"
        sub.mkdir(parents=True)
        for i in range(200):
            (sub / (f"file-{i:04d}-" + "n" * 180 + ".txt")) \
                .write_bytes(b"1")
    tres = w.op_list("tree", {"limit": 100, "depth": 2})
    twire = vmfiles.enc1_encrypt(
        TOKEN, json.dumps({"ok": True, "result": tres}, separators=(",", ":")).encode())
    check("list preload wire <= 256KB + paginated flag",
          len(twire) <= vmfiles.METADATA_WIRE_BUDGET
          and tres["paginated"] is True
          and tres.get("children_truncated") is True)
    # Search with long paths paginates too.
    deep = root / ("d" * 200)
    deep.mkdir()
    for i in range(500):
        (deep / (f"file-{i:04d}-" + "n" * 180 + ".txt")).write_bytes(b"1")
    sres = w.op_search("d" * 200, {"query": "file-", "max": 500})
    swire = vmfiles.enc1_encrypt(
        TOKEN, json.dumps({"ok": True, "result": sres}, separators=(",", ":")).encode())
    check("search metadata wire <= 256KB + paginated",
          len(swire) <= vmfiles.METADATA_WIRE_BUDGET
          and sres["paginated"] is True)

    # print=silent on watcher Firebase writes, not on reads
    seen = []

    class FakeResp:
        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

        def read(self):
            return b"null"

    orig = vmfiles.urllib.request.urlopen
    vmfiles.urllib.request.urlopen = lambda req, timeout=0: (
        seen.append((req.get_method(), req.full_url)), FakeResp())[1]
    try:
        w._fb("PUT", "presence", "enc1:x")
        w._fb("DELETE", "req/abc")
        w._fb("GET", "req")
    finally:
        vmfiles.urllib.request.urlopen = orig
    check("watcher writes use print=silent",
          "print=silent" in seen[0][1] and "print=silent" in seen[1][1]
          and "print=silent" not in seen[2][1])
    return w


# ------------------------------------------------- watcher update check --
def make_zip(files: dict) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        for name, data in files.items():
            z.writestr(f"muse-bridge-setup/tools/{name}", data)
    return buf.getvalue()


def update_tests(root: pathlib.Path):
    install = root / "install"
    install.mkdir()
    (install / "vmfiles.py").write_text("# old watcher\n")
    (install / "fast_ssh.py").write_text("# old fast\n")
    w = vmfiles.Watcher({"fb_url": "https://x.firebaseio.com",
                         "token": TOKEN, "key": "k", "root": str(root)})
    w.install_dir = install
    import time as _t
    now = int(_t.time())

    zip_bytes = make_zip({"vmfiles.py": "# new watcher\n",
                          "fast_ssh.py": "# new fast\n",
                          "bulk_push.py": "# push\n",
                          "../evil.py": "# evil\n"})
    sha = hashlib.sha256(zip_bytes).hexdigest()
    restarted = []
    status = w.check_for_update(
        fetch_signal=lambda: {"zipSha256": sha, "ts": now},
        download=lambda url: zip_bytes,
        restart=lambda: restarted.append(True), ack=lambda: None)
    check("update: verified zip applied + restart",
          status == "updated_restart" and restarted == [True]
          and (install / "vmfiles.py").read_text() == "# new watcher\n"
          and (install / "bulk_push.py").exists()
          and not (root / "evil.py").exists())
    check("update: presence ack hash persisted",
          w.tools_sha256() == sha)

    downloads = []
    status = w.check_for_update(
        fetch_signal=lambda: {"zipSha256": sha, "ts": now},
        download=lambda url: downloads.append(url) or zip_bytes,
        restart=lambda: restarted.append(True), ack=lambda: None)
    check("update: current hash -> no download",
          status == "current" and downloads == [])

    bad_sha = "0" * 64
    status = w.check_for_update(
        fetch_signal=lambda: {"zipSha256": bad_sha, "ts": now},
        download=lambda url: zip_bytes,  # bytes do not match signal
        restart=lambda: restarted.append(True), ack=lambda: None)
    check("update: hash mismatch refused, files untouched",
          status == "refused_hash"
          and (install / "vmfiles.py").read_text() == "# new watcher\n"
          and w.tools_sha256() == sha)
    downloads.clear()
    status = w.check_for_update(
        fetch_signal=lambda: {"zipSha256": bad_sha, "ts": now},
        download=lambda url: downloads.append(url) or zip_bytes,
        restart=lambda: restarted.append(True), ack=lambda: None)
    check("update: refused sha not re-downloaded same day",
          status == "refused_hash" and downloads == [])

    status = w.check_for_update(
        fetch_signal=lambda: {"zipSha256": "a" * 64,
                              "ts": now - 30 * 86400},
        download=lambda url: zip_bytes,
        restart=lambda: restarted.append(True), ack=lambda: None)
    check("update: stale signal refused", status == "refused_stale")
    status = w.check_for_update(fetch_signal=lambda: None,
                                download=lambda url: zip_bytes,
                                restart=lambda: None, ack=lambda: None)
    check("update: no signal is a no-op", status == "no_signal")


# ------------------------------------------------------------ bulk_push --
class FakePhone:
    """App-side simulation of the flat push protocol."""

    def __init__(self, token, approve=True, provisional=False):
        self.token = token
        self.approve = approve
        self.provisional = provisional
        self.nodes = {}       # leaf -> enc1 value
        self.deleted = []
        self.request = None
        self.commit = None
        self.cancel = None
        self.uploaded = {}    # fileId -> enc2 bytes
        # Stale leftovers from a previous push: must be ignored.
        self.nodes["state"] = bulk_push.enc1_json(token, {
            "state": "denied", "transfer_id": "old-transfer"})
        self.nodes["done"] = bulk_push.enc1_json(token, {
            "ok": False, "final": True, "transfer_id": "old-transfer",
            "error": "old failure"})

    def fb(self, method, url, data=None):
        leaf = url.rsplit("/", 1)[1].replace(".json", "")
        if method == "PUT" and leaf == "request":
            self.request = bulk_push.dec1_json(self.token, data)
            nonce = self.request["nonce"]
            if self.approve:
                import math
                n = max(1, math.ceil(self.request["size"]
                                     / bulk_push.DRIVE_CHUNK_BYTES))
                self.nodes["state"] = bulk_push.enc1_json(self.token, {
                    "state": "waiting_commit", "transfer_id": nonce})
                self.nodes["urls"] = bulk_push.enc1_json(self.token, {
                    "transfer_id": nonce,
                    "chunk_size": bulk_push.DRIVE_CHUNK_BYTES,
                    "chunks": n,
                    "urls": [f"https://www.googleapis.com/upload/{i}"
                             for i in range(n)]})
            else:
                self.nodes["state"] = bulk_push.enc1_json(self.token, {
                    "state": "denied", "transfer_id": nonce})
            return None
        if method == "PUT" and leaf == "commit":
            body = bulk_push.dec1_json(self.token, data)
            if body.get("cancel"):
                self.cancel = body
                return None
            self.commit = body
            ok = True
            for idx, chunk in enumerate(self.commit["chunks"]):
                dec = io.BytesIO()
                bulk_push.enc2_decrypt_stream(
                    self.token, body["transfer_id"], idx,
                    io.BytesIO(self.uploaded[chunk["fileId"]]), dec)
                ok = ok and hashlib.sha256(
                    dec.getvalue()).hexdigest() == chunk["sha256"]
                ok = ok and len(dec.getvalue()) == chunk["bytes"]
            done = {"ok": ok, "transfer_id": body["transfer_id"]}
            if self.provisional:
                done.update({"final": False, "installing": True})
            else:
                done["final"] = True
            self.nodes["done"] = bulk_push.enc1_json(self.token, done)
            return None
        if method == "GET":
            return self.nodes.get(leaf)
        if method == "DELETE":
            self.deleted.append(url)
            self.nodes.clear()
            return None
        raise AssertionError(f"unexpected fb {method} {url}")

    def drive_put(self, url, enc_path):
        idx = url.rsplit("/", 1)[1]
        file_id = f"drive-file-{idx}"
        self.uploaded[file_id] = pathlib.Path(enc_path).read_bytes()
        return file_id


def bulk_push_tests(root: pathlib.Path):
    data = os.urandom(700_000)  # >500 KB, one 32 MB chunk
    src = root / "movie.bin"
    src.write_bytes(data)
    path, name, size, route, cleanup = bulk_push.measure_source(
        str(src), "")
    check("bulk_push size-check route >500KB Drive",
          size == len(data) and "Drive" in route and cleanup is None)
    phone = FakePhone(TOKEN)
    logs = []
    push_id = bulk_push.push_file(
        "https://x.firebaseio.com", TOKEN, path, name, size,
        kind="file", target="/sdcard/Download/movie.bin",
        fb=phone.fb, drive_put=phone.drive_put,
        poll_interval=0.01, log=lambda *a, **k: logs.append(a))
    req = phone.request
    check("bulk_push request fields",
          req["name"] == "movie.bin" and req["size"] == len(data)
          and req["sha256"] == hashlib.sha256(data).hexdigest()
          and req["kind"] == "file"
          and req["target"] == "/sdcard/Download/movie.bin"
          and req["ts"] and set(req) == {"name", "size", "sha256",
                                         "kind", "target", "nonce",
                                         "ts"})
    check("bulk_push commit carries Drive fileId + chunk sha",
          phone.commit["chunks"][0]["fileId"] == "drive-file-0"
          and phone.commit["chunks"][0]["bytes"] == len(data))
    check("bulk_push node deleted after done, nonce=transfer id",
          len(phone.deleted) == 1 and phone.deleted[0].endswith("/push.json")
          and push_id == req["nonce"]
          and phone.commit["transfer_id"] == req["nonce"])

    # unknown size: stdin spool + measure, still Drive
    path, name, size, route, cleanup = bulk_push.measure_source(
        "-", "stream.apk", stdin_buffer=io.BytesIO(b"a" * 12345))
    check("bulk_push unknown size spooled + measured",
          size == 12345 and "unknown" in route and cleanup is not None)
    cleanup.unlink(missing_ok=True)

    # denied: calm cancel signal, node cleaned, no upload attempted
    phone = FakePhone(TOKEN, approve=False)
    try:
        bulk_push.push_file(
            "https://x.firebaseio.com", TOKEN, src, "movie.bin",
            len(data), fb=phone.fb, drive_put=phone.drive_put,
            poll_interval=0.01, log=lambda *a, **k: None)
        raise AssertionError("denied push should cancel calmly")
    except bulk_push.PushCancelled:
        check("bulk_push denied -> calm cancel + cancel sent",
              phone.cancel is not None
              and phone.cancel["cancel"] is True
              and phone.uploaded == {})

    # provisional done (APK self-update) counts as success
    phone = FakePhone(TOKEN, provisional=True)
    logs = []
    bulk_push.push_file(
        "https://x.firebaseio.com", TOKEN, src, "app.apk",
        len(data), kind="apk", fb=phone.fb,
        drive_put=phone.drive_put, poll_interval=0.01,
        log=lambda *a, **k: logs.append(a[0] if a else ""))
    check("bulk_push provisional done = success pending version",
          any("provisional" in line for line in logs))

    # print=silent on bulk_push Firebase writes
    seen = []

    class FakeResp:
        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

        def read(self):
            return b""

    orig = bulk_push.urllib.request.urlopen
    bulk_push.urllib.request.urlopen = lambda req, timeout=0: (
        seen.append(req.full_url), FakeResp())[1]
    try:
        bulk_push.fb_request("PUT", "https://x.firebaseio.com/a.json",
                             "enc1:x")
        bulk_push.fb_request("GET", "https://x.firebaseio.com/a.json")
    finally:
        bulk_push.urllib.request.urlopen = orig
    check("bulk_push writes use print=silent",
          "print=silent" in seen[0] and "print=silent" not in seen[1])


# ------------------------------------------------------------- fast_ssh --
def fast_ssh_tests(root: pathlib.Path):
    # fast_ssh loads bridge-access.json at import and needs paramiko;
    # stage a copy with a dummy access file + stub paramiko.
    stage = root / "stage"
    (stage / "tools").mkdir(parents=True)
    shutil.copy(TOOLS / "fast_ssh.py", stage / "tools" / "fast_ssh.py")
    (stage / "bridge-access.json").write_text(json.dumps(
        {"url": "https://script.google.com/macros/s/x/exec",
         "token": TOKEN, "ssh_user": "u0_a1"}))
    stub = types.ModuleType("paramiko")
    stub.SSHClient = object
    stub.MissingHostKeyPolicy = object
    stub.SSHException = Exception
    sys.modules.setdefault("paramiko", stub)
    sys.path.insert(0, str(stage / "tools"))
    import fast_ssh

    sent = []
    fast_ssh.http = lambda method, url, data=None: sent.append(
        (method, url)) or None
    sock = fast_ssh.FastSocket.__new__(fast_ssh.FastSocket)
    import threading
    sock.base = "https://x.firebaseio.com/s/space/sess"
    sock.seq = sock.pseq = sock.pruned_pseq = 0
    sock._pruning = False
    sock.buf = bytearray()
    sock.pending = {}
    sock.lock = threading.Lock()
    sock.alive = True
    sock.timeout = None
    sock._closed = False
    sock.session_bytes = sock.command_bytes = 0
    sock._warned_session = sock._warned_command = False
    sock._budget_error = None

    sock.sendall(b"a" * (400 * 1024))
    check("fast_ssh warn zone still sends", sock.seq == 1)
    try:
        sock.sendall(b"b" * (101 * 1024))
        raise AssertionError("over-budget send should raise")
    except fast_ssh.BudgetExceeded as exc:
        check("fast_ssh >500KB send aborted before Firebase write",
              "Drive" in str(exc) and sock.seq == 1
              and any("closed" in u for _m, u in sent))

    # receive side: chunk that crosses the cap is not delivered
    sock2 = fast_ssh.FastSocket.__new__(fast_ssh.FastSocket)
    sock2.__dict__.update(sock.__dict__)
    sock2.buf = bytearray()
    sock2.pending = {}
    sock2.lock = threading.Lock()
    sock2.pseq = 0
    sock2.session_bytes = sock2.command_bytes = 0
    sock2._budget_error = None
    sock2._closed = False
    sock2.alive = True
    sock2._deliver(1, fast_ssh.encrypt(b"c" * (500 * 1024)))
    check("fast_ssh exactly 500KB received ok",
          len(sock2.buf) == 500 * 1024)
    sock2._deliver(2, fast_ssh.encrypt(b"d"))
    check("fast_ssh receive past cap not delivered + error set",
          len(sock2.buf) == 500 * 1024
          and sock2._budget_error is not None)
    sock2.buf.clear()
    try:
        sock2.recv(1)
        raise AssertionError("recv should raise budget error")
    except fast_ssh.BudgetExceeded:
        check("fast_ssh recv raises BudgetExceeded", True)

    # per-command reset keeps session count
    sock2.session_bytes = 123
    sock2.command_bytes = 456
    sock2.reset_command_budget()
    check("fast_ssh command budget reset, session kept",
          sock2.command_bytes == 0 and sock2.session_bytes == 123)

    # print=silent in http() URL building (inspect via connection stub)
    urls = []

    class Conn:
        def request(self, method, path, body=None, headers=None):
            urls.append(path)

        def getresponse(self):
            class R:
                status = 200

                def read(self):
                    return b"null"
            return R()

        def close(self):
            pass

    fast_ssh._tls.conns = {"x.firebaseio.com": Conn()}
    # restore real http (was stubbed above for FastSocket)
    import importlib
    importlib.reload(fast_ssh)
    fast_ssh._tls.conns = {"x.firebaseio.com": Conn()}
    fast_ssh.http("PUT", "https://x.firebaseio.com/s/a/c/1.json", "enc1:x")
    fast_ssh.http("GET", "https://x.firebaseio.com/s/a/c/1.json")
    check("fast_ssh writes use print=silent, reads do not",
          "print=silent" in urls[0] and "print=silent" not in urls[1])


# ---------------------------------------------------------- heartbeat --
def heartbeat_tests(root: pathlib.Path):
    w = vmfiles.Watcher({"fb_url": "https://x.firebaseio.com",
                         "token": TOKEN, "key": "k", "root": str(root)})
    calls = []
    w._fb = lambda method, node, value=None, timeout=30, attempts=4: \
        calls.append((method, node, timeout, attempts))
    w.heartbeat()
    check("heartbeat uses short bounded timeout/retry budget",
          calls == [("PUT", "presence", vmfiles.HEARTBEAT_TIMEOUT_SEC,
                     vmfiles.HEARTBEAT_ATTEMPTS)]
          and w._heartbeat_attempt_started == 0.0
          and w._heartbeat_last_ok > 0)

    # A wedged attempt is a watchdog restart, then cooldown applies.
    now = time.monotonic()
    w._heartbeat_attempt_started = now - vmfiles.HEARTBEAT_STUCK_SEC - 1
    w._heartbeat_last_ok = now
    check("watchdog: stuck heartbeat attempt restarts",
          w._watchdog_restart_due(now) == "heartbeat_stuck")
    check("watchdog: restart cooldown prevents tight loop",
          w._watchdog_restart_due(now) == "")

    # Long-stale success also restarts (fresh watcher/state).
    w2 = vmfiles.Watcher({"fb_url": "https://x.firebaseio.com",
                          "token": TOKEN, "key": "k", "root": str(root)})
    w2.state_dir = root / "workspace" / "vmfiles2"
    w2._heartbeat_last_ok = now - vmfiles.HEARTBEAT_STALE_SEC - 1
    check("watchdog: stale heartbeat restarts",
          w2._watchdog_restart_due(now) == "heartbeat_stale")

    # Heartbeat loop survives exceptions and keeps beating.
    beats = []
    def flaky():
        beats.append(1)
        if len(beats) < 3:
            raise RuntimeError("network down")
    w3 = vmfiles.Watcher({"fb_url": "https://x.firebaseio.com",
                          "token": TOKEN, "key": "k", "root": str(root)})
    w3.heartbeat = flaky
    orig_sec = vmfiles.HEARTBEAT_SEC
    vmfiles.HEARTBEAT_SEC = 0.01
    try:
        t = threading.Thread(target=w3._heartbeat_loop, daemon=True)
        t.start()
        deadline = time.time() + 2
        while len(beats) < 3 and time.time() < deadline:
            time.sleep(0.01)
    finally:
        vmfiles.HEARTBEAT_SEC = orig_sec
    check("heartbeat loop never dies on exception", len(beats) >= 3)


def main():
    with tempfile.TemporaryDirectory() as tmp:
        root = pathlib.Path(tmp)
        (root / "workspace").mkdir()
        watcher_tests(root)
        update_tests(root)
        heartbeat_tests(root)
        bulk_push_tests(root)
        fast_ssh_tests(root)
    print(f"\nALL {len(PASS)} DRIVE-RULE TESTS PASSED")


if __name__ == "__main__":
    main()
