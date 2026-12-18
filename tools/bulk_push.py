#!/usr/bin/env python3
"""Muse Bridge — bulk file pusher (VM/caller -> phone, Drive lane).

Mirror of bulk_pull.py for the other direction. The 500 KB law
(owner rule): any transfer over 500 KB, or of unknown size, in any
feature, travels via Google Drive; Firebase carries only small
enc1 metadata. This tool therefore always pushes file bytes through
Drive (even a known-small file may use it — simpler, one lane), and
there is NO SSH/SFTP/Firebase-chunk fallback at any point: every
failure is a clear error naming the step.

Size check first: a regular file is stat-measured before anything
moves; stdin / pipes / non-regular files are spooled to a local temp
file and measured there (unknown size routes to Drive, never to a
guess). If the file changes size while hashing, the push stops.

Protocol (exactly as implemented app-side; one push at a time,
flat nodes, every payload an enc1 JSON string, writes print=silent):

    space = sha256(token)
    s/<space>/push/request.json  caller -> app:
        {name, size, sha256, kind: "file"|"apk", target, nonce, ts}
        nonce is the transfer id ([A-Za-z0-9_-]{8,64}); ts epoch
        seconds, app rejects stale >1h.
    s/<space>/push/state.json    app -> caller:
        {state: "pending"|"pending_busy"|"cancelled"|"waiting_commit"|
         "downloading"|"writing"|"installing"|"done"|"failed",
         transfer_id, ...}
    s/<space>/push/urls.json     app -> caller:
        {transfer_id, chunk_size: 33554432, chunks,
         urls: [<Drive resumable upload URL per chunk>]}
    caller PUTs each chunk to its resumable URL in 8 MB slices.
    A chunk is 32 MB of plain bytes encrypted as enc2 (the exact
    bulk/vmfiles format: magic "enc2", 1 MB AES-GCM frames, AAD
    "<nonce>:<chunk_idx>:<frame_idx>", key SHA-256 of
    "muse-bridge-enc-v1:" + token). The final PUT response JSON
    carries the Drive file id.
    s/<space>/push/commit.json   caller -> app:
        {transfer_id, chunks: [{fileId, sha256, bytes}]}
        (sha256/bytes of the plain chunk bytes), or on failure
        before commit: {transfer_id, cancel: true}
    s/<space>/push/done.json     app -> caller:
        {ok, final, transfer_id, ..., error?}
        APK self-update writes a provisional {ok: true,
        final: false, installing: true} before installing (the
        process may die); that counts as success pending version
        confirmation by the caller.
    caller DELETEs s/<space>/push.json after a final/provisional
    done. Stale nodes from a previous push are ignored by matching
    transfer_id == nonce.

The app approves per its existing bulk auto-approve behaviour,
mints the resumable URLs (owner-only drive_init; the caller holds
no Drive credentials), downloads the chunks, verifies chunk and
whole SHA-256 (plus signing certificate for kind=apk), writes the
file to target (quarantine-backup on overwrite) or installs the
APK, deletes the Drive chunks, and writes done.json.

Usage:
    bulk_push.py --file PATH [--kind file|apk] [--target PATH]
    bulk_push.py --file - --name NAME   (stdin, spooled + measured)
Reads bridge-access.json like bulk_pull.py (--access, else
./bridge-access.json, else ../bridge-access.json next to tools/).
Only external dependency: cryptography (same as bulk_pull.py).
"""
import argparse
import base64
import hashlib
import json
import os
import pathlib
import re
import struct
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

# Owner rule: >500 KB (or unknown) is a large file -> Drive lane.
FIREBASE_FILE_CAP = 500 * 1024
DRIVE_CHUNK_BYTES = 32 * 1024 * 1024   # plain bytes per Drive chunk
DRIVE_MAX_CHUNKS = 128                 # 4 GB ceiling per transfer
PUT_SLICE_BYTES = 8 * 1024 * 1024      # resumable PUT slice size
ENC2_MAGIC = b"enc2"
ENC2_FRAME_SIZE = 1024 * 1024

_SCRIPT_RE = re.compile(
    r"^https://script\.google\.com/macros/s/[A-Za-z0-9_-]+/exec$")
