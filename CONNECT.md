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
This gives you `tools/fast_ssh.py`, `tools/bridge_warm.py`,
`tools/bulk_pull.py`, `tools/bulk_push.py`, and `tools/vmfiles.py`.
Set up once:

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

## 4. Phone control (UI tree & headless management)
On the phone, POST plain text to http://127.0.0.1:8766 with header
X-Bridge-Token: <token>.
- **Headless bridge & companion commands (no screen popup needed):**
  `screen_state` (check `interactive`, `locked`, `foreground_pkg`, and
  `user_active` before touching the screen!), `reconnect` (force fresh
  Firebase SSE streams), `companions` (inspect remembered terminal/power
  apps), `wake` (silently wake `sshd`/Shizuku/Accessibility in background),
  `health_probe`, `logs [n]`, `doctor`, `keys`, `quiet_mode [on|off]`,
  `auto_wake [on|off]`, `pause_on_touch [on|off]`, `set_terminal <pkg|auto>`.
- **UI tree & shell commands:** `capabilities`, `ui_tree`,
  `tap_node <i> <snapshot>`, `tap_text <words>`, `set_text`, `scroll_node`,
  `global back|home|recents`, `gesture_swipe`, `shell <command>`.
Tap replies are diff-only (+ added / - removed lines). If `BUSY` is returned,
the user is actively touching the screen — wait before retrying.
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
free quota; a day of that measured ~800 MB. **Size check first, every
transfer:** known > 500 KB → Drive lane; **unknown size → Drive lane**
(safe side — stat failed/raced, stream/pipe, no size column, batch
total not yet summed; spool to a local temp file and measure when
the lane needs a length, local disk is free). Only known-small files
(<= 500 KB) and metadata may use Firebase. If the Drive lane is not
set up, stop and tell the owner — never fall back to SSH/Firebase
for a large or unknown-size file. The SSH session itself enforces
this: `fast_ssh.py` counts sent+received bytes, warns at ~400 KB
and hard-aborts past 500 KB per command/session with a Drive-lane
error (do not retry the command over SSH; use §5/§5b).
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

## 5b. Bulk push (caller/VM → phone — Google Drive lane)
The mirror direction, and the only way to send a large or
unknown-size file (or an APK) to the phone. Never SFTP/`cat` it over
the SSH session — that rides Firebase. Run:
```bash
caller-venv/bin/python tools/bulk_push.py --file <path> [--kind apk] [--target <phone-path>]
```
`bulk_push.py` stats the file first (stdin/pipe/non-regular input
is spooled and measured; unknown size always routes Drive), prints
the route, then speaks the flat push protocol (one push at a time,
all nodes enc1 JSON under `{fb_url}/s/{sha256(token)}/push/`):
writes `request.json` {name, size, sha256, kind: file|apk, target,
nonce, ts} (nonce = transfer id, also the enc2 AAD prefix; ts epoch
seconds, app rejects stale >1h); waits for the app's `state.json`
{state: pending|pending_busy|denied|waiting_commit|downloading|
writing|installing|done|failed, transfer_id} and `urls.json`
{transfer_id, chunk_size: 33554432, chunks, urls: [Drive resumable
URL per 32 MB chunk]} (approval follows the app's bulk auto-approve
behaviour); PUTs each chunk as enc2 ciphertext (same format as the
pull lane) in 8 MB slices; writes `commit.json` {transfer_id,
chunks: [{fileId, sha256, bytes}]} (or {transfer_id, cancel: true}
on failure before commit); waits for `done.json` {ok, final,
transfer_id, error?} — a provisional {ok: true, final: false,
installing: true} for an APK self-update counts as success pending
version confirmation; then deletes the push node. Stale nodes from
a previous push are ignored by matching transfer_id. The app downloads from Drive, verifies
chunk + whole SHA-256 (for `--kind apk` also the signing
certificate, then installs), writes to `--target` (quarantine-backup
on overwrite; app default location if omitted), and deletes the
Drive chunks. Known-small files (<= 500 KB) may also use this lane —
one lane, simpler. Any failure is a clear error naming the step;
there is no SSH/Firebase fallback. APK installs go through
`--kind apk`, never SFTP. Self-updates are silent as far as Android
allows: the install session requests no user action and claims
update ownership, so once the app is its own installer of record,
updates install with no dialog. A copy first installed by ADB or
sideload may need one user confirm (the app shows an install card);
after that, updates are silent.

## 6. VM files (📁 Muse manager)
The app can browse and manage files in your VM through a watcher you keep
running there. When the owner gives you the setup message from the app:
1. Take `tools/vmfiles.py` from the setup package.
2. Save `~/workspace/vmfiles/config.json` with mode 600, holding `fb_url`
   and `token` from the pair plus the `key` from the owner's message.
3. Run `python3 tools/vmfiles.py --install` and keep the watcher running
   under the guest service manager so it survives restarts.
4. Confirm the heartbeat is fresh, then tell the owner it is ready.
The heartbeat runs on its own thread with short network timeouts,
independent of request/Drive work, and a self-watchdog restarts the
watcher if presence ever wedges or goes stale — a live process with
a dead heartbeat should not persist. When you replace `vmfiles.py`
by hand, restart the running watcher process afterwards: the old
process keeps running old code until it is restarted (the daily
setup-zip update does this restart itself).
Requests arrive signed with that key under `s/{sha256(token)}/vmfiles/`;
the pair alone cannot use them. Secret files (keys, tokens, credentials,
memory/identity files, the watcher config) are view/download only — the
watcher refuses every write to them. Delete from the app always moves the
file to the quarantine delete folder in the VM, never permanent. If the
owner generates a new key in the app, save it in the config and restart
the watcher; the old key then stops working.
File bytes over 500 KB in Muse manager travel via the same Drive bulk
lane (enc2 chunks, ack-then-delete) in both directions, and so do
unknown-size files (spool-measured first); only known-small files
use Firebase chunks. The watcher enforces its half: read/download
slices refuse a >500 KB file (`large_file_drive_lane`), upload_begin
requires a declared size (`unknown_size_drive_lane` otherwise), and
list/search/delta metadata is byte-budgeted (≤256 KB on the wire)
with `paginated`/`next_offset` flags. If the bridge script is not
set up, the app and watcher refuse with a clear error instead of
falling back to Firebase chunks.
Daily tools update check: about once a day the app writes
`s/{sha256(token)}/vmfiles/update_check.json` (enc1
{zipSha256, ts} — the SHA-256 of the current setup zip). The watcher
polls that tiny signal at most hourly; if the hash differs from the
zip it last applied, it downloads the setup zip from GitHub raw
(HTTPS, never Firebase), verifies the SHA-256 matches the signal,
and only then updates `tools/*.py` in its install directory
(atomic writes, replaced files backed up under
`~/workspace/vmfiles/tool-backups/`), acks via the presence
heartbeat field `toolsSha256`, and restarts itself (execv). Hash
mismatch, a stale signal (>7 days), or a bad URL = refuse + audit
log, files untouched, nothing from an unverified zip is ever
executed; the same refused hash is not re-downloaded for a day. The watcher needs no Drive credentials: the app mints
single-file resumable upload URLs (drive_init is owner-only) and the
watcher only PUTs ciphertext to them, or pulls shared chunks like
bulk_pull.py.

## 7. Rules
- Never print or commit the token. It is revocable in the app.
- Every use is logged in the user's Usage page under your label.
- Guide the user through Termux setup if SSH is asleep: the app's
  Guide page has live ticks and an Auto setup button when
  Shizuku/ADB is connected.
