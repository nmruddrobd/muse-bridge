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
- `phone-connect/phone-ssh.sh` + `proxy_connect.py` — SSH helper
  (fill in the phone's host/user; placeholders inside)
- `tools/collage.py` — combine screenshots into one grid image
- `bridge-access.example.json` — copy to `bridge-access.json` and
  fill in the pair the owner gave you. The real file holds a secret
  token: never print, commit, or share it.

## Two setups — both are in this package

**A. Inside Termux on the phone** (app guides the owner, you
verify — full detail in `TERMUX-SETUP.md`):
- [ ] Termux installed
- [ ] `pkg install openssh -y; sshd` done, sshd answering on 8022
- [ ] Only if a task needs them: `python`, `nodejs`,
      `android-tools` (on-phone adb), `gh` — check first, reuse
- [ ] Accessibility service ON in the Muse Bridge app
- [ ] Optional: Shizuku and/or built-in ADB connected

**B. Inside Muse** (you do this yourself, automatically):
- [ ] `bridge-access.json` created from the example + pair
- [ ] `SKILL.md` installed/read before every phone task
- [ ] `phone-connect/phone-ssh.sh` placeholders filled for
      this phone, one harmless test command passed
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
6. **sshd / Termux.** The app guides the owner to install sshd
   (`pkg install openssh -y; sshd`, port 8022) — see
   `TERMUX-SETUP.md`. Once sshd answers, fill the placeholders in
   `phone-connect/phone-ssh.sh` (host/user/port/key) and test one
   harmless command (`echo ok`) before real work.
7. **Verify capabilities.** Ask the bridge for `capabilities`
   (ui_tree / gestures / screenshot / shizuku / shell) and pick the
   route that actually exists on that phone. Never assume.
8. **First phone task rules.** Explicit owner permission, note the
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
Firebase or a borrowed public MQTT broker, the server only sees
ciphertext. Envelope: `enc1:` + Base64(iv || AES-256-GCM
ciphertext), key = SHA-256("muse-bridge-enc-v1:" + token).
Encrypt caller→phone chunks the same way; decrypt phone→caller
chunks before feeding SSH. Plain Base64 from an older caller is
still accepted by the phone, but new callers must encrypt.
