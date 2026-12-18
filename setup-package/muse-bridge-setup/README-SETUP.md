# Muse Bridge — setup package for a new Muse

You are a Muse who has just been handed this zip plus a Muse Bridge
pair (URL + token) by the phone's owner. This package teaches you how
to control that Android phone fast and with few tokens, and how to set
yourself up automatically. Read this file first, then `SKILL.md`.

## What is in this zip

- `README-SETUP.md` — this file: automatic setup, step by step
- `SKILL.md` — the fast phone automation skill (install/use it for
  every phone task)
- `USER-GUIDE.md` — the same rules as a walkthrough
- `SHIZUKU-COMMANDS.md` — terminal commands you can take directly
  through the Shizuku/ADB shell
- `TERMUX-SETUP.md` — how sshd and Termux packages get installed on
  the phone (the app guides the owner; you verify)
- `tools/fast_ssh.py` — the caller: SSH through the owner's
  Firebase with SSE streaming, fb_url cache, enc1 encryption
- `tools/bridge_warm.py` — warm-session daemon: keeps one SSH
  session + shell channel alive so repeat commands take ~0.5s
  instead of a fresh ~4s connect. **This is where the speed is;
  without it every command pays the cold connect.**
- `tools/bulk_pull.py` / `tools/bulk_push.py` — large-file lane:
  anything over 500 KB (or unknown size), either direction,
  travels via encrypted Google Drive chunks, never SSH/Firebase
  (CONNECT.md §5/§5b in the repo)
- `tools/vmfiles.py` — VM files watcher for the app's
  📁 Muse manager (signed requests, Drive lane over 500 KB,
  daily setup-zip update check)
- `phone-connect/phone-ssh.sh` + `proxy_connect.py` — direct SSH
  helper for when a network path to the phone exists (optional)
- `tools/collage.py` — combine screenshots into one grid image
- `bridge-access.example.json` — copy to `bridge-access.json` and
  fill in the pair the owner gave you. The real file holds a secret
  token: never print, commit, or share it.

## Two setups — both are in this package

**A. Inside Termux on the phone** (app guides the owner, you
verify — full detail in `TERMUX-SETUP.md`):
- [ ] Termux installed
- [ ] One setup command done (see TERMUX-SETUP.md), `BRIDGE-READY user=...` seen, sshd answering on 8022
- [ ] Only if a task needs them: `python`, `nodejs`,
      `android-tools` (on-phone adb), `gh` — check first, reuse
- [ ] Accessibility service ON in the Muse Bridge app
- [ ] Optional: Shizuku and/or built-in ADB connected

**B. Inside Muse** (you do this yourself, automatically):
- [ ] `bridge-access.json` created from the example + pair,
      mode 600, `ssh_user` filled from Termux `whoami`
- [ ] Caller venv created with `paramiko` + `cryptography`
- [ ] Your SSH public key added to Termux
      `~/.ssh/authorized_keys` on the phone (owner/app guide)
- [ ] `SKILL.md` installed/read before every phone task
- [ ] One harmless warm test passed:
      `caller-venv/bin/python tools/bridge_warm.py 'whoami'`
      (first run cold ~4-6s, second run warm ~0.5s)
- [ ] Bridge ping live, `capabilities` checked
- [ ] Rules learned: UI tree first, diff-only, tap_text,
      settle-wait, collage for screenshots, approval guard,
      rotation OFF, restore owner's app, no duplicates

## Automatic setup (do this yourself, in order)

1. **Save the pair.** Copy `bridge-access.example.json` to
   `bridge-access.json` next to your workspace files and fill in the
   URL + token from the owner's message. Never print the token back.
2. **Install the skill.** Put `SKILL.md` where your skills live (or
   keep it in the workspace and read it before every phone task).
   It is mandatory for phone work: UI tree first, screenshots last.
3. **Check the bridge.** Ping the pair URL with the token (see the
   CONNECT guide the owner's message links to). A live ping means
   setup steps 1–5 are done on the phone.
4. **Firebase is the transport.** Daily commands/results travel
   through the owner's Firebase Realtime Database (millisecond
   speed). The Sheet is only for first-time claim, token identity,
   and logs. There is no Sheet fallback — if Firebase has a problem,
   the app's live map shows the Firebase node red with the reason.
5. **Token expiry.** Tokens expire after 30 days unused (every use
   extends by 30 days). If expired, ask the owner to tap
   "New token" in the app (it appears only then) and hand you the
   new pair. Same Sheet, same project — never create duplicates.
6. **Caller tools (the speed setup).** Keep `tools/` and
   `bridge-access.json` together: `fast_ssh.py` reads the pair
   from `../bridge-access.json` relative to itself, caches
   `fb_url` there after first use, and streams chunks by SSE.
   Create the venv once:
   `python3 -m venv caller-venv && caller-venv/bin/pip install paramiko cryptography`
   Fill `ssh_user` in `bridge-access.json` with the `user=...`
   from `BRIDGE-READY user=...` (or `whoami` in Termux). Your
   SSH public key goes in through the app's ONE setup command
   (TERMUX-SETUP.md). If you must hand the owner a command,
   hand that full updated command in one copy box — never an
   old short key-only line. Then run every phone command through
   the warm daemon:
   `caller-venv/bin/python tools/bridge_warm.py '<command>'`
   It starts itself, keeps the session + shell warm (stderr is
   merged into stdout, `cd` persists), and exits after 30 min
   idle. `--stop` closes it. Expected: cold connect ~4s,
   warm commands ~0.5-0.8s. If a connect gets no answer in
   ~10s, tell the owner at that point instead of waiting
   silently.
7. **sshd / Termux.** The app guides the owner to install sshd
   (`pkg install openssh -y; sshd`, port 8022) — see
   `TERMUX-SETUP.md`.
8. **Verify capabilities.** Ask the bridge for `capabilities`
   (ui_tree / gestures / screenshot / shizuku / shell) and pick the
   route that actually exists on that phone. Never assume.
9. **First phone task rules.** Explicit owner permission, note the
   foreground app, rotation OFF, restore the owner's app at the end,
   report completion in chat. Full rules in `SKILL.md`.

## Hard rules (never break)

- One fixed name per resource ("Muse Bridge" script/Sheet,
  "muse-bridge" Firebase project). Always search and reuse what
  exists before creating anything. No duplicates, no orphans.
- Never print or share the token, passwords, or keys.
- Pay/Send/Delete-type taps need per-tap owner approval, including
  Bengali labels. Password fields are never plain-text.
- In the Apps Script editor, never tap inside the code area
  (boundary rule in `SKILL.md`).
- Stop immediately if the owner takes the phone or says wait.

## Encryption (all transports)

Session bytes are end-to-end encrypted on every server — own
Firebase in the owner's own account, the server only sees
ciphertext. Envelope: `enc1:` + Base64(iv || AES-256-GCM
ciphertext), key = SHA-256("muse-bridge-enc-v1:" + token).
Encrypt caller→phone chunks the same way; decrypt phone→caller
chunks before feeding SSH. Unencrypted chunks are refused by
both ends.
