# Muse Bridge — Always-On Plan (v2, owner-directed 2026-12-10)

Owner's requirements, verbatim in substance:

1. The app must stay running all the time.
2. On first open, take the user to settings to turn **Autostart** on.
3. Take permission to fix **battery restrictions**.
4. **Notification permission**, with ON/OFF control from the notification.
5. Even if the app is swiped away, the bridge ("VPN") stays on,
   headless, held by the notification — until the user truly kills it,
   the notification keeps the bridge alive.

## Architecture: one BridgeService

A single foreground service is the heart. The UI is just a window onto it.

- `BridgeService` (foreground, `dataSync` type, `START_STICKY`)
  - Persistent notification = the bridge's face and remote control:
    - Title: "Muse Bridge — ON" / "… — OFF"
    - Text: live state ("Waiting for callers", "Connected: Muse",
      "SSH asleep — open Termux", "No internet")
    - Actions: **Turn off / Turn on**, **Open app**
  - Polls the Sheet's Requests tab every ~7 s (quota-safe) while ON.
  - On a pending request: answers it (Step 4: WebRTC handshake),
    bridges DataChannel ⇄ 127.0.0.1:8022, updates notification.
  - Holds a partial WakeLock only during an active session/poll burst,
    not permanently (battery).
- Survives swipe-from-recents: a foreground service is not stopped by
  swiping the task away. `onTaskRemoved` re-asserts the service as a
  belt-and-braces measure on OEMs that try.
- `BootReceiver` (`RECEIVE_BOOT_COMPLETED`): if bridge was ON before
  shutdown, service restarts itself after reboot — no app open needed.
- Sign-in listener reuses the same pattern (already shipped v0.3.2).

## First-run permission wizard (before anything else)

On first open, a checklist screen — each row shows live state
(done ✓ / needed) and tapping opens the exact settings page:

1. **Notifications** — runtime permission (Android 13+). Needed for
   the control notification.
2. **Battery: No restrictions** —
   `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` system dialog; on
   MIUI also deep-link to the app battery page
   (`com.miui.securitycenter` power settings) to choose
   "No restrictions", because MIUI's saver is stricter than stock.
3. **Autostart (MIUI)** — deep-link to MIUI Autostart management
   (`com.miui.securitycenter/com.miui.permcenter.autostart.AutoStartManagementActivity`
   with package extra; fallback to app details page). Without this,
   MIUI blocks boot restart and background revival.
4. **Recents lock hint** — one line + illustration text: lock Muse
   Bridge in Recents (padlock) so "clear all" skips it. (Owner's phone
   note: locking didn't help Tailscale there — belt and braces only.)
5. Re-check states on every resume; wizard collapses to a green
   "All set" card once complete, reachable again from Home.

## ON/OFF semantics

- ON = service running + polling + notification visible. Default ON
  after setup completes.
- OFF (from notification or Home switch) = service stops cleanly,
  notification gone, polling stops. Sheet Info `status` set to
  `offline` so callers get a truthful answer instead of silence.
- Force-stop by user = everything stops (Android guarantee; we never
  fight a force-stop). Next manual open restores previous ON state.

## Truthful limits (say them in the app, not just here)

- No app can survive a force-stop or a dead battery; Autostart +
  battery exemption + FGS is the strongest legal combination.
- This is a bridge service, not a device-wide Android `VpnService`:
  it carries the SSH bridge for named callers, it does not route the
  phone's whole traffic. (A true VpnService mode is a possible later
  step, deliberately not in this plan.)
- Polling costs a little battery/data; 7 s interval ≈ 8.5k tiny
  requests/day worst case, well inside Sheets quota (60/min/user).

## Build order

1. Permission wizard + state checks (Home card + first-run flow).
2. BridgeService + control notification + ON/OFF + boot receiver.
3. Request polling loop + status writes (Info tab) + SSH health in
   notification.
4. Step 4 connection (WebRTC) plugs into the service.
