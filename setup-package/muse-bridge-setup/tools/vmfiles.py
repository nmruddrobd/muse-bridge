#!/usr/bin/env python3
"""Muse Bridge — VM files watcher.

Runs inside the Muse VM and answers signed file-manager requests from the
Muse Bridge app over the existing Firebase space:

    s/<sha256(token)>/vmfiles/req/<id>.json    app -> watcher (enc1)
    s/<sha256(token)>/vmfiles/resp/<id>.json   watcher -> app (enc1)
    s/<sha256(token)>/vmfiles/presence.json    watcher heartbeat (enc1)

Every request is HMAC-SHA256 signed with the per-account VM files key
(the pair token alone grants nothing here). Secret files (keys, tokens,
memory/identity files) are read/download only — enforced here, not in
the app. Delete always quarantines into ~/workspace/delete/, never
permanent. Config: ~/workspace/vmfiles/config.json {fb_url, token, key}
mode 600. Only external dependency: cryptography (same as bulk_pull.py).
"""
import argparse
import base64
import fnmatch
import hashlib
import hmac
import json
import os
import pathlib
import shutil
import struct
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

VERSION = 1
READ_CAP = 262144          # 256 KB per read
DOWNLOAD_CHUNK_CAP = 49152  # 48 KB raw per download_chunk (b64 + enc1 fits)
# Owner rule: a file over 500 KB is a large file; its bytes travel via
# the Drive lane only, never through Firebase chunks (either way).
FIREBASE_FILE_CAP = 500 * 1024
EDIT_CAP = FIREBASE_FILE_CAP  # edit content rides Firebase too
STAT_SHA_CAP = 50 * 1024 * 1024
LIST_CAP = 1000
TS_WINDOW = 120            # seconds, both directions
DRIVE_CHUNK_BYTES = 32 * 1024 * 1024  # plain bytes per Drive chunk
DRIVE_MAX_CHUNKS = 128                 # 4 GB ceiling per transfer
ALLOWED_DRIVE_HOSTS = ("drive.google.com", "drive.usercontent.google.com")
HEARTBEAT_SEC = 30

SECRET_BASENAMES = {
    "bridge-access.json", "memory.md", "user.md", "soul.md",
    "identity.md", "agents.md",
}
SECRET_PATTERNS = (
    "*.env", "*secret*", "*token*", "*credential*",
    "*.key", "*.pem", "*.keystore", "*.jks",
)
READ_OPS = {"list", "stat", "read", "download_chunk", "search", "delta",
            "drive_download"}
SEARCH_SKIP_DIRS = {".venv", "node_modules", ".git", "__pycache__", ".cache"}
SEARCH_TIME_BUDGET = 20  # seconds per search walk
PRELOAD_SUBDIRS = 20
WRITE_OPS = {
    "upload_begin", "upload_chunk", "upload_commit", "upload_abort",
    "drive_upload_commit",
    "mkdir", "rename", "copy", "move", "edit", "delete",
}


# ---------------------------------------------------------------- enc1 --
# Copied exactly from bulk_pull.py so app/watcher envelopes match.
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


# ---------------------------------------------------------------- enc2 --
# Copied exactly from bulk_pull.py (the existing Drive bulk lane) so the
# app, watcher and bulk_pull all speak the same chunk encryption.
ENC2_MAGIC = b"enc2"
ENC2_FRAME_SIZE = 1024 * 1024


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


# ------------------------------------------------------------- secrets --
def is_secret(relpath: str) -> bool:
    """True if this home-relative path is read/download only."""
    parts = [p for p in relpath.replace("\\", "/").split("/") if p not in ("", ".")]
    if not parts:
        return False
    lower = [p.lower() for p in parts]
    if ".ssh" in lower:
        return True
    if lower[0] == "memory":
        return True
    # The watcher's own state holds the token + VM files key.
    if lower[:2] == ["workspace", "vmfiles"]:
        return True
    if lower[-1] in SECRET_BASENAMES:
        return True
    for part in lower:
        for pat in SECRET_PATTERNS:
            if fnmatch.fnmatch(part, pat):
                return True
    return False


def canonical(op: str, path: str, params: dict, nonce: str, ts) -> bytes:
    body = json.dumps(params, sort_keys=True, separators=(",", ":"),
                      ensure_ascii=False)
    return f"{op}\n{path}\n{body}\n{nonce}\n{ts}".encode("utf-8")


class OpError(Exception):
    pass


