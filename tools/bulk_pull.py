#!/usr/bin/env python3
"""Muse Bridge — bulk file puller (Google Drive lane + Firebase signaling).

Reads bridge-access.json (url, token, fb_url), requests or attaches to a
bulk transfer under s/{sha256(token)}/bulk/{transfer_id}/, downloads enc2
chunks from Drive (with confirm=t and 403/429 backoff), verifies chunk
SHA-256, writes ack/{n}, and verifies the assembled whole-file SHA-256.
"""
import argparse
import base64
import hashlib
import json
import os
import pathlib
import struct
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

ENC2_MAGIC = b"enc2"
ENC2_FRAME_SIZE = 1024 * 1024
ALLOWED_DRIVE_HOSTS = ("drive.google.com", "drive.usercontent.google.com")

EXIT_CANCELLED = 3


class CancelledByUser(Exception):
    """The user denied/cancelled on the phone: calm, not an error."""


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


def validate_drive_url(url: str) -> str:
    parsed = urllib.parse.urlparse(url)
    host = (parsed.hostname or "").lower()
    if parsed.scheme != "https" or host not in ALLOWED_DRIVE_HOSTS:
        raise ValueError(f"Disallowed download host: {host or url}")
    return url


def enc2_encrypt_stream(token: str, transfer_id: str, chunk_idx: int, src, dst, frame_size: int = ENC2_FRAME_SIZE) -> int:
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


def enc2_decrypt_stream(token: str, transfer_id: str, chunk_idx: int, src, dst) -> int:
    aes = AESGCM(derive_key(token))
    magic = src.read(4)
    if magic != ENC2_MAGIC:
        raise ValueError(f"Not an enc2 stream (got {magic!r})")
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


def _read_exact(stream, n: int) -> bytes:
    parts = []
    rem = n
    while rem > 0:
        chunk = stream.read(rem)
        if not chunk:
            break
        parts.append(chunk)
        rem -= len(chunk)
    return b"".join(parts)


def fb_request(method: str, url: str, data=None, timeout: int = 15, max_retries: int = 6):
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
            if e.code in (408, 429, 500, 502, 503, 504) and attempt + 1 < max_retries:
                time.sleep(min(15.0, 0.5 * (2 ** attempt)))
                continue
            raise
        except Exception:
            if attempt + 1 < max_retries:
                time.sleep(min(15.0, 0.5 * (2 ** attempt)))
                continue
            raise


def download_with_backoff(url: str, dest_path: pathlib.Path, max_retries: int = 5):
    for attempt in range(max_retries):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "MuseBridge-BulkPull/1.0"})
            with urllib.request.urlopen(req, timeout=60) as resp, open(dest_path, "wb") as out:
                while True:
                    buf = resp.read(256 * 1024)
                    if not buf:
                        break
                    out.write(buf)
            return
        except urllib.error.HTTPError as e:
            if e.code in (403, 429, 500, 502, 503) and attempt + 1 < max_retries:
                time.sleep(min(30, 2 ** attempt))
                continue
            raise
        except Exception:
            if attempt + 1 < max_retries:
                time.sleep(min(30, 2 ** attempt))
                continue
            raise


