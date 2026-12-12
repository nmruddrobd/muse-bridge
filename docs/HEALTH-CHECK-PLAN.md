# Health-check plan — "5 days later a permission is gone"

Owner's design (2026-12-13): everything given today may be taken
away days later. The app must notice by itself, show the error on
the live map, and take the user back to redo that exact step.
Audit of v0.12.46 code, then the fix plan. No fix yet — plan first.

## Audit: what the app can and cannot notice today

| Item | Verified live? | Later removal noticed? | Map error? | Tap takes to fix? |
|---|---|---|---|---|
| Accessibility | Yes — service instance | On app open: gate popup returns, blocks proceeding | Yellow node | Yes, gate popup |
| ADB | **No — stored "connected" flag trusted** | Only when a shell/test fails (then downgrades) | Green from stored flag (can be false) | Wizard Power tab |
| Shizuku | Yes — binder ping + permission | On app open; node grey "optional" if absent, no warning if it was the chosen path and died while Accessibility stayed on | Green/grey | Wizard |
| Notifications | Yes — permission check | On app open: map yellow + mandatory popup (**popup once per process only**) | Yellow | Permission request |
| Battery unrestricted | Yes — PowerManager | Same as notifications | Yellow | Settings intent |
| Autostart (MIUI) | Only by reading toggle on MIUI screen via Accessibility | **No — last seen on/off is kept forever; a later change is invisible until that screen is opened again** | Green/yellow/grey from stale record | Wizard |
| Recents lock | Cannot verify (no API) | No | No node; wizard says "check yourself" | Manual |
| Gmail picked | Stored email only | **Account removed from phone is not noticed**; links just fail | Legend line only | Email picker |
| Apps Script API | Read on its page via Accessibility (v0.12.45/46) | Yes **if that page is opened**: step 2 un-ticks, map red, notification. If never opened, unknown (deployed web app keeps working, so ping cannot tell) | Red bridge node + legend | Setup step 2 |
| Script / deploy / Sheet / token | Ping on every app resume; 403 = token problem | Yes on app open; all other failures lumped as "not answering" (deleted script, archived deployment, revoked auth look the same) | Red bridge node | Setup |
| Firebase | Self-test write/read on resume + presence write every 30 s in service sets error | Yes — rules changed / project or database deleted are caught; **but pair card still shows (gated on stored ready-step, not live health)** | Red node + reason | Setup step 6.5 |
| Bridge service | **Stored ON flag, not actual running state** | Self-heals on app open / boot / recents-swipe; force-stop or kill while app closed is not shown until reopen | Sleeping/legend from flag | Switch |
| Termux SSH | Banner probe on resume | Yes on app open; Termux uninstalled looks same as sshd asleep | Red Termux node | Copy command + open Termux |
| Token expiry | Computed from last-used | Yes, incl. 7-day warning | Red Muse node + legend | Connect Muse, New token |
| Internet off | Not distinguished | Ping/Firebase failures look like bridge/Firebase broken — false alarm | Red nodes | — |

Cross-cutting gaps:

- Checks are scattered and mostly run only in `MainActivity.onResume`.
  Nothing re-checks periodically while the app sits closed, and
  (except Apps Script API OFF) a change ok→broken raises no
  notification.
- The legend line shows only the first problem by priority; several
  broken things at once are not listed.
- No "last verified" time anywhere, so stale records (Autostart,
  ADB, API) look as trustworthy as live checks.

## Fix plan

1. **One HealthCheck list as single source.** Every item above gets
   a status (ok / broken / unknown-stale), a reason, a last-checked
   time, and a fix destination. Map, legend, drawer, wizard ticks
   and pair gating all read this one list — no surface invents its
   own truth.
2. **When it runs:** app resume (as today) + inside BridgeService on
   its existing presence cycle (cheap local checks every cycle,
   network probes throttled) + after boot. A transition ok→broken
   fires one notification naming the step; fixing it clears it.
3. **Live probes where today a flag is trusted:** ADB shell echo on
   resume (downgrade stored state on failure), bridge service
   running-instance flag instead of stored ON, connectivity check
   so "no internet" is its own honest state, not red bridge/Firebase.
4. **Staleness honesty:** Autostart and Apps Script API records carry
   the date last seen; map note shows it ("verified 5d ago — tap to
   re-check") and turns yellow after an agreed age. Boot-return
   detection: bridge was ON before reboot and did not come back →
   Autostart suspected, map says so.
5. **Chosen-path death:** if the control path the user chose
   (ADB/Shizuku) dies later, warn even if Accessibility covers —
   the user picked it, its loss is news. Same for Gmail: check the
   picked account still exists on the phone.
6. **All errors visible:** legend becomes a short list of every
   broken item, each line tap-to-fix deep-linking to the exact
   step/screen (wizard section, setup step, settings page).
   Wizard/setup ticks un-tick themselves from HealthCheck, the way
   step 2 already does for API OFF.
7. **Pair gating on live health:** pair/zip shown only when Firebase
   self-test currently passes, not only when the stored step says
   ready.
8. Recents lock stays honest "cannot verify" — mitigated already by
   foreground service + restart on recents-swipe; no fake tick.

## Implemented 2026-12-13 (v0.12.49–v0.12.56)

1. HealthCheck single list; map/legend/drawer read it. ✓
2. Runs on resume, BridgeService presence cycle, boot;
   ok→broken notification naming the step, clears when fixed. ✓
3. ADB live shell probe, service running-instance, internet
   as its own state. ✓
4. Autostart/API verified dates, 7-day stale yellow,
   boot-return suspicion. ✓
5. Chosen ADB/Shizuku path death warns; Gmail presence check
   (unknown when account list is not visible). ✓
6. All errors listed tap-to-fix; permission popup re-arms;
   Firebase 401/403 un-ticks 6.5/6.6. ✓
7. Pair/zip gated on a live Firebase self-test. ✓
8. Recents lock stays honest "cannot verify". ✓
