# Setup automation — as the code actually behaves

Extracted from the source on 2026-12-13, then fixed the same
day at the owner's instruction ("fix the code looking at this
doc"). This file describes the code as of **v0.12.81**, after
those fixes. The intended design is in
`docs/AUTOMATION-LOGIC.md`.

File key: `U` = `UiTreeService.kt`, `S` = `SetupActivity.kt`,
`SS` = `SetupState.kt` (all under
`app/src/main/java/com/musebridge/muse_bridge/`).

## The two loops

Both on a 3-second cycle: the accessibility service
`autoSetup()` (reads other apps' screens, taps) and the
wizard `checkSteps()` (judges evidence, ticks/un-ticks,
captures URLs, network probes).

## Global gates

- **Accessibility is mandatory for setup automation**
  (owner, 2026-12-13). ADB/Shizuku satisfy the control-path
  gate popup (unchanged), but setup itself does not
  proceed without the accessibility service: it shows a
  blocking gate — why it is needed, a "Turn on
  Accessibility" button into Settings, and a re-check —
  and starts by itself when the user returns with it on
  (`S` onCreate/onResume/showAccessibilityGate). Never
  silent failure.
- **Own app in front / no email / empty screen:** cycle
  returns. Nothing to judge.
- **User touch pause:** 4 seconds for a stray touch; only
  repeated touching (3+ within 3s gaps — user really
  working) earns 12 seconds (`U` onAccessibilityEvent).
  Automation still gets its turn.
- **Consent/account gate judges the foreground window
  only.** Nodes are read from `rootInActiveWindow` alone
  (`U` autoNodes, setupScreenNodes) — background-window
  text cannot trip gates, tick, or un-tick.
- **`autoClick` counts failures, not calls.** Success
  resets the counter; 3 failures = 60-second cooldown and
  a notification; notifications are throttled to once a
  minute per key, never once-ever (`U` autoClick,
  autoNotify).
- **Tap result is verified, not assumed (v0.12.84).**
  Chrome web rows answer `ACTION_CLICK` with true and do
  nothing (live 2026-12-13: step-2 `api-toggle-on` logged
  every 3 s, page never changed). `autoClick` remembers
  the action, node and a screen fingerprint; the same ask
  on the identical screen within 15 s means the tap was
  ineffective — it counts as a failure and escalates to a
  real gesture at the node centre (never zero bounds;
  zero-bounds repeats count toward cooldown + notice
  instead of looping forever). Same ask on a changed
  screen is progress and resets. The Deploy button's
  direct click follows the same rule: retries gesture
  first. Log lines name the method: `(click)`/`(gesture)`,
  and `ineffective: key (n/3)`.
- **Tolerant label matching:** trim, collapse spaces,
  case-insensitive, trailing words/punctuation allowed —
  but never a bare substring, so "Copy" cannot match
  "Copy of Muse Bridge" (`U` exact()).
- **Wrong ticks come off.** The audit runs every pass:
  deployed tick without a saved URL/live, ping tick
  without URL+token, Firebase link/rules/final ticks
  without a saved database link — all un-tick. Legacy
  state no longer marks script/deployed from a saved
  ID/URL alone (`SS` load). A marker merely absent from
  the current screen still never un-ticks.
- **`live`** = saved URL + token + ping tick. Step 6
  needs it; step 5's bounded retry restores the ping.

## Per step

1. **Gmail** — no email picked: the wizard opens the
   picker itself once on entry (cancelling does not
   reopen). Picked email marks `STEP_EMAIL`.
2. **Apps Script API** — own row only: combined
   "…API On/Off" text wins, else the lone On/Off nearest
   the API label; another row's Off never vetoes (both
   `U` detectApiOn/autoSetup and `S` evidence). The
   service watches even after the tick, so a later Off
   is noticed and un-ticks. Ambiguous/loading does not
   block step 3. The tap target is the switch itself,
   recognised by class/content-description (`isSwitch`,
   v0.12.85): Chrome's web switch reports
   checkable=false with empty text ("Toggle allow Google
   Apps Script API"), so judging by isCheckable alone
   tapped the "Off" label across the row and changed
   nothing (live 2026-12-13, detail page).
3. **Copy** — file-list check before copying; real
   "Muse Bridge" row preferred over "Copy of …", both
   listed still ticks (no screen-text veto). Rename
   stuck notifies but does not freeze the rest of the
   step. Step-3 block only holds the cycle on step-3
   screens; elsewhere it falls through. "Unable to open"
   still checks the list before any re-copy (no
   duplicate). Proof: own project named exactly
   "Muse Bridge"; template editor never ticks.
4. **Deploy** — editor recognised by project name +
   Deploy button (code/Overview markers also accepted,
   never required). Zoom-out ×3 first. New deployment →
   Web app → **Execute as: Me** (dropdown opened and
   "Me" picked when another choice shows) → Who has
   access: Anyone → Deploy. Deploy gesture never fires
   at zero bounds. `/exec` URL captured even without
   `https://` or wrapped across lines. Wrong-link rescue
   (max 3, 90s cooldown), Manage-deployments check
   first, no duplicate deployment. Consent stops.
5. **Connect** — claim+ping from captured URL; failure
   auto-retries up to 3 times, 30s apart; manual tap
   resets the budget. Tick only on live answer.
6. **Firebase** — sub-steps fall through instead of
   returning unconditionally; one missed sub-tick does
   not close the rest.
   - 6.1 console marker ticks in the service too.
   - 6.2 project card = shortest matching node, not a
     header/URL; creation only on create screens;
     Analytics toggle only near its label, never a
     terms/agree checkbox.
   - 6.3 Data+Rules tabs tick database in the service;
     "Next" only inside the creation dialog.
   - 6.4 any well-shaped database link counts unless a
     different project is already known/saved (manual
     paste same rule).
   - 6.5 rules editor is filled before Publish exists;
     Edit/Edit-rules opened when no editor shows;
     Publish tapped once `$hash.length` is on screen.
   - 6.6 test failure auto-retries up to 3 times, 30s
     apart, whatever the HTTP code; 401/403 also
     un-ticks 6.5/6.6.

## Guard rules (unchanged)

No auto-tap on consent/authorize/password/
Pay-Send-Delete; account chooser stops for the user; no
tick without proof; no duplicates (search/reuse first);
every file ≤ 2,000 lines; all work finished, then one
build, one install, one live check
(`docs/BUILD-RULES.md`).

## Timing summary

| Thing | Value |
|---|---|
| Service + wizard cycles | 3 s |
| API-On event scan throttle | 0.8 s |
| User-touch pause | 4 s (12 s if repeatedly touching) |
| Own-tap touch suppression | 2.5 s |
| Network probe spacing | 9 s |
| autoClick failures before cooldown | 3, cooldown 60 s |
| Notification throttle per key | 60 s |
| Rescue cooldown / max | 90 s / 3 |
| Claim + Firebase test auto-retry | 3 ×, 30 s apart |

## Step 3 system (v0.12.88, plan STEP3-AUTOMATION-PLAN.md)

Owner sequence only: home check -> Make-a-copy URL (the
button is never searched/tapped, no Overview/icon) ->
broken link back home -> rename -> tick. `openCopyLink`
is the sole URL opener (reason logged, once per 30s, only
after a time-based list check: T+4s and stable >=1s;
"No projects" instant). Row/rename/signed-in taps are
gesture-first with bounds rescue to the nearest real-bounds
ancestor, never 0,0. Rename set-text is verified next cycle
before confirm; 3 failures notify naming the rename box.
Tick detection lives in the service (`detectStep3`,
mirroring `detectApiOn`) and the wizard, sharing
`Step3Logic.proof`. Rescue cooldown 20s with a waiting
log line. Pure decisions live in `Step3Logic.kt`.