_FB_RE = re.compile(
    r"^https://[a-z0-9-]+(-default-rtdb)?\."
    r"(firebaseio\.com|[a-z0-9-]+\.firebasedatabase\.app)$")


class PushError(RuntimeError):
    """A push step failed; message names the step. No fallback."""


EXIT_CANCELLED = 3


class PushCancelled(Exception):
    """The user denied/cancelled on the phone: calm, not an error."""


# ---------------------------------------------------------------- enc1 --
# Copied exactly from bulk_pull.py so app/caller envelopes match.
def derive_key(token: str) -> bytes:
    return hashlib.sha256(f"muse-bridge-enc-v1:{token}".encode("utf-8")).digest()


def enc1_encrypt(token: str, plain: bytes) -> str:
    iv = os.urandom(12)
    ct = AESGCM(derive_key(token)).encrypt(iv, plain, None)
    return "enc1:" + base64.b64encode(iv + ct).decode("ascii")


def enc1_decrypt(token: str, value: str) -> bytes:
    if not isinstance(value, str) or not value.startswith("enc1:"):
        raise ValueError("Expected enc1: encrypted payload")
    raw = base64.b64decode(value[5:])
    iv, ct = raw[:12], raw[12:]
    return AESGCM(derive_key(token)).decrypt(iv, ct, None)


def enc1_json(token: str, obj) -> str:
    return enc1_encrypt(token, json.dumps(obj).encode("utf-8"))


def dec1_json(token: str, value):
    return json.loads(enc1_decrypt(token, value).decode("utf-8"))


# ---------------------------------------------------------------- enc2 --
# Copied exactly from bulk_pull.py / vmfiles.py (the existing Drive
# bulk lane) so the app decrypts push chunks with the same code.
def enc2_encrypt_stream(token, transfer_id, chunk_idx, src, dst,
                        frame_size=ENC2_FRAME_SIZE):
    aes = AESGCM(derive_key(token))
    dst.write(ENC2_MAGIC)
    written = 4
    frame_idx = 0
    while True:
        plain = src.read(frame_size)
        if not plain:
            break
        iv = os.urandom(12)
        aad = f"{transfer_id}:{chunk_idx}:{frame_idx}".encode("utf-8")
        ct = aes.encrypt(iv, plain, aad)
        frame_len = 12 + len(ct)
        dst.write(struct.pack(">I", frame_len))
        dst.write(iv)
        dst.write(ct)
        written += 4 + frame_len
        frame_idx += 1
    dst.write(struct.pack(">I", 0))
    dst.flush()
    return written + 4


def _read_exact(stream, n):
    parts, rem = [], n
    while rem > 0:
        chunk = stream.read(rem)
        if not chunk:
            break
        parts.append(chunk)
        rem -= len(chunk)
    return b"".join(parts)


def enc2_decrypt_stream(token, transfer_id, chunk_idx, src, dst):
    aes = AESGCM(derive_key(token))
    if src.read(4) != ENC2_MAGIC:
        raise ValueError("Not an enc2 stream")
    total_plain = 0
    frame_idx = 0
    while True:
        hdr = _read_exact(src, 4)
        if len(hdr) < 4:
            raise EOFError(f"Truncated enc2 stream at frame {frame_idx}")
        (frame_len,) = struct.unpack(">I", hdr)
        if frame_len == 0:
            break
        if frame_len < 28 or frame_len > 2 * 1024 * 1024:
            raise ValueError(f"Invalid enc2 frame length: {frame_len}")
        payload = _read_exact(src, frame_len)
        if len(payload) < frame_len:
            raise EOFError(f"Truncated enc2 frame payload at frame {frame_idx}")
        iv, ct = payload[:12], payload[12:]
        aad = f"{transfer_id}:{chunk_idx}:{frame_idx}".encode("utf-8")
        plain = aes.decrypt(iv, ct, aad)
        dst.write(plain)
        total_plain += len(plain)
        frame_idx += 1
    dst.flush()
    return total_plain


