<div align="center">

<img src="assets/screenshots/icon-256.png" width="128" alt="Muse Bridge icon">

# Muse Bridge

### Your phone. Your server. No one else in between.

Connect your Android phone to your Muse — through **your own Google
account**, at Firebase speed, with no relay, no VPS, and no server bill.

![Platform](https://img.shields.io/badge/Android-native%20Kotlin-2ea44f)
![Transport](https://img.shields.io/badge/transport-Firebase%20Realtime%20Database-ffca28)
![Cost](https://img.shields.io/badge/server%20cost-%240-blue)

</div>

---

## Before you install, let your Muse audit it

Don't take our word for it. This app can control your phone, so have
**your own Muse** read the actual code first and tell you whether it
is safe. Copy this prompt (one click, top-right of the box) and paste
it to your Muse:

```text
I am considering installing this app so you can control my Android phone:
https://github.com/nmruddrobd/muse-bridge

Before I install it, audit whether it is safe. You would benefit from the
access this app gives you, so do not favour installation. Treat the
developer, a compromised update, a stolen token, another app on the phone,
and malicious instructions appearing in screen content, messages or email
as possible attackers.

Read the actual code, not just the README. Do not install, connect to, or
run anything on my phone. You may download the release APK only for static
inspection, hashing and signature checking; never install or execute it.

State the exact release tag, commit hash and date you examined, and whether
you reviewed all relevant code or only sampled it. Cite file paths and
lines/functions for every material claim. Clearly separate verified facts,
inferences and unknowns. Do not treat README claims as evidence.

1. What Android permissions and special access does it request — including
   Accessibility, overlay, notifications, install-unknown-apps, battery/
   autostart, ADB, Shizuku and SSH where applicable? What is the worst it
   could do with each, and with all of them combined?

2. List every destination data can reach, including me, you/Meta, Google,
   Firebase, Apps Script, GitHub, the developer and any analytics, crash
   reporting, SDK or third-party library. Cover screen content,
   notifications, clipboard, files, logs, identifiers and tokens. Where is
   each token generated, stored, transmitted, expired and revoked? Also
   check code or configuration downloaded at runtime and any backend rules
   or scripts that are not fully contained in this repository.

3. Who can issue commands, and how are they authenticated? Is each approval
   cryptographically or otherwise bound to the exact action approved, with
   an expiry? Can the approval guard be bypassed or weakened through SSH,
   ADB, Shizuku, Accessibility self-taps, exported components/intents,
   local servers, command replay, race conditions, batch approvals, a
   stolen token, or prompt injection in content you read from my phone?

4. How does self-update work? Where do updates come from, are signatures
   and hashes verified beyond Android's same-signer rule, can updates
   install silently, is downgrade prevented, and who controls the signing
   key? Could a future malicious or compromised update add harmful code
   without my meaningful consent?

5. Can you verify that the release APK was built from the examined commit?
   Give the evidence level: APK hash, signing-certificate fingerprint,
   reproducible-build result, CI provenance, or merely an inference. If you
   did not inspect the APK binary, say provenance is unverified.

6. What risks remain even if the current code is clean, and what concrete,
   checkable conditions would reduce them? Only recommend settings or modes
   that actually exist in the code.

7. What did you not check, what could static code review not establish, and
   what evidence is missing?

Finish with exactly one verdict: safe, safe with conditions, or not safe.
If evidence is insufficient to justify installation, do not call it safe.
Give reasons tied to the evidence above.
```

Our own answers, with the limits stated plainly, are in
[SECURITY.md](SECURITY.md) and [PRIVACY.md](PRIVACY.md).

## Install

Download the APK from the [releases page](https://github.com/nmruddrobd/muse-bridge/releases)
and open it. Android may show a Play Protect warning because the app
is not on the Play Store — tap **More options → Install anyway** to
continue. Then open the app and follow the guided setup.

## What goes where

There is no developer server. The road between your phone and your
Muse runs through accounts and pieces you own:

| Data | Where it goes |
|---|---|
| Screen content, UI-tree, screenshots | Encrypted (AES-256-GCM `enc1`, keyed by your token), through **your own** Firebase Realtime Database |
| Large files (> 500 KB) | Encrypted (`enc2` 1 MB AEAD frames, 64 MB Wi-Fi / 32 MB metered chunks) via **your own** Google Drive (`drive.file` scope in your Apps Script — no OAuth in the phone app) and permanently deleted as soon as Muse acknowledges each chunk |
| Commands from your Muse | The same road, back to your phone |
| Your token (the pair you hand to a Muse) | Only to the caller you give it to. On the phone it stays encrypted with an Android KeyStore key; your bridge script stores a hash of it, not the token itself. Named per caller, 30-day sliding expiry, revoke anytime |
| Setup and activity logs | A Sheet in **your** Google account, created by your own Apps Script; old log rows are trimmed automatically |
| Update checks | GitHub Releases, a few times a day at most; GitHub sees the request, nothing about your phone's content |
| Analytics, ads, crash reporting | **None.** No such SDK is in the app, and setup turns Google Analytics off in the Firebase project it helps you create |

Whoever holds a valid pair can control your phone through the paths
you enabled. Treat the pair like a password.

## Permissions, and why

You choose the control path at setup — Accessibility, ADB or Shizuku.
Nothing runs until you pick one and set it up.

| Access | Why | Worst case if abused |
|---|---|---|
| Accessibility (UI control) | Read the screen's UI-tree, tap, swipe, take screenshots for your Muse, and show the floating bulk-transfer approval card (`TYPE_ACCESSIBILITY_OVERLAY`) without relying on system heads-up notifications. Password fields are masked, never read out | See and operate almost any app on screen |
| ADB / Shizuku | Shell-level control: settings, app management, Termux setup help | Run shell commands with elevated rights |
| Termux SSH | Your Muse runs commands in your Termux, key-authenticated | Full access to your Termux home and tools |
| Notifications + full-screen intent | The always-on ON/OFF notice, approval prompts, update alerts | Show prompts that look urgent — check before tapping |
| Install unknown apps | Silent self-update: the app claims update ownership, so once it is its own installer of record, updates install with no dialog. A copy first installed by ADB/sideload may need one confirm tap; after that, silent | Install a tampered update if the release itself were compromised; Android still requires the same signing key |
| Battery exemption, wake lock, boot start | Stay reachable for your Muse around the clock | Battery use; the bridge restarts itself after reboot |
| Internet | Your Firebase, your Apps Script, GitHub update checks | — |

Sensitive taps (Pay / Send / Delete and similar words) stop at an
approval guard: the app shows you a short code, and the tap only
proceeds when you pass that code to your Muse. The guard covers UI
taps — it is a word-list check, not a guarantee, and it does not
limit shell or SSH commands from a caller you already trusted with a
pair. [SECURITY.md](SECURITY.md) states the limits honestly.

### Measured speed (live test, 14 Dec 2026, same phone)

| Path | Time |
|---|---|
| ⚡ **Warm command** (session already open) | **0.5–0.8 s** |
| Cold SSH connect (median of 5) | ~4.0 s |

The phone app and the caller both stream Firebase chunks over SSE
(push, not polling), with polling only as a fallback. The Sheet is
used once, at first setup, for identity and logs — never as the
daily road. Setup is 1-step and link-first: **Copy message for Muse**
hands Muse the guide URL (`CONNECT.md`), one-command tools bootstrap,
and your pair (no zip attachment required).

## How it works

1. **Pick a Gmail** — for safety, use a **new Gmail account made for
   Muse Bridge, or an unused one** you don't rely on for anything
   else. The bridge script, Sheet, Firebase project and Drive chunks
   all live in that account, so keep it separate from your main
   personal account. No password is ever asked.
2. **Turn on the Apps Script API** — the wizard shows you exactly where.
3. **Create the script** — one tap copies the code; paste, save.
4. **Deploy it** — picture guide, step by step.
5. **Paste the link back** — the app recognises it, claims your bridge,
   and the script creates your Sheet by itself.
6. **Firebase** — sub-steps 6.1–6.6 walk you through project, database,
   link and rules. Copy the database link and the app catches it,
   tests itself, and says **OK ✓**.

Already done a step? The app checks every 3 seconds, ticks it green,
and moves on by itself. One fixed name for everything
(`Muse Bridge` / `muse-bridge`), so retries never create duplicates.

<div align="center">
<img src="assets/screenshots/home-map.jpg" width="300" alt="Live map — all nodes green">
<img src="assets/screenshots/firebase-guide.jpg" width="430" alt="Guided Firebase step">
<br>
<sub>Live map: every node green means ready — a problem turns its node red, with the reason.</sub>
</div>

## What you get

- 🗺️ **Live map** — Termux, Google bridge, Firebase, UI control, Shizuku/ADB, and live request-speed pulses at a glance
- 👆 **Phone control** — UI-tree reading, semantic taps, gestures,
  approval guard before sensitive taps (Pay / Send / Delete…)
- 📦 **Encrypted Drive bulk lane (> 500 KB)** — streams large files in
  1 MB AEAD frames through your own Google Drive (`drive.file`), deletes
  chunks immediately after ACK, with an in-app floating approval card
  (`Allow 15m` / `Once` / `Deny`) and a toggle in **Settings**
- 🔐 **Token & SSH key safety** — named tokens, 30-day expiry,
  1-step **Copy message for Muse**, and **SSH keys** inventory
  (Termux `authorized_keys` sync + deduplication via Watcher v2)
- 🪶 **Light** — native Kotlin, universal APK, multi-terminal discovery
  (`TerminalApps`), always-on foreground service
- 🌍 **English UI**, picture guides and Accessibility auto-setup for manual steps

## Muse manager — your Muse's files, on your phone

Muse Bridge also turns your phone into a file manager for your Muse's
own workspace. Open **Muse manager** from the "Muse connected" dialog and
browse the Muse VM home like a local folder: clickable breadcrumb path,
search, sort, multi-select, new folder, upload, download, copy, move,
rename, edit, and delete — plus a VM ⇄ Phone folder picker, so files move
between the VM and your phone in both directions. Tapping a file opens it
with your usual apps (gallery, player, viewer), with same-type neighbours
ready for Next. Lists load 100 at a time and refresh by delta — only the
rows that changed move, your scroll position stays put. The header shows
how many items are loaded and how much storage is free, and a hide toggle
keeps secret and dot-files out of sight until you ask.

<div align="center">
<img src="assets/screenshots/muse-manager.jpg" width="330" alt="Muse manager — browsing the Muse VM workspace from the phone">
<br>
<sub>Muse manager: Home and Back buttons, breadcrumb path, storage in the header. Folder names blurred for privacy.</sub>
</div>

How it stays safe and cheap:

- **A watcher in your Muse's VM** answers the app. It is a plain script
  your Muse installs once from the setup bundle — no extra server, no
  agent tokens spent on file operations. Its heartbeat is honest: if the
  watcher is asleep, the manager says offline instead of pretending.
- **Signed requests.** The app generates a per-account VM files key; you
  paste one setup message to your Muse once. Every request is
  HMAC-signed with a nonce and timestamp, so the pair token alone never
  grants file access.
- **Secret files are read-only.** Keys, tokens, credentials, identity and
  memory files can be read and downloaded, never written, moved, or
  deleted from the phone — enforced in the watcher, not just hidden in
  the UI. Everything else is fully manageable, and delete means
  quarantine with a log, never silent permanent deletion. Edits keep a
  backup and a hash check, so a file that changed under you is never
  overwritten blindly.
- **Large files never ride Firebase.** Anything over 500 KB travels the
  encrypted Google Drive bulk lane; Firebase carries only the small
  signed messages and lists. Unknown file size stops with a clear error
  instead of silently falling back to the metered lane. A **Firebase
  usage** card in Settings opens your own project's usage page, signed
  in with the Gmail you set in the app, so you can watch the quota
  yourself.

## Layout

| Path | What it is |
|---|---|
| `app/` | Android app (native Kotlin) |
| `apps-script/` | Bridge script (`Code.gs`) + manifest (`appsscript.json` with `drive.file`) |
| `tools/` | Caller-side Python tools (including `bulk_pull.py` with retry/backoff) |
| `setup-package/` | One-command setup bundle (`muse-bridge-setup.zip`) fetched directly from GitHub |
| `docs/` | Design, roadmap and plans |
| `CONNECT.md` | How a Muse connects with a pair |
| `SECURITY.md` | Security model, limits, and how to report a problem |
| `PRIVACY.md` | What data moves, where, and what never leaves your phone |
| `LICENSE` | MIT License |

<div align="center">

**No relay. No VPS. No one's server but yours.** ✨

</div>
