# Muse Bridge

Connect your own phone to Muse — without anyone else's server.

Muse Bridge is a personal, minimal bridge between your Android phone
(Termux / SSH) and your Muse. It replaces the part of Tailscale that
the owner actually uses — reaching their own phone — with pieces the
owner controls:

- **No third-party coordination server.** No Tailscale server, no
  developer-run server, no VPS, no relay to maintain.
- **Login is just Google.** Sign in with the Gmail account already on
  the phone. No new account, no password.
- **The "server" is a Google Sheet in your own Drive**, created
  automatically by the app on first login, plus a small Google Apps
  Script bound to it that acts as the bridge gate.
- **Per-person tokens.** The app generates a separate token for each
  caller (e.g. one labelled `Muse`). The token is shown in the app and
  handed over personally. The script checks the token, logs who called
  (by token label), and writes connection requests into the sheet.
- **The phone starts the real connection.** The sheet is only the
  notice board. After a validated request, the phone opens the
  connection outward (WebRTC DataChannel), and SSH traffic is bridged
  to Termux `sshd` on `127.0.0.1:8022`.

## Layout

| Path | What it is |
|---|---|
| `apps-script/` | The Apps Script bridge (Code.gs) that the app generates and deploys into the user's own Google account |
| `app/` | The Android app (native Kotlin) — login, sheet check/repair, token list, usage list, Termux SSH guide |
| `docs/DESIGN.md` | The full design, as agreed with the owner |
| `docs/ROADMAP.md` | Step-by-step build checklist with pass/fail status |
| `assets/` | App icon |

## Status

Step 0 (repo, icon, first bridge code) — see `docs/ROADMAP.md`.
Nothing here is a finished product yet; each step is verified as it
lands, and the roadmap records what passed and what failed.