# ------------------------------------------------------------- firebase --
def fb_request(method: str, url: str, data=None, timeout: int = 15,
               max_retries: int = 6):
    if method in ("PUT", "PATCH", "DELETE"):
        # print=silent: no RTDB echo of the written value (the echo
        # counts as download quota and roughly doubles write cost).
        url += ("&" if "?" in url else "?") + "print=silent"
    body = None if data is None else json.dumps(data).encode("utf-8")
    for attempt in range(max_retries):
        req = urllib.request.Request(url, data=body, method=method)
        if body is not None:
            req.add_header("Content-Type", "application/json")
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                raw = resp.read().decode("utf-8")
                return json.loads(raw) if raw and raw != "null" else None
        except urllib.error.HTTPError as e:
            if e.code in (408, 429, 500, 502, 503, 504) \
                    and attempt + 1 < max_retries:
                time.sleep(min(15.0, 0.5 * (2 ** attempt)))
                continue
            raise
        except Exception:
            if attempt + 1 < max_retries:
                time.sleep(min(15.0, 0.5 * (2 ** attempt)))
                continue
            raise


# ---------------------------------------------------------------- drive --
def validate_upload_url(url: str) -> str:
    parsed = urllib.parse.urlparse(url)
    host = (parsed.hostname or "").lower()
    if parsed.scheme != "https" or not (
            host == "googleapis.com" or host.endswith(".googleapis.com")
            or host == "drive.google.com"):
        raise PushError(f"app returned a non-Drive upload URL: {host or url}")
    return url


def drive_put_resumable(upload_url: str, enc_path) -> str:
    """PUT an enc2 chunk file to a Drive resumable session URL in
    8 MB slices (same as the watcher / DriveClient.kt). The final
    200/201 response JSON carries the Drive file id; return it."""
    total = pathlib.Path(enc_path).stat().st_size
    offset = 0
    with open(enc_path, "rb") as fh:
        while offset < total:
            fh.seek(offset)
            buf = fh.read(min(PUT_SLICE_BYTES, total - offset))
            last = None
            for attempt in range(5):
                req = urllib.request.Request(
                    upload_url, data=buf, method="PUT",
                    headers={
                        "Content-Type": "application/octet-stream",
                        "Content-Range":
                            f"bytes {offset}-{offset + len(buf) - 1}/{total}",
                    })
                try:
                    with urllib.request.urlopen(req, timeout=120) as resp:
                        code, body, headers = resp.status, resp.read(), resp.headers
                    break
                except urllib.error.HTTPError as exc:
                    code, body, headers = exc.code, exc.read(), exc.headers
                    if code in (200, 201, 308):
                        break
                    last = exc
                except Exception as exc:
                    last = exc
                    code = 0
                if attempt == 4:
                    raise PushError(
                        f"Drive chunk upload failed: {last}") from last
                time.sleep(min(15, 2 ** attempt))
            if code in (200, 201):
                file_id = json.loads(body or b"{}").get("id") or ""
                if not file_id:
                    raise PushError(
                        "Drive chunk upload finished without a file id")
                return file_id
            if code != 308:
                raise PushError(f"Drive chunk upload failed: HTTP {code}")
            rng = headers.get("Range") or ""
            offset = int(rng.rsplit("-", 1)[1]) + 1 if "-" in rng \
                else offset + len(buf)
    raise PushError("Drive chunk upload failed: no final response")


