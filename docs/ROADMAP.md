# Muse Bridge — Roadmap & test log

Each step lands only after it is verified. Status is recorded here as
we go: ✅ pass · ❌ fail · ⏳ pending · 🧪 in test.

## Step 0 — Foundation
- ✅ App named: **Muse Bridge** (owner's choice, 2026-12-10)
- ✅ Icon designed (two phones, bridge arcs, keyhole) — `assets/`
- ✅ GitHub repo `muse-bridge` created (private, account `nmruddrobd`)
  — first attempt via the Muse GitHub App failed (403: app
  integrations cannot create repositories); solved the same day by
  replicating the phone's own system: a `gh` CLI user-token login on
  Muse's VM, authorised by the owner via device code. Same scopes
  as the phone: repo/gist/read:org/workflow (no delete_repo).
- ✅ First bridge code (`apps-script/Code.gs`) written + syntax-checked

## Step 1 — Apps Script bridge (in owner's Google account)
- ✅ Kotlin rebuild verified 2026-12-10: GitHub Actions build SUCCESS, debug+release APKs signed with the one project keystore; exact sizes: release APK 78,957 bytes (~79 KB), debug APK 879,915 bytes (~0.88 MB). Release APK installed on the owner phone 2026-12-10 via adb (package com.musebridge.muse_bridge, versionName 0.1.0, verified with pm/dumpsys); the APK zip was downloaded directly on the phone, never to Muse VM.
- ⏳ `setup()` creates Info/Tokens/Requests/Log tabs with headers
- ⏳ Token validation by SHA-256 hash against `Tokens` tab
- ⏳ `request_connect` writes a pending request + a Log row
- ⏳ Caller can poll request status by id
- ⏳ Bad token is rejected and the attempt is logged as UNKNOWN
- 🧪 Test: deploy manually in a test Google account, call with
  curl — once with the right token, once with a wrong one

## Step 2 — Android app skeleton (native Kotlin — switched from Flutter on 2026-12-10: the Flutter debug APK was 142 MB because every APK carries the whole Flutter engine ×3 ABIs; Muse Bridge is Android-only, so native Kotlin keeps the APK to a few MB. One signing keystore is used for ALL builds, debug and release, so updates always install over the old version.)
- ⏳ Google sign-in screen (one button)
- ⏳ Home screen: server status (sheet found / missing / recreated)
- ⏳ Token list page: create token (label → shown once), revoke token
- ⏳ Usage list page: reads `Log` + `Requests` tabs
- ⏳ Termux SSH guide page with a "test sshd" button (127.0.0.1:8022)

## v0.2.0 (2026-12-10) — icon fix + UI redesign, installed on owner phone
- Icon regenerated full-bleed (no white corners; adaptive icon added). Release APK 156,221 bytes, debug 974,866 bytes. UI redesign per docs/UI-UX-PLAN.md phases A+B: own palette both themes, forceDarkAllowed=false, animated bridge hero, live SSH status card, guide step cards with copy buttons + auto test. Installed via adb over the 0.1.0 build (same signature), verified versionName 0.2.0.

## Google Cloud setup — DONE 2026-12-10 (owner's account, one-time)
- Project: Muse Bridge (ID `muse-bridge-517310`, number 291511281788)
- APIs enabled: Drive, Sheets, Apps Script
- OAuth consent: External, Testing status; scopes declared: drive.file,
  spreadsheets, script.projects, script.deployments; owner Gmail added
  as test user; app then PUBLISHED to production the same day
  (unverified — warning screen remains, but no 7-day token expiry
  and no test-user list needed for other users). Publishing needed
  Branding links: privacy policy/homepage/terms point to a public
  gist (gist.github.com/nmruddrobd/502e7d1a11eba07e9dfeeb1824e164dc,
  source in docs/privacy-policy.md), authorized domain github.com
- Android OAuth client "Muse Bridge Android" created (package
  com.musebridge.muse_bridge, SHA-1 46:2A:AF:6F:...:D9:4D):
  Client ID `291511281788-hi6lj5ddoh831se3oi6v4dua2kob40q9.apps.googleusercontent.com`
- Done by Android automation in the owner's Chrome at his request;
  screen timeout was raised during the work and restored after.

## Step 3 — Automatic setup from the app
- ⏳ App creates the Sheet via Sheets/Drive API after login
- ⏳ App creates + deploys the Apps Script project via Apps Script API
  (owner enables the Apps Script API once — guided in-app)
- ⏳ Delete-the-sheet test: app recreates everything on next start

## Step 4 — Real connection
- ⏳ WebRTC DataChannel between caller client and phone app,
  signaling exchanged through the sheet request row
- ⏳ DataChannel ⇄ 127.0.0.1:8022 bridge on the phone
- ⏳ Local port on the caller side ⇄ DataChannel
- 🧪 Test: SSH into Termux through the bridge, run a command

## Step 5 — always-on hardening (owner-directed plan: docs/ALWAYS-ON-PLAN.md)
- First-run permission wizard: notifications, battery "No restrictions"
  (stock dialog + MIUI page), MIUI Autostart deep-link, recents-lock hint.
- BridgeService foreground service: persistent control notification
  (ON/OFF + live state), survives swipe-from-recents, boot receiver
  restarts it if it was ON, request polling + Info status writes.
- Token rotation, per-token rate limiting in the script.

- 2026-12-10 evening: owner created a dedicated Gmail
  (musebridgeapp@gmail.com) so his personal Gmail never shows on the
  consent/warning screen. Added as project Owner via IAM, invitation
  accepted, Branding support email + developer contact switched to it
  ("Branding changes saved"). App sign-in should use this account so
  the Sheet/Script live there too.

- 2026-12-10 night: Step 3 COMPLETE end-to-end. Sign-in as
  musebridgeapp@gmail.com, Apps Script API toggle enabled in that
  account, setup created Sheet+Script+deployment; ping initially
  HTTP 403 until owner authorized the script once in the editor
  (Run setup -> Review permissions -> consent); after propagation
  ping succeeded, "Your bridge is live", Usage log shows Muse ping ok.
  Note: 2 earlier orphan Sheet/Script pairs from failed attempts exist
  in the account (harmless; delete manually if desired).

- 2026-12-10 night: ALWAYS-ON + REAL SESSION COMPLETE (v0.4.1).
  BridgeService FGS + ON/OFF notification + boot receiver + wizard
  (notifications/battery/autostart verified on-device). Muse VM
  network is proxy-only (UDP blocked, direct TCP intercepted), so
  WebRTC P2P cannot reach it; session transport is sheet-stream:
  base64 SSH-ciphertext chunks via the owner's Sheet Stream tab
  (Apps Script v0.2.0), bridged by the service to Termux sshd.
  E2E PROVEN: tools/bridge_ssh.py from the VM ran
  `whoami; hostname; date` on the phone through the bridge
  (u0_a490, exit 0). WebRTC remains future work for open-network
  callers. Note: Apps Script daily runtime quota limits heavy
  polling; fine for command sessions.
