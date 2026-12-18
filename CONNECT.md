# Muse Bridge — guide for Muse (the caller)

You received a pair: a bridge URL and a token. Follow this guide.

Transport rule: **Firebase is the only everyday path** — requests,
SSH bytes and live presence all travel through the user's own
Firebase Realtime Database, in milliseconds. The Sheet is only
bootstrap: first setup/claim, token identity, and log/backup.
There is no Sheet fallback: a Sheet response can take 1-1.5
minutes, so everyday work never goes through it. If Firebase is
not set up or is refusing, stop and tell the user to finish/fix
setup step 6 — the app's live map shows the Firebase problem.

## 1. Bootstrap check (Sheet, once)
POST JSON to the URL: {"token":"<token>","action":"ping"}
Expect {"ok":true,"label":"Muse","version":"..."}.
Then {"token":"<token>","action":"info"} returns the Info tab,
including fb_url (the user's own Firebase) if ready.

## 2. Caller setup (do this first — this is where the speed is)
The app alone is not fast; the caller side must be set up too.
Fetch the tools directly from GitHub with one command (no zip attachment
needed from the owner):
```bash
curl -fsSL https://raw.githubusercontent.com/nmruddrobd/muse-bridge/main/setup-package/muse-bridge-setup.zip -o muse-bridge-setup.zip && unzip -qo muse-bridge-setup.zip
```
This gives you `tools/fast_ssh.py`, `tools/bridge_warm.py`, and
`tools/bulk_pull.py`. Set up once:

1. Save the pair as `bridge-access.json` (mode 600) one level
   above `tools/`, with `url`, `token`, and `ssh_user` (the
   output of `whoami` in the phone's Termux).
2. `python3 -m venv caller-venv && caller-venv/bin/pip install paramiko cryptography`
3. Your SSH public key (`~/.ssh/id_ed25519.pub`) goes in
   through the app's ONE setup command (Guide page; full
   text in the setup zip's TERMUX-SETUP.md — package
   update/upgrade, OpenSSH + OpenSSL, key, watcher, host
   keys, sshd, ending `BRIDGE-READY user=<whoami>`). If you
   hand the owner a command, hand that full updated command
   in one copy box, never an old short key-only line.
4. Run every phone command through the warm daemon:
   `caller-venv/bin/python tools/bridge_warm.py '<command>'`
   It keeps one SSH session + shell channel alive: cold
   connect ~4s, warm commands ~0.5-0.8s. Without it, every
   command pays the cold connect. `fb_url` is cached in
   `bridge-access.json` automatically after first use.

## 3. Connect (Firebase, main path — what the caller tools do)
With fb_url known, do not use the Sheet to connect. Write the
request straight into Firebase:
PUT {fb_url}/s/{sha256(token)}/request.json
  {"session":"<uuid>","label":"Muse","answered":false}
Wait for {fb_url}/s/{sha256(token)}/request/answered.json to
become true for the same session (allow up to ~20s; if nothing
answers in ~10s, tell the user instead of waiting silently;
"ssh_asleep" means guide the user to open Termux). On timeout,
write "1" to {session}/c/closed.json so the phone releases
the session at once.
Live presence: GET {fb_url}/s/{sha256(token)}/presence.json
(includes stream health and answered/flush timing).
**Stale-presence rule:** presence carries an `at` timestamp
(epoch ms, rewritten about every 30s). If `at` is older than
120 seconds, treat the phone as OFFLINE no matter what
`status`/`stream`/`sshd` say — a killed service leaves a stale
"online/healthy" record behind. Report the last-seen time
instead of trusting the record.
SSH bytes travel as enc1-encrypted chunks in Firebase
(enc1: + Base64(iv || AES-256-GCM), key =
SHA-256("muse-bridge-enc-v1:" + token)):
{fb_url}/s/{sha256(token)}/{session}/c/{seq}.json  (caller → phone)
{fb_url}/s/{sha256(token)}/{session}/p/{seq}.json  (phone → caller)
Stream p.json with SSE (Accept: text/event-stream) instead of
polling; dedupe chunks by sequence (RTDB returns numeric keys
as a JSON array [null, chunk, ...] in snapshots). Polling
p/<seq>.json is only the fallback when the stream is unhealthy.
Close by writing "1" to .../c/closed.json. Delete the session
path when done.

If fb_url is missing, Firebase setup (step 6) is not finished —
do not fall back to the Sheet. Tell the user to finish step 6.

The Firebase rules are published once during step 6.5 and contain
no token/hash. The token hash is the secret space address, so a
Recover/New token changes only that address; never ask the user to
edit or republish Firebase rules for a token change.

## 4. Phone control (UI tree)
On the phone, POST plain text to http://127.0.0.1:8766 with header
X-Bridge-Token: <token>. Commands: capabilities, ui_tree,
tap_node <i> <snapshot>, tap_text <words>, set_text, scroll_node,
global back|home|recents, gesture_swipe, shell <command>.
Tap replies are diff-only (+ added / - removed lines).
NEEDS_APPROVAL means a sensitive tap is blocked: ask the user
for the 6-digit code in the phone notification, then send
approve_tap <code> <label>. The code expires in 2 minutes,
allows 3 tries, and approves only that exact tap.
Password fields refuse plain text. Bridge OFF disables everything.

## 5. Bulk file transfer (> 500 KB — Google Drive lane)
**Hard rule (owner, 2026-12-18): a file larger than 500 KB is a large
file. In either direction, and in every feature (bulk transfer, Muse
manager, app updates, project/video sync), its bytes must travel via
the encrypted Google Drive bulk lane — never through SSH/SFTP and
never through Firebase chunks.** Remember the SSH session itself rides
Firebase chunk nodes, so copying a large file over SSH *is* sending it
through Firebase (at ~1.33x size, base64) and burns the 10 GB/month
free quota; a day of that measured ~800 MB. If the Drive lane is not
set up or a file's size cannot be confirmed, stop and tell the owner —
do not fall back to SSH/Firebase for a large or unknown-size file.
Only known-small files (<= 500 KB) and metadata may use Firebase.
Phone to caller:
1. On the phone (via `bridge_warm.py`), compute size + SHA-256 and stream
   the file to `http://127.0.0.1:8766/bulk/feed` with headers
   `X-Bridge-Token`, `X-Bulk-Id`, `X-Bulk-Name`, `X-Bulk-Sha256`, and
   `Content-Length`.
2. The app asks the user to Approve/Deny via notification, encrypts in 1 MB
   `enc2` AEAD frames (64 MB chunks on Wi-Fi, 32 MB on metered data, max 3
   chunks in Drive at once), and writes `enc1`-encrypted metadata/chunk links
   under `{fb_url}/s/{sha256(token)}/bulk/{transfer_id}/`.
3. On the caller side, fetch the latest `bulk_pull.py` (if needed) and run:
   ```bash
   curl -fsSL https://raw.githubusercontent.com/nmruddrobd/muse-bridge/main/tools/bulk_pull.py -o tools/bulk_pull.py && caller-venv/bin/python tools/bulk_pull.py --transfer-id <id> --out-dir .
   ```
   It downloads each chunk, verifies SHA-256, writes `ack/{n}.json` (so the
   app permanently deletes the chunk from Drive), and verifies the final
   file's SHA-256.

## 6. VM files (📁 Muse manager)
The app can browse and manage files in your VM through a watcher you keep
running there. When the owner gives you the setup message from the app:
1. Take `tools/vmfiles.py` from the setup package.
2. Save `~/workspace/vmfiles/config.json` with mode 600, holding `fb_url`
   and `token` from the pair plus the `key` from the owner's message.
3. Run `python3 tools/vmfiles.py --install` and keep the watcher running
   under the guest service manager so it survives restarts.
4. Confirm the heartbeat is fresh, then tell the owner it is ready.
Requests arrive signed with that key under `s/{sha256(token)}/vmfiles/`;
the pair alone cannot use them. Secret files (keys, tokens, credentials,
memory/identity files, the watcher config) are view/download only — the
watcher refuses every write to them. Delete from the app always moves the
file to the quarantine delete folder in the VM, never permanent. If the
owner generates a new key in the app, save it in the config and restart
the watcher; the old key then stops working.
File bytes over 500 KB in Muse manager travel via the same Drive bulk
lane (enc2 chunks, ack-then-delete) in both directions; if the size
cannot be confirmed or the bridge script is not set up, the app and
the watcher refuse with a clear error instead of falling back to
Firebase chunks. List/search/delta metadata stays on Firebase. The watcher needs no Drive credentials: the app mints
single-file resumable upload URLs (drive_init is owner-only) and the
watcher only PUTs ciphertext to them, or pulls shared chunks like
bulk_pull.py.

## 7. Rules
- Never print or commit the token. It is revocable in the app.
- Every use is logged in the user's Usage page under your label.
- Guide the user through Termux setup if SSH is asleep: the app's
  Guide page has live ticks and an Auto setup button when
  Shizuku/ADB is connected.