def sha256_file(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            b = f.read(1024 * 1024)
            if not b:
                break
            h.update(b)
    return h.hexdigest()


def pull_transfer(fb_url: str, token: str, transfer_id: str, out_dir: pathlib.Path) -> pathlib.Path:
    space = hashlib.sha256(token.encode("utf-8")).hexdigest()
    base = f"{fb_url.rstrip('/')}/s/{space}/bulk/{transfer_id}"

    # Wait for meta
    meta = None
    while meta is None:
        raw_meta = fb_request("GET", f"{base}/meta.json")
        if raw_meta:
            meta = json.loads(enc1_decrypt(token, raw_meta).decode("utf-8"))
            break
        state = fb_request("GET", f"{base}/state.json")
        if state == "cancelled":
            raise CancelledByUser()
        if state == "failed":
            raise RuntimeError("Transfer failed on the phone")
        time.sleep(1.5)

    name = pathlib.Path(meta["name"]).name
    total_chunks = int(meta["chunks"])
    expected_sha = meta["sha256"]
    out_dir.mkdir(parents=True, exist_ok=True)
    final_path = out_dir / name

    with tempfile.TemporaryDirectory() as tmp:
        tmp_dir = pathlib.Path(tmp)
        part_paths = []
        for idx in range(total_chunks):
            while True:
                state = fb_request("GET", f"{base}/state.json")
                if state == "cancelled":
                    raise CancelledByUser()
                if state == "failed":
                    raise RuntimeError(f"Transfer failed at chunk {idx}")
                raw_chunk = fb_request("GET", f"{base}/chunk/{idx}.json")
                if raw_chunk:
                    chunk = json.loads(enc1_decrypt(token, raw_chunk).decode("utf-8"))
                    if chunk.get("state") == "ready":
                        break
                time.sleep(1.0)

            enc_file = tmp_dir / f"chunk_{idx}.enc2"
            dec_file = tmp_dir / f"chunk_{idx}.dec"
            dl_url = validate_drive_url(chunk.get("url") or (
                f"https://drive.usercontent.google.com/download?id={chunk['fileId']}&export=download&confirm=t"
            ))
            download_with_backoff(dl_url, enc_file)
            with open(enc_file, "rb") as src, open(dec_file, "wb") as dst:
                enc2_decrypt_stream(token, transfer_id, idx, src, dst)

            got_sha = sha256_file(dec_file)
            if got_sha != chunk["sha256"]:
                raise RuntimeError(f"Chunk {idx} SHA-256 mismatch: {got_sha} != {chunk['sha256']}")

            ack_payload = enc1_encrypt(token, json.dumps({
                "ok": True,
                "transferId": transfer_id,
                "chunk": idx,
            }).encode("utf-8"))
            fb_request("PUT", f"{base}/ack/{idx}.json", ack_payload)
            part_paths.append(dec_file)
            print(f"chunk {idx + 1}/{total_chunks} ok", flush=True)

        assembled = tmp_dir / "assembled.bin"
        with open(assembled, "wb") as out:
            for p in part_paths:
                with open(p, "rb") as inp:
                    while True:
                        b = inp.read(1024 * 1024)
                        if not b:
                            break
                        out.write(b)

        whole_sha = sha256_file(assembled)
        if whole_sha != expected_sha:
            raise RuntimeError(f"Final SHA-256 mismatch: {whole_sha} != {expected_sha}")
        import shutil
        shutil.move(str(assembled), str(final_path))
    print(f"DONE {final_path} ({whole_sha})")
    return final_path


def self_test():
    token = "test-bridge-token-123456"
    tid = "tx-99"
    # 1. enc1 roundtrip
    msg = b'{"name":"demo.bin","size":2500000}'
    assert enc1_decrypt(token, enc1_encrypt(token, msg)) == msg

    # 2. enc2 multi-frame roundtrip (~2.4 MB across 1 MB frames)
    import io
    raw = os.urandom(2_450_123)
    enc_buf = io.BytesIO()
    written = enc2_encrypt_stream(token, tid, 0, io.BytesIO(raw), enc_buf)
    expected_len = 4 + len(raw) + 3 * 32 + 4
    assert written == expected_len, (written, expected_len)
    enc_buf.seek(0)
    dec_buf = io.BytesIO()
    plain_len = enc2_decrypt_stream(token, tid, 0, enc_buf, dec_buf)
    assert plain_len == len(raw)
    assert dec_buf.getvalue() == raw

    # 3. Truncation detection
    trunc = io.BytesIO(enc_buf.getvalue()[:-4])
    try:
        enc2_decrypt_stream(token, tid, 0, trunc, io.BytesIO())
        raise AssertionError("Should fail on truncated enc2")
    except EOFError:
        pass

    # 4. Wrong chunkIdx AAD detection
    enc_buf.seek(0)
    try:
        enc2_decrypt_stream(token, tid, 1, enc_buf, io.BytesIO())
        raise AssertionError("Should fail on wrong AAD")
    except Exception:
        pass

    print("ALL bulk_pull.py enc1/enc2 SELF-TESTS PASSED")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--self-test", action="store_true")
    ap.add_argument("--access", default="bridge-access.json")
    ap.add_argument("--transfer-id", default="")
    ap.add_argument("--out-dir", default=".")
    args = ap.parse_args()
    if args.self_test:
        self_test()
        return
    if not args.transfer_id:
        ap.error("--transfer-id required")
    acc = json.loads(pathlib.Path(args.access).read_text())
    try:
        pull_transfer(acc["fb_url"], acc["token"], args.transfer_id,
                      pathlib.Path(args.out_dir))
    except CancelledByUser:
        print("Cancelled by user on phone.")
        sys.exit(EXIT_CANCELLED)
    except RuntimeError as exc:
        print(f"bulk_pull failed: {exc}", file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