class Watcher:
    def __init__(self, config: dict):
        self.fb_url = (config.get("fb_url") or "").rstrip("/")
        self.token = config.get("token") or ""
        self.key = config.get("key") or ""
        self.root = pathlib.Path(config.get("root") or pathlib.Path.home()).resolve()
        self.state_dir = self.root / "workspace" / "vmfiles"
        self.space = hashlib.sha256(self.token.encode("utf-8")).hexdigest()
        self._nonces: dict[str, float] = {}
        self._uploads: dict[str, dict] = {}
        self._done_ids: dict[str, float] = {}
        self._lock = threading.Lock()

    # ------------------------------------------------------------ paths --
    def resolve(self, relpath: str) -> pathlib.Path:
        if not isinstance(relpath, str):
            raise OpError("bad_path")
        if relpath.startswith(("/", "~")) or "\x00" in relpath:
            raise OpError("bad_path")
        target = (self.root / relpath).resolve()
        if target != self.root and self.root not in target.parents:
            raise OpError("path_escape")
        return target

    def rel(self, target: pathlib.Path) -> str:
        return "" if target == self.root else str(target.relative_to(self.root))

    def audit(self, op: str, path: str, outcome: str) -> None:
        try:
            self.state_dir.mkdir(parents=True, exist_ok=True)
            stamp = time.strftime("%Y-%m-%dT%H:%M:%S%z")
            with open(self.state_dir / "audit.log", "a", encoding="utf-8") as fh:
                fh.write(f"{stamp} {op} {path!r} {outcome}\n")
        except OSError:
            pass

    # -------------------------------------------------------- quarantine --
    def quarantine(self, target: pathlib.Path) -> pathlib.Path:
        """Move target into workspace/delete/<date>-vmfiles/<relpath>."""
        rel = self.rel(target)
        day = time.strftime("%Y-%m-%d")
        dest = self.root / "workspace" / "delete" / f"{day}-vmfiles" / rel
        dest.parent.mkdir(parents=True, exist_ok=True)
        if dest.exists():
            dest = dest.with_name(dest.name + "-" + time.strftime("%H%M%S"))
        shutil.move(str(target), str(dest))
        log = self.root / "workspace" / "delete" / "DELETE-LOG.md"
        with open(log, "a", encoding="utf-8") as fh:
            fh.write(f"- {time.strftime('%Y-%m-%d %H:%M:%S')} vmfiles: "
                     f"`{rel}` -> `{self.rel(dest)}`\n")
        return dest

    def backup_copy(self, target: pathlib.Path) -> None:
        """Copy (not move) target into quarantine before an overwrite."""
        rel = self.rel(target)
        day = time.strftime("%Y-%m-%d")
        dest = self.root / "workspace" / "delete" / f"{day}-vmfiles" / rel
        dest.parent.mkdir(parents=True, exist_ok=True)
        if dest.exists():
            dest = dest.with_name(dest.name + "-" + time.strftime("%H%M%S"))
        if target.is_dir():
            shutil.copytree(target, dest)
        else:
            shutil.copy2(target, dest)

    # -------------------------------------------------------------- ops --
    def _list_entries(self, target: pathlib.Path, path: str) -> list:
        entries = []
        for child in target.iterdir():
            try:
                st = child.stat()
            except OSError:
                continue
            is_dir = child.is_dir()
            entries.append({
                "name": child.name,
                "dir": is_dir,
                "size": 0 if is_dir else st.st_size,
                "mtime": int(st.st_mtime),
                "secret": is_secret(
                    (path.rstrip("/") + "/" + child.name).lstrip("/")),
            })
        entries.sort(key=lambda e: (not e["dir"], e["name"].lower()))
        return entries

    @staticmethod
    def _as_int(value) -> int:
        try:
            return int(value or 0)
        except (TypeError, ValueError):
            return -1  # never matches a real size/mtime: counts changed

    @staticmethod
    def _show_hidden(params: dict) -> bool:
        # Default hidden: secret entries and dotfiles stay out of the
        # list until the user taps the eye toggle in the app.
        value = params.get("show_hidden")
        return value is True or value == 1 or value == "true"

    @staticmethod
    def _visible(entry: dict, show_hidden: bool) -> bool:
        return show_hidden or not (
            entry.get("secret") or entry["name"].startswith("."))

    @staticmethod
    def _page_etag(page: list, total: int, show_hidden: bool = False) -> str:
        """Fingerprint of one page; the app stores it and later asks
        delta whether anything changed, costing almost no payload."""
        lines = [f"total={total}", f"show_hidden={1 if show_hidden else 0}"]
        for e in page:
            lines.append(f"{e['name']}|{1 if e['dir'] else 0}|"
                         f"{e['size']}|{e['mtime']}")
        return hashlib.sha256("\n".join(lines).encode("utf-8")).hexdigest()

    def _page(self, path: str, params: dict):
        """Sorted page of a folder, shared by list and delta so both
        always agree on ordering and pagination."""
        target = self.resolve(path)
        if not target.is_dir():
            raise OpError("not_a_directory")
        show_hidden = self._show_hidden(params)
        entries = [e for e in self._list_entries(target, path)
                   if self._visible(e, show_hidden)]
        sort = str(params.get("sort") or "name")
        if sort == "date":
            entries.sort(key=lambda e: (not e["dir"], -e["mtime"],
                                        e["name"].lower()))
        elif sort == "size":
            entries.sort(key=lambda e: (not e["dir"], -e["size"],
                                        e["name"].lower()))
        # Pagination: never ship a whole huge folder at once. The app
        # shows the first page and fetches more as the user scrolls.
        try:
            offset = max(0, int(params.get("offset") or 0))
        except (TypeError, ValueError):
            offset = 0
        try:
            limit = int(params.get("limit") or 100)
        except (TypeError, ValueError):
            limit = 100
        limit = max(1, min(limit, 500))
        total = len(entries)
        page = entries[offset:offset + limit]
        return target, page, total, offset, limit, show_hidden

    def _storage(self) -> dict:
        """VM home filesystem usage for the app header (total/used/free
        bytes). One statvfs call, cheap enough for every list/delta."""
        try:
            usage = shutil.disk_usage(self.root)
            return {"total": usage.total, "used": usage.used,
                    "free": usage.free}
        except OSError:
            return {"total": 0, "used": 0, "free": 0}

    def op_list(self, path: str, params: dict) -> dict:
        target, page, total, offset, limit, show_hidden = \
            self._page(path, params)
        result = {"path": path, "entries": page, "total": total,
                  "offset": offset, "limit": limit,
                  "etag": self._page_etag(page, total, show_hidden),
                  "storage": self._storage(),
                  "truncated": offset + len(page) < total}
        if int(params.get("depth") or 1) >= 2 and offset == 0:
            # Preload: first-level subfolder lists in the same round trip,
            # so tapping into a subfolder opens instantly from app cache.
            children = {}
            subdirs = [e for e in page if e["dir"]][:PRELOAD_SUBDIRS]
            for e in subdirs:
                sub_path = (path.rstrip("/") + "/" + e["name"]).lstrip("/")
                try:
                    sub = self._list_entries(target / e["name"], sub_path)
                except OSError:
                    continue
                children[e["name"]] = [x for x in sub
                                       if self._visible(x, show_hidden)][:200]
            result["children"] = children
        return result

    def op_delta(self, path: str, params: dict) -> dict:
        """Delta sync for one loaded page: the app says what it has
        (etag first, manifest if changed) and only the changes come
        back, so refresh never re-ships or re-renders the whole page."""
        _target, page, total, offset, limit, show_hidden = \
            self._page(path, params)
        etag = self._page_etag(page, total, show_hidden)
        if str(params.get("etag") or "") == etag:
            return {"unchanged": True, "etag": etag, "total": total,
                    "storage": self._storage()}
        manifest = params.get("manifest")
        if not isinstance(manifest, list):
            # No manifest to diff against: full page, like list.
            return {"unchanged": False, "etag": etag, "total": total,
                    "storage": self._storage(),
                    "path": path, "entries": page, "offset": offset,
                    "limit": limit,
                    "truncated": offset + len(page) < total}
        have = {}
        for item in manifest[:1000]:
            if isinstance(item, dict) and isinstance(item.get("name"), str):
                have[item["name"]] = item
        current = {e["name"]: e for e in page}
        added, changed = [], []
        for entry in page:
            old = have.get(entry["name"])
            if old is None:
                added.append(entry)
            elif (bool(old.get("dir")) != entry["dir"]
                    or self._as_int(old.get("size")) != entry["size"]
                    or self._as_int(old.get("mtime")) != entry["mtime"]):
                changed.append(entry)
        removed = [name for name in have if name not in current]
        return {"unchanged": False, "etag": etag, "total": total,
                "storage": self._storage(),
                "added": added, "removed": removed, "changed": changed}

    def op_search(self, path: str, params: dict) -> dict:
        query = str(params.get("query") or "").strip().lower()
        if not query:
            raise OpError("bad_query")
        cap = max(1, min(int(params.get("max") or 200), 500))
        show_hidden = self._show_hidden(params)
        root = self.resolve(path)
        if not root.is_dir():
            raise OpError("not_a_directory")
        deadline = time.time() + SEARCH_TIME_BUDGET
        results = []
        truncated = False
        stack = [root]
        while stack and not truncated:
            if time.time() > deadline:
                truncated = True
                break
            current = stack.pop()
            try:
                children = list(current.iterdir())
            except OSError:
                continue
            for child in children:
                if child.is_symlink():
                    is_dir = False
                else:
                    is_dir = child.is_dir()
                if is_dir and child.name in SEARCH_SKIP_DIRS:
                    continue
                rel = self.rel(child)
                hidden = is_secret(rel) or any(
                    part.startswith(".") for part in rel.split("/"))
                if hidden and not show_hidden:
                    continue  # do not descend into hidden folders either
                if query in child.name.lower():
                    try:
                        st = child.stat()
                        size = 0 if is_dir else st.st_size
                        mtime = int(st.st_mtime)
                    except OSError:
                        size, mtime = 0, 0
                    results.append({"name": child.name, "path": rel,
                                    "dir": is_dir, "size": size,
                                    "mtime": mtime,
                                    "secret": is_secret(rel)})
                    if len(results) >= cap:
                        truncated = True
                        break
                if is_dir:
                    stack.append(child)
        results.sort(key=lambda e: (not e["dir"], e["path"].lower()))
        return {"results": results, "truncated": truncated}

    def op_stat(self, path: str, params: dict) -> dict:
        target = self.resolve(path)
        if not target.exists():
            raise OpError("not_found")
        st = target.stat()
        result = {"path": path, "dir": target.is_dir(),
                  "size": 0 if target.is_dir() else st.st_size,
                  "mtime": int(st.st_mtime), "secret": is_secret(path)}
        if target.is_file() and st.st_size <= STAT_SHA_CAP:
            result["sha256"] = self._sha256(target)
        return result

    @staticmethod
    def _sha256(target: pathlib.Path) -> str:
        h = hashlib.sha256()
        with open(target, "rb") as fh:
            for block in iter(lambda: fh.read(1024 * 1024), b""):
                h.update(block)
        return h.hexdigest()

    def _read_slice(self, path: str, offset: int, length: int) -> dict:
        target = self.resolve(path)
        if not target.is_file():
            raise OpError("not_a_file")
        size = target.stat().st_size
        offset = max(0, int(offset))
        with open(target, "rb") as fh:
            fh.seek(offset)
            data = fh.read(length)
        return {"data_b64": base64.b64encode(data).decode("ascii"),
                "size": size, "offset": offset,
                "eof": offset + len(data) >= size,
                "secret": is_secret(path), "_target": target}

    def op_read(self, path: str, params: dict) -> dict:
        length = min(int(params.get("len") or READ_CAP), READ_CAP)
        result = self._read_slice(path, int(params.get("offset") or 0), length)
        target = result.pop("_target")
        result["sha256"] = self._sha256(target)
        return result

    def op_download_chunk(self, path: str, params: dict) -> dict:
        length = min(int(params.get("len") or DOWNLOAD_CHUNK_CAP),
                     DOWNLOAD_CHUNK_CAP)
        result = self._read_slice(path, int(params.get("offset") or 0), length)
        result.pop("_target")
        if result["size"] > FIREBASE_FILE_CAP:
            # Refuse before any byte leaves: large files use the
            # Drive lane (drive_download), never Firebase chunks.
            raise OpError("large_file_drive_lane")
        return result

    def op_upload_begin(self, path: str, params: dict) -> dict:
        if int(params.get("size") or 0) > FIREBASE_FILE_CAP:
            # Large files arrive via the Drive lane
            # (drive_upload_commit), never Firebase chunks.
            raise OpError("large_file_drive_lane")
        self.resolve(path)  # validate destination early
        tmp_dir = self.state_dir / "tmp"
        tmp_dir.mkdir(parents=True, exist_ok=True)
        upload_id = uuid.uuid4().hex
        tmp = tmp_dir / upload_id
        tmp.touch()
        self._uploads[upload_id] = {
            "path": path, "size": int(params.get("size") or 0),
            "sha256": str(params.get("sha256") or ""), "tmp": tmp,
        }
        return {"upload_id": upload_id}

    def _upload(self, params: dict) -> dict:
        up = self._uploads.get(str(params.get("upload_id") or ""))
        if up is None:
            raise OpError("unknown_upload")
        return up

    def op_upload_chunk(self, path: str, params: dict) -> dict:
        up = self._upload(params)
        data = base64.b64decode(params.get("data_b64") or "")
        with open(up["tmp"], "r+b") as fh:
            fh.seek(int(params.get("offset") or 0))
            fh.write(data)
        received = up["tmp"].stat().st_size
        if received > FIREBASE_FILE_CAP:
            # Declared size lied; stop the Firebase upload here.
            raise OpError("large_file_drive_lane")
        return {"received": received}

    def op_upload_commit(self, path: str, params: dict) -> dict:
        up = self._upload(params)
        dest = self.resolve(up["path"])
        if is_secret(up["path"]):
            raise OpError("secret_read_only")
        if up["tmp"].stat().st_size != up["size"]:
            raise OpError("size_mismatch")
        if up["sha256"] and self._sha256(up["tmp"]) != up["sha256"]:
            raise OpError("sha_mismatch")
        if dest.exists():
            if not params.get("overwrite"):
                raise OpError("exists")
            self.quarantine(dest)
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.move(str(up["tmp"]), str(dest))
        del self._uploads[str(params.get("upload_id"))]
        return {"path": up["path"], "size": dest.stat().st_size}

    def op_upload_abort(self, path: str, params: dict) -> dict:
        up = self._uploads.pop(str(params.get("upload_id") or ""), None)
        if up is not None:
            up["tmp"].unlink(missing_ok=True)
        return {}

    # ---------------------------------------------------- drive lane --
    # File bytes travel via Google Drive (enc2 chunks, same as the
    # existing bulk lane); only signed metadata uses Firebase. The
    # watcher holds no Drive credentials: drive_* script actions are
    # owner-only (recovery secret stays on the phone), so the app mints
    # single-file resumable upload URLs and shares/deletes chunks.
    @staticmethod
    def _drive_transfer_id(params: dict) -> str:
        tid = str(params.get("transfer_id") or "")
        if not (8 <= len(tid) <= 64) or not all(
                c.isalnum() or c in "_-" for c in tid):
            raise OpError("bad_transfer_id")
        return tid

    @staticmethod
    def _validate_upload_url(url: str) -> str:
        parsed = urllib.parse.urlparse(url)
        host = (parsed.hostname or "").lower()
        if parsed.scheme != "https" or not (
                host == "googleapis.com" or host.endswith(".googleapis.com")
                or host == "drive.google.com"):
            raise OpError("bad_upload_url")
        return url

    @staticmethod
    def _validate_drive_url(url: str) -> str:
        parsed = urllib.parse.urlparse(url)
        host = (parsed.hostname or "").lower()
        if parsed.scheme != "https" or host not in ALLOWED_DRIVE_HOSTS:
            raise OpError("bad_drive_url")
        return url

    def _drive_put_resumable(self, upload_url: str, enc_path) -> str:
        """PUT an enc2 chunk file to a Drive resumable session URL in
        8 MB slices (same slice size as DriveClient.kt). Returns fileId."""
        total = enc_path.stat().st_size
        offset = 0
        with open(enc_path, "rb") as fh:
            while offset < total:
                fh.seek(offset)
                buf = fh.read(min(8 * 1024 * 1024, total - offset))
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
                            code = resp.status
                            body = resp.read()
                            headers = resp.headers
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
                        raise OpError("drive_upload_failed") from last
                    time.sleep(min(15, 2 ** attempt))
                if code in (200, 201):
                    file_id = json.loads(body or b"{}").get("id") or ""
                    if not file_id:
                        raise OpError("drive_upload_failed")
                    return file_id
                if code != 308:
                    raise OpError("drive_upload_failed")
                rng = headers.get("Range") or ""
                offset = int(rng.rsplit("-", 1)[1]) + 1 if "-" in rng \
                    else offset + len(buf)
        raise OpError("drive_upload_failed")

    def _drive_download(self, url: str, dest) -> None:
        """Download a shared Drive chunk (bulk_pull.py behaviour)."""
        for attempt in range(5):
            try:
                req = urllib.request.Request(
                    url, headers={"User-Agent": "MuseBridge-VmFiles/1.0"})
                with urllib.request.urlopen(req, timeout=120) as resp, \
                        open(dest, "wb") as out:
                    while True:
                        buf = resp.read(256 * 1024)
                        if not buf:
                            break
                        out.write(buf)
                return
            except Exception as exc:
                if attempt == 4:
                    raise OpError("drive_download_failed") from exc
                time.sleep(min(30, 2 ** attempt))

    def op_drive_download(self, path: str, params: dict) -> dict:
        """VM -> phone: encrypt the file in 32 MB enc2 chunks and upload
        each to an app-minted Drive resumable URL. Secret files are
        allowed (download is their permitted direction). The app then
        shares, downloads, verifies and deletes each chunk (ack)."""
        target = self.resolve(path)
        if not target.is_file():
            raise OpError("not_a_file")
        tid = self._drive_transfer_id(params)
        urls = [u for u in str(params.get("upload_urls") or "").split("\n")
                if u.strip()]
        size = target.stat().st_size
        total_chunks = max(1, (size + DRIVE_CHUNK_BYTES - 1)
                           // DRIVE_CHUNK_BYTES)
        if total_chunks > DRIVE_MAX_CHUNKS or len(urls) < total_chunks:
            raise OpError("too_many_chunks")
        tmp_dir = self.state_dir / "tmp"
        tmp_dir.mkdir(parents=True, exist_ok=True)
        chunks = []
        whole = hashlib.sha256()
        with open(target, "rb") as src:
            for idx in range(total_chunks):
                plain_len = min(DRIVE_CHUNK_BYTES,
                                size - idx * DRIVE_CHUNK_BYTES)
                plain_tmp = tmp_dir / f"{tid}-{idx}.plain"
                enc_tmp = tmp_dir / f"{tid}-{idx}.enc2"
                try:
                    digest = hashlib.sha256()
                    remaining = plain_len
                    with open(plain_tmp, "wb") as out:
                        while remaining > 0:
                            buf = src.read(min(1024 * 1024, remaining))
                            if not buf:
                                raise OpError("short_read")
                            out.write(buf)
                            digest.update(buf)
                            whole.update(buf)
                            remaining -= len(buf)
                    with open(plain_tmp, "rb") as pin, \
                            open(enc_tmp, "wb") as eout:
                        enc2_encrypt_stream(self.token, tid, idx, pin, eout)
                    file_id = self._drive_put_resumable(
                        self._validate_upload_url(urls[idx].strip()), enc_tmp)
                    chunks.append({"fileId": file_id,
                                   "sha256": digest.hexdigest(),
                                   "bytes": plain_len})
                finally:
                    plain_tmp.unlink(missing_ok=True)
                    enc_tmp.unlink(missing_ok=True)
        return {"size": size, "sha256": whole.hexdigest(),
                "chunks": chunks, "lane": "drive"}

    def op_drive_upload_commit(self, path: str, params: dict) -> dict:
        """Phone -> VM: the app already uploaded enc2 chunks to Drive and
        shared them; pull each (bulk_pull mechanism), verify chunk and
        whole SHA-256, then place the file. Secret destination refused
        by dispatch + here. The app deletes chunks after this ack."""
        dest = self.resolve(path)
        if is_secret(path):
            raise OpError("secret_read_only")
        tid = self._drive_transfer_id(params)
        size = int(params.get("size") or 0)
        expected_sha = str(params.get("sha256") or "")
        try:
            chunks = json.loads(str(params.get("chunks") or "[]"))
        except ValueError:
            raise OpError("bad_chunks")
        if not isinstance(chunks, list) or not chunks \
                or len(chunks) > DRIVE_MAX_CHUNKS:
            raise OpError("bad_chunks")
        if dest.exists() and not params.get("overwrite"):
            raise OpError("exists")
        tmp_dir = self.state_dir / "tmp"
        tmp_dir.mkdir(parents=True, exist_ok=True)
        assembled = tmp_dir / f"{tid}.assembled"
        whole = hashlib.sha256()
        try:
            with open(assembled, "wb") as out:
                for idx, chunk in enumerate(chunks):
                    if not isinstance(chunk, dict):
                        raise OpError("bad_chunks")
                    url = self._validate_drive_url(str(
                        chunk.get("url") or
                        "https://drive.usercontent.google.com/download"
                        f"?id={chunk.get('fileId', '')}"
                        "&export=download&confirm=t"))
                    enc_tmp = tmp_dir / f"{tid}-{idx}.enc2"
                    dec_tmp = tmp_dir / f"{tid}-{idx}.dec"
                    try:
                        self._drive_download(url, enc_tmp)
                        with open(enc_tmp, "rb") as ein, \
                                open(dec_tmp, "wb") as dout:
                            enc2_decrypt_stream(self.token, tid, idx,
                                                ein, dout)
                        if self._sha256(dec_tmp) != str(
                                chunk.get("sha256") or ""):
                            raise OpError("chunk_sha_mismatch")
                        with open(dec_tmp, "rb") as din:
                            while True:
                                buf = din.read(1024 * 1024)
                                if not buf:
                                    break
                                out.write(buf)
                                whole.update(buf)
                    finally:
                        enc_tmp.unlink(missing_ok=True)
                        dec_tmp.unlink(missing_ok=True)
            if assembled.stat().st_size != size:
                raise OpError("size_mismatch")
            if expected_sha and whole.hexdigest() != expected_sha:
                raise OpError("sha_mismatch")
            if dest.exists():
                self.quarantine(dest)  # overwrite keeps a backup copy
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.move(str(assembled), str(dest))
        finally:
            assembled.unlink(missing_ok=True)
        return {"path": path, "size": dest.stat().st_size, "lane": "drive"}

    def op_mkdir(self, path: str, params: dict) -> dict:
        target = self.resolve(path)
        if target.exists():
            raise OpError("exists")
        target.mkdir(parents=True)
        return {"path": path}

    def _dest(self, params: dict) -> tuple[str, pathlib.Path]:
        to = str(params.get("to") or "")
        if not to:
            raise OpError("missing_to")
        if is_secret(to):
            raise OpError("secret_read_only")
        return to, self.resolve(to)

    def op_rename(self, path: str, params: dict) -> dict:
        return self._move(path, params, overwrite=False)

    def op_move(self, path: str, params: dict) -> dict:
        return self._move(path, params,
                          overwrite=bool(params.get("overwrite")))

    def _move(self, path: str, params: dict, overwrite: bool) -> dict:
        src = self.resolve(path)
        if not src.exists() or src == self.root:
            raise OpError("not_found")
        to, dest = self._dest(params)
        if dest.exists():
            if not overwrite:
                raise OpError("exists")
            self.quarantine(dest)
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.move(str(src), str(dest))
        return {"path": to}

    def op_copy(self, path: str, params: dict) -> dict:
        src = self.resolve(path)
        if not src.exists() or src == self.root:
            raise OpError("not_found")
        to, dest = self._dest(params)
        if dest.exists():
            if not params.get("overwrite"):
                raise OpError("exists")
            self.quarantine(dest)
        dest.parent.mkdir(parents=True, exist_ok=True)
        if src.is_dir():
            shutil.copytree(src, dest)
        else:
            shutil.copy2(src, dest)
        return {"path": to}

    def op_edit(self, path: str, params: dict) -> dict:
        target = self.resolve(path)
        if not target.is_file():
            raise OpError("not_found")
        content = base64.b64decode(params.get("content_b64") or "")
        if len(content) > EDIT_CAP:
            raise OpError("too_large")
        if self._sha256(target) != str(params.get("base_sha256") or ""):
            raise OpError("changed_since_open")
        self.backup_copy(target)
        tmp = target.with_name(target.name + ".vmfiles-tmp")
        tmp.write_bytes(content)
        try:
            shutil.copymode(target, tmp)
        except OSError:
            pass
        os.replace(tmp, target)
        return {"path": path, "size": len(content),
                "sha256": hashlib.sha256(content).hexdigest()}

    def op_delete(self, path: str, params: dict) -> dict:
        target = self.resolve(path)
        if not target.exists() or target == self.root:
            raise OpError("not_found")
        dest = self.quarantine(target)
        return {"path": path, "quarantined_to": self.rel(dest)}

    # --------------------------------------------------------- dispatch --
    def handle(self, req: dict) -> dict:
        op = str(req.get("op") or "")
        path = str(req.get("path") or "")
        params = req.get("params") or {}
        if not isinstance(params, dict):
            params = {}
        try:
            self._verify(req, op, path, params)
            if op in WRITE_OPS and is_secret(path):
                raise OpError("secret_read_only")
            handler = getattr(self, "op_" + op, None)
            if handler is None or op not in READ_OPS | WRITE_OPS:
                raise OpError("unknown_op")
            result = handler(path, params)
            self.audit(op, path, "ok")
            return {"ok": True, "result": result}
        except OpError as exc:
            self.audit(op, path, f"error:{exc}")
            return {"ok": False, "error": str(exc)}
        except Exception as exc:  # never leak internals to the app
            self.audit(op, path, f"error:{type(exc).__name__}")
            return {"ok": False, "error": "internal"}

    def _verify(self, req: dict, op: str, path: str, params: dict) -> None:
        nonce = str(req.get("nonce") or "")
        ts = req.get("ts")
        sig = str(req.get("sig") or "")
        if not nonce or not isinstance(ts, (int, float)) or not sig:
            raise OpError("bad_request")
        if abs(time.time() - ts) > TS_WINDOW:
            raise OpError("stale_request")
        expected = hmac.new(self.key.encode("utf-8"),
                            canonical(op, path, params, nonce, ts),
                            hashlib.sha256).hexdigest()
        if not hmac.compare_digest(expected, sig):
            raise OpError("bad_signature")
        now = time.time()
        with self._lock:
            self._nonces = {n: exp for n, exp in self._nonces.items()
                            if exp > now}
            if nonce in self._nonces:
                raise OpError("nonce_reused")
            self._nonces[nonce] = now + TS_WINDOW * 2

    # --------------------------------------------------------- firebase --
    def _url(self, node: str) -> str:
        return f"{self.fb_url}/s/{self.space}/vmfiles/{node}.json"

    def _fb(self, method: str, node: str, value=None):
        data = None if value is None else json.dumps(value).encode("utf-8")
        last = None
        for attempt in range(4):  # Firebase drops connections sometimes
            try:
                request = urllib.request.Request(
                    self._url(node), data=data, method=method,
                    headers={"Content-Type": "application/json"})
                with urllib.request.urlopen(request, timeout=30) as resp:
                    body = resp.read()
                return json.loads(body) if body else None
            except Exception as exc:
                last = exc
                time.sleep(1 + attempt)
        raise last

    def heartbeat(self) -> None:
        payload = json.dumps({"at": int(time.time()),
                              "version": VERSION}).encode("utf-8")
        self._fb("PUT", "presence", enc1_encrypt(self.token, payload))

    def process_pending(self) -> int:
        pending = self._fb("GET", "req")
        if not isinstance(pending, dict):
            return 0
        done = 0
        now = time.time()
        self._done_ids = {i: e for i, e in self._done_ids.items() if e > now}
        for req_id, value in list(pending.items()):
            if not req_id.replace("-", "").replace("_", "").isalnum():
                continue
            if req_id in self._done_ids:
                continue  # SSE + poll can see the same request twice
            self._done_ids[req_id] = now + TS_WINDOW * 2
            try:
                req = json.loads(enc1_decrypt(self.token, value))
                response = self.handle(req)
            except Exception:
                self.audit("?", req_id, "error:undecryptable")
                response = {"ok": False, "error": "bad_request"}
            try:
                self._fb("PUT", f"resp/{req_id}",
                         enc1_encrypt(self.token,
                                      json.dumps(response).encode("utf-8")))
                self._fb("DELETE", f"req/{req_id}")
                done += 1
            except Exception:
                pass  # leave the request; next pass retries
        return done

    def _wait_sse(self, seconds: float) -> None:
        """Block until a req event arrives or the timeout passes."""
        request = urllib.request.Request(
            self._url("req"), headers={"Accept": "text/event-stream"})
        try:
            with urllib.request.urlopen(request, timeout=seconds) as resp:
                for line in resp:
                    if line.startswith(b"data:") and b"null" not in line:
                        return
        except Exception:
            time.sleep(min(seconds, 5))

    def run(self) -> None:
        def beat():
            while True:
                try:
                    self.heartbeat()
                except Exception:
                    pass
                time.sleep(HEARTBEAT_SEC)
        threading.Thread(target=beat, daemon=True).start()
        backoff = 2
        while True:
            try:
                self.process_pending()
                backoff = 2
                self._wait_sse(HEARTBEAT_SEC)
            except Exception:
                time.sleep(backoff)
                backoff = min(backoff * 2, 60)


def install(config_path: pathlib.Path, config: dict) -> None:
    watcher = Watcher(config)
    watcher.state_dir.mkdir(parents=True, exist_ok=True)
    unit = watcher.state_dir / "vmfiles.service"
    unit.write_text(
        "[Unit]\n"
        "Description=Muse Bridge VM files watcher\n"
        "After=network-online.target\n\n"
        "[Service]\n"
        f"ExecStart={sys.executable} {pathlib.Path(__file__).resolve()} "
        f"--config {config_path}\n"
        "Restart=always\n"
        "RestartSec=5\n\n"
        "[Install]\n"
        "WantedBy=default.target\n",
        encoding="utf-8")
    print(f"Unit written: {unit}")
    print("Enable it with your guest service manager, for example:")
    print(f"  systemctl --user link {unit}")
    print("  systemctl --user enable --now vmfiles")
    print("If systemctl --user is unavailable, run the ExecStart line "
          "under any supervisor; the watcher reconnects on its own.")


def main() -> int:
    parser = argparse.ArgumentParser(description="Muse Bridge VM files watcher")
    parser.add_argument("--config", default=str(
        pathlib.Path.home() / "workspace" / "vmfiles" / "config.json"))
    parser.add_argument("--once", action="store_true",
                        help="heartbeat + process pending requests once")
    parser.add_argument("--install", action="store_true",
                        help="write the systemd unit and print instructions")
    args = parser.parse_args()
    config_path = pathlib.Path(args.config).expanduser()
    try:
        config = json.loads(config_path.read_text(encoding="utf-8"))
    except Exception as exc:
        print(f"Cannot read config {config_path}: {exc}", file=sys.stderr)
        return 2
    if args.install:
        install(config_path, config)
        return 0
    watcher = Watcher(config)
    if args.once:
        watcher.heartbeat()
        print(f"processed {watcher.process_pending()} request(s)")
        return 0
    watcher.run()
    return 0


if __name__ == "__main__":
    sys.exit(main())
