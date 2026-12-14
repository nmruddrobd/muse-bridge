<div align="center">

<img src="assets/screenshots/icon-256.png" width="128" alt="Muse Bridge icon">

# Muse Bridge

### Your phone. Your server. No one else in between.

Connect your Android phone to your Muse — through **your own Google
account**, at Firebase speed, with no relay, no VPS, and no server bill.

![Platform](https://img.shields.io/badge/Android-native%20Kotlin-2ea44f)
![Transport](https://img.shields.io/badge/transport-Firebase%20Realtime%20Database-ffca28)
![Cost](https://img.shields.io/badge/server%20cost-%240-blue)
![Version](https://img.shields.io/badge/version-v0.13.64-teal)

</div>

---

## Install

Download the APK from the [latest release](https://github.com/nmruddrobd/muse-bridge/releases)
and open it. Android may show a Play Protect warning because the app
is new and not on the Play Store yet — tap **More options →
Install anyway** to continue. Then open the app and follow the
guided setup.

## Why not just Tailscale?

Tailscale is a great general-purpose VPN. Muse Bridge solves a smaller,
more personal problem — *my* Muse reaching *my* phone — and solves it
with pieces you already own:

| | **Muse Bridge** | **Tailscale** |
|---|---|---|
| Whose server carries it? | **Yours** — Firebase + Apps Script in your own Google account | Tailscale's coordination server (+ relays when direct paths fail) |
| Relay / VPS to run | **None** | None to run, but traffic may pass through their relays |
| Sign-up | The Gmail already on your phone | A Tailscale account |
| Server cost | **$0** — free Google quotas | Free tier, then paid plans |
| What it connects | Your phone ⇄ your Muse, with phone control (UI-tree taps, Termux SSH) | Whole devices on a virtual network |
| Access control | Named token per caller, **30-day sliding expiry**, revoke anytime | Device/account based |
| Setup | Guided wizard with pictures, auto-checks each step | Install + sign in on every device |

### Measured speed (live test, 14 Dec 2026, same phone)

| Path | Time |
|---|---|
| ⚡ **Muse Bridge warm command** (session already open) | **0.5–0.8 s** |
| Muse Bridge cold SSH connect (median of 5) | ~4.0 s |
| Tailscale fresh SSH connect | ~3.5–5 s (avg ~5.3 s) |

Cold connect is in the same league as Tailscale; repeat commands
through the warm caller session are far faster than opening a new
SSH connection each time. The phone app and the caller both stream
Firebase chunks over SSE (push, not polling), with polling only as
a fallback. The Sheet is used once, at first setup, for identity
and logs — never as the daily road. Speed needs the caller setup
too: the app's setup zip carries the caller tools, see
`CONNECT.md`.

## How it works

1. **Pick your Gmail** — no new account, no password.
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

- 🗺️ **Live map** — Termux, Firebase, UI control, Shizuku/ADB at a glance
- 👆 **Phone control** — UI-tree reading, semantic taps, gestures,
  approval guard before sensitive taps (Pay / Send / Delete…)
- 🔐 **Token safety** — named tokens, 30-day expiry, a “New token”
  button that only appears when you actually need it
- 📦 **Setup package** — download a zip from the app, hand it to a new
  Muse, and it sets itself up (skill, guides, Shizuku commands)
- 🪶 **Light** — native Kotlin, small APK, always-on foreground service
- 🌍 **English UI**, picture guides for every manual step

## Layout

| Path | What it is |
|---|---|
| `app/` | Android app (native Kotlin) |
| `apps-script/` | The bridge script that runs in your Google account |
| `setup-package/` | The downloadable setup zip for a new Muse |
| `docs/` | Design, roadmap and plans |
| `CONNECT.md` | How a Muse connects with a pair |

<div align="center">

**No relay. No VPS. No one's server but yours.** ✨

</div>
