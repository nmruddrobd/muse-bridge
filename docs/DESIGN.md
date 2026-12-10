# Muse Bridge — Design

Agreed design, distilled from the owner's requirements (2026-12-10).

## Hard requirements (owner's words, translated)

1. Tailscale's server must not be used at all.
2. No VPS, no relay server of our own, no NAT/UDP machinery to run.
3. No separate account signup — login only with the Gmail already on
   the phone.
4. Everyone/each user gets their *own* server-side piece, living in
   their own Google account.
5. Scope is minimal: only what the owner currently uses Tailscale for
   (phone ⇄ Muse over SSH) — not a public VPN for everything.

## How it works

### Pieces

- **Android app (native Kotlin, no framework)** — the owner's control panel.
- **Google Sheet (user's Drive)** — the notice board / rendezvous.
  Tabs: `Info`, `Tokens`, `Requests`, `Log`.
- **Apps Script web app** bound to that sheet — the gatekeeper.
  Runs under the owner's Google identity, exposes one HTTPS URL.
- **Caller (e.g. Muse)** — holds only a script URL + a token.

### First-run flow (owner)

1. Owner signs in with Google in the app.
2. App (via Google APIs, after the owner enables the Apps Script API
   once in their account settings) creates the Sheet, creates the
   Apps Script project from `apps-script/Code.gs`, deploys it as a
   web app, and saves: sheet ID, script URL — inside the app.
3. App shows "your server is ready", warns not to delete the sheet.
4. Check system: on every app start, the saved sheet ID is verified;
   if the file was deleted, the whole setup is recreated (new sheet,
   new script deployment, new tokens — old tokens die with the old
   file, and callers must be given a new token).

### Token flow

- Tokens are generated **by the app** (secure random), one per caller,
  each with a human label (`Muse`, `My laptop`, …).
- Only the token's SHA-256 hash is written to the `Tokens` tab.
  The plain token is shown once in the app for the owner to hand over.
- A caller calls the script URL with a token. The script hashes it,
  finds the label, and only then acts. The label — not a self-declared
  name — is what appears in the usage list, so identity is bound to
  the token itself.
- Revoking a caller = deleting/revoking their row in `Tokens`
  (a button in the app). Other callers are unaffected.

### Call flow (Muse wants the phone)

1. Muse POSTs `{token, action: "request_connect", payload}` to the
   script URL.
2. Script validates the token, appends a row to `Log`
   (`time | label | action | result`), and creates a row in
   `Requests` (`id | time | label | status=pending | payload`).
3. The phone app polls the sheet (every ~5–10 s while active;
   Sheets API quota is 60 reads/min/user — polling stays well under).
4. App verifies the request, shows it in the usage/request list, and
   (auto- or owner-approved) starts the real connection: WebRTC
   DataChannel, with signaling blobs exchanged through the sheet's
   request row (offer/answer/candidates cells).
5. The DataChannel is bridged to `127.0.0.1:8022` (Termux sshd) on the
   phone side, and to a local port on the caller's side. From there it
   behaves exactly like the current Tailscale SSH path.

### What the sheet/script can and cannot do

- Can: store state, authenticate by token, log usage, rendezvous.
- Cannot: push to the phone (polling only), carry SSH traffic
  (cells are not a data pipe), know a caller's IP/device name
  (Apps Script exposes neither — hence token-bound labels).

## Quotas to respect

- Sheets API: 300 reads + 300 writes / min / project,
  60 / min / user (each). Design polling at 5–10 s intervals.
- Apps Script web app: ~6 min max per execution; our calls are
  milliseconds of work. No permanently running process — by design,
  nothing needs one.