# ------------------------------------------------------------ size first --
def sha256_file(path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            b = f.read(1024 * 1024)
            if not b:
                break
            h.update(b)
    return h.hexdigest()


def measure_source(file_arg: str, name_arg: str, stdin_buffer=None):
    """Size check first. Returns (path, name, size, route_note,
    cleanup_path_or_None). Unknown size (stdin/pipe/non-regular)
    spools to a local temp file and measures it — Drive either way.
    """
    if file_arg == "-":
        name = pathlib.Path(name_arg or "push.bin").name
        tmp = tempfile.NamedTemporaryFile(
            prefix="bulk-push-", delete=False)
        try:
            src = stdin_buffer if stdin_buffer is not None else sys.stdin.buffer
            while True:
                buf = src.read(1024 * 1024)
                if not buf:
                    break
                tmp.write(buf)
        finally:
            tmp.close()
        size = pathlib.Path(tmp.name).stat().st_size
        return (pathlib.Path(tmp.name), name, size,
                "unknown size (stream) -> spooled + measured -> Drive push",
                pathlib.Path(tmp.name))
    path = pathlib.Path(file_arg).expanduser()
    try:
        st = path.stat()
    except OSError as exc:
        raise PushError(f"cannot stat {path}: {exc}") from exc
    if not path.is_file():
        # FIFO/device/socket: size unknowable without reading.
        tmp = tempfile.NamedTemporaryFile(
            prefix="bulk-push-", delete=False)
        try:
            with open(path, "rb") as src:
                while True:
                    buf = src.read(1024 * 1024)
                    if not buf:
                        break
                    tmp.write(buf)
        finally:
            tmp.close()
        size = pathlib.Path(tmp.name).stat().st_size
        return (pathlib.Path(tmp.name),
                pathlib.Path(name_arg or path.name).name, size,
                "unknown size (non-regular file) -> spooled + "
                "measured -> Drive push", pathlib.Path(tmp.name))
    size = st.st_size
    if size > FIREBASE_FILE_CAP:
        route = f"{size} bytes > 500 KB -> Drive push"
    else:
        route = (f"{size} bytes <= 500 KB -> Drive push "
                 "(small files may use Firebase, push lane is fine)")
    return path, pathlib.Path(name_arg or path.name).name, size, route, None


# ----------------------------------------------------------------- push --
def push_file(fb_url: str, token: str, path, name: str, size: int,
              kind: str = "file", target: str = "",
              fb=fb_request, drive_put=drive_put_resumable,
              approve_timeout: float = 600, done_timeout: float = 1800,
              poll_interval: float = 1.5, push_id: str = "",
              log=print) -> str:
    """Push one measured local file to the phone via Drive.

    fb/drive_put are injectable for the mock test. Returns the
    transfer id (the request nonce). Raises PushError naming the
    failed step; never falls back to SSH/Firebase chunks.
    """
    path = pathlib.Path(path)
    if kind not in ("file", "apk"):
        raise PushError(f"unknown kind {kind!r} (file|apk)")
    if path.stat().st_size != size:
        raise PushError("file changed size since it was measured; "
                        "re-run so the size check is honest")
    whole_sha = sha256_file(path)
    if path.stat().st_size != size:
        raise PushError("file changed size while hashing; re-run")
    total_chunks = max(1, (size + DRIVE_CHUNK_BYTES - 1)
                       // DRIVE_CHUNK_BYTES)
    if total_chunks > DRIVE_MAX_CHUNKS:
        raise PushError(f"file needs {total_chunks} Drive chunks; "
                        f"ceiling is {DRIVE_MAX_CHUNKS} (4 GB)")
    # nonce is the transfer id and the enc2 AAD prefix.
    nonce = push_id or uuid.uuid4().hex
    if not re.fullmatch(r"[A-Za-z0-9_-]{8,64}", nonce):
        raise PushError("transfer id must match [A-Za-z0-9_-]{8,64}")
    space = hashlib.sha256(token.encode("utf-8")).hexdigest()
    base = f"{fb_url.rstrip('/')}/s/{space}/push"
    committed = False
    provisional = False
    try:
        request = {
            "name": name, "size": size, "sha256": whole_sha,
            "kind": kind, "target": target or "",
            "nonce": nonce, "ts": int(time.time()),
        }
        fb("PUT", f"{base}/request.json", enc1_json(token, request))
        log(f"push {nonce}: {name} ({size} bytes, {kind}, "
            f"{total_chunks} Drive chunk(s)); waiting for the phone "
            "to approve and mint Drive URLs", flush=True)

        # Approval + URLs: poll both. Flat nodes can hold a previous
        # push's leftovers, so only transfer_id == nonce counts.
        # The app rejects a request older than 1h, so cap the wait.
        deadline = time.time() + min(approve_timeout, 3500)
        delay = poll_interval
        urls = None
        while urls is None:
            raw_state = fb("GET", f"{base}/state.json")
            if raw_state:
                state = dec1_json(token, raw_state)
                if state.get("transfer_id") == nonce and \
                        state.get("state") in ("denied", "cancelled"):
                    raise PushCancelled()
                if state.get("transfer_id") == nonce and \
                        state.get("state") == "failed":
                    raise PushError(
                        "phone failed the push"
                        + (f": {state['error']}" if state.get("error")
                           else ""))
            raw_urls = fb("GET", f"{base}/urls.json")
            if raw_urls:
                got = dec1_json(token, raw_urls)
                if got.get("transfer_id") == nonce:
                    if int(got.get("chunk_size") or 0) != \
                            DRIVE_CHUNK_BYTES:
                        raise PushError(
                            "phone minted URLs with an unexpected "
                            f"chunk_size {got.get('chunk_size')}")
                    url_list = got.get("urls") or []
                    if len(url_list) >= total_chunks:
                        urls = [validate_upload_url(u)
                                for u in url_list[:total_chunks]]
                        break
            if time.time() >= deadline:
                raise PushError(
                    "timed out waiting for phone approval / Drive "
                    "URLs (is Muse Bridge running and Drive set up?)")
            time.sleep(delay)
            delay = min(delay * 1.5, 5.0)

        chunks = []
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = pathlib.Path(tmp)
            with open(path, "rb") as src:
                for idx in range(total_chunks):
                    plain_len = min(DRIVE_CHUNK_BYTES,
                                    size - idx * DRIVE_CHUNK_BYTES)
                    plain_tmp = tmp_dir / f"{idx}.plain"
                    enc_tmp = tmp_dir / f"{idx}.enc2"
                    digest = hashlib.sha256()
                    remaining = plain_len
                    with open(plain_tmp, "wb") as out:
                        while remaining > 0:
                            buf = src.read(min(1024 * 1024, remaining))
                            if not buf:
                                raise PushError(
                                    "file shrank while chunking; re-run")
                            out.write(buf)
                            digest.update(buf)
                            remaining -= len(buf)
                    with open(plain_tmp, "rb") as pin, \
                            open(enc_tmp, "wb") as eout:
                        enc2_encrypt_stream(token, nonce, idx, pin, eout)
                    file_id = drive_put(urls[idx], enc_tmp)
                    chunks.append({"fileId": file_id,
                                   "sha256": digest.hexdigest(),
                                   "bytes": plain_len})
                    log(f"chunk {idx + 1}/{total_chunks} uploaded",
                        flush=True)

        commit = {"transfer_id": nonce, "chunks": chunks}
        fb("PUT", f"{base}/commit.json", enc1_json(token, commit))
        committed = True
        log("commit sent; waiting for the phone to download, "
            "verify and " + ("install" if kind == "apk" else "write"),
            flush=True)

        # done: final:true is terminal. A provisional ok with
        # final:false + installing:true (APK self-update) counts as
        # success pending version confirmation by the caller.
        deadline = time.time() + done_timeout
        delay = poll_interval
        while True:
            raw_done = fb("GET", f"{base}/done.json")
            if raw_done:
                done = dec1_json(token, raw_done)
                if done.get("transfer_id") == nonce:
                    if done.get("ok") and not done.get("final", True):
                        provisional = True
                        break
                    if done.get("final", True):
                        if done.get("cancelled"):
                            raise PushCancelled()
                        if not done.get("ok"):
                            raise PushError(
                                "phone failed to finish the push"
                                + (f": {done['error']}"
                                   if done.get("error") else ""))
                        break
            if time.time() >= deadline:
                raise PushError(
                    "timed out waiting for phone done.json (the "
                    "phone may still be finishing; check it before "
                    "retrying — nodes left in place)")
            time.sleep(delay)
            delay = min(delay * 1.5, 5.0)
    except (PushError, PushCancelled):
        if not committed:
            # Terminal before commit: cancel so the app releases
            # the one-at-a-time slot and cleans minted Drive files.
            try:
                fb("PUT", f"{base}/commit.json", enc1_json(
                    token, {"transfer_id": nonce, "cancel": True}))
            except Exception:
                pass
        raise
    try:
        fb("DELETE", f"{base}.json")
    except Exception:
        pass  # done is done; stale nodes are ignored by transfer_id
    if provisional:
        log(f"DONE (provisional) {name} ({size} bytes, sha256 "
            f"{whole_sha}) via Drive; APK installing on the phone — "
            "confirm by version, a final done may never arrive")
    else:
        log(f"DONE {name} ({size} bytes, sha256 {whole_sha}) via Drive")
    return nonce


# --------------------------------------------------------------- access --
def find_access(explicit: str = "") -> pathlib.Path:
    candidates = []
    if explicit:
        candidates.append(pathlib.Path(explicit))
    candidates.append(pathlib.Path("bridge-access.json"))
    here = pathlib.Path(__file__).resolve().parent
    candidates.append(here.parent / "bridge-access.json")
    candidates.append(here / "bridge-access.json")
    for cand in candidates:
        if cand.is_file():
            return cand
    raise PushError(
        "bridge-access.json not found (looked in ./ and next to "
        "tools/); pass --access PATH")


def load_access(explicit: str = "") -> dict:
    acc = json.loads(find_access(explicit).read_text(encoding="utf-8"))
    if not acc.get("token"):
        raise PushError("bridge-access.json has no token")
    fb_url = (acc.get("fb_url") or "").rstrip("/")
    if not fb_url:
        # Same bootstrap as fast_ssh.py: ask the Apps Script once.
        url = acc.get("url") or ""
        if not _SCRIPT_RE.match(url):
            raise PushError(
                "bridge-access.json has no fb_url and its url is not "
                "a script.google.com deployment URL; finish Bridge "
                "setup (Firebase) first")
        body = json.dumps({"token": acc["token"],
                           "action": "info"}).encode("utf-8")
        req = urllib.request.Request(
            url, data=body, headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=40) as resp:
            info = json.loads(resp.read().decode("utf-8"))
        fb_url = ((info.get("info") or {}).get("fb_url") or "").rstrip("/")
    if not _FB_RE.match(fb_url):
        raise PushError("fb_url is not a Firebase database URL; "
                        "refusing to use it")
    acc["fb_url"] = fb_url
    return acc


# ------------------------------------------------------------- self-test --
def self_test():
    import io
    token = "test-bridge-token-123456"
    # enc1 roundtrip
    msg = b'{"name":"demo.bin","size":2500000}'
    assert enc1_decrypt(token, enc1_encrypt(token, msg)) == msg
    # enc2 multi-frame roundtrip, AAD bound to push id + chunk idx
    raw = os.urandom(2_450_123)
    enc_buf = io.BytesIO()
    written = enc2_encrypt_stream(token, "push-99", 0,
                                  io.BytesIO(raw), enc_buf)
    assert written == 4 + len(raw) + 3 * 32 + 4
    enc_buf.seek(0)
    dec_buf = io.BytesIO()
    assert enc2_decrypt_stream(token, "push-99", 0, enc_buf,
                               dec_buf) == len(raw)
    assert dec_buf.getvalue() == raw
    print("ALL bulk_push.py enc1/enc2 SELF-TESTS PASSED")


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(
        description="Push a file to the phone via the Drive lane "
                    "(>500 KB or unknown size always; no SSH fallback)")
    ap.add_argument("--file", default="",
                    help="local file path, or - for stdin (spooled)")
    ap.add_argument("--kind", choices=("file", "apk"), default="file")
    ap.add_argument("--target", default="",
                    help="phone-side target path (app default if empty)")
    ap.add_argument("--name", default="",
                    help="name to present to the phone (default: file name)")
    ap.add_argument("--access", default="",
                    help="bridge-access.json path (auto-discovered)")
    ap.add_argument("--approve-timeout", type=float, default=600)
    ap.add_argument("--done-timeout", type=float, default=1800)
    ap.add_argument("--self-test", action="store_true")
    args = ap.parse_args(argv)
    if args.self_test:
        self_test()
        return 0
    if not args.file:
        ap.error("--file required")
    if args.kind == "apk" and not (args.name or args.file).lower() \
            .endswith(".apk"):
        print("warning: --kind apk but the name does not end .apk",
              file=sys.stderr)
    cleanup = None
    try:
        path, name, size, route, cleanup = measure_source(
            args.file, args.name)
        print(f"route: {route}", flush=True)
        acc = load_access(args.access)
        push_file(acc["fb_url"], acc["token"], path, name, size,
                  kind=args.kind, target=args.target,
                  approve_timeout=args.approve_timeout,
                  done_timeout=args.done_timeout)
    except PushCancelled:
        print("Cancelled by user on phone.")
        return EXIT_CANCELLED
    except PushError as exc:
        print(f"bulk_push failed: {exc}", file=sys.stderr)
        print("No SSH/Firebase fallback was used (500 KB law).",
              file=sys.stderr)
        return 1
    finally:
        if cleanup is not None:
            cleanup.unlink(missing_ok=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
