# Step 3 automation plan — URL only, no Make-a-copy button

Owner simplification 2026-12-13: the "Make a copy" button is
never searched for or tapped. The Make-a-copy URL alone makes
the copy. No Overview page, no copy icon, no button hunt.
This plan replaces the earlier button-based draft. Written from v0.12.87 code; implemented in v0.12.88.

## The owner's sequence (the whole design)

1. **Check script home first** under the picked Gmail.
   - "Muse Bridge" already there → that is the project.
     Open it, tick on proof, **never copy**.
   - "Copy of Muse Bridge" there → rename it to exactly
     "Muse Bridge", tick, **never copy again**.
2. **Neither there → go straight to the Make-a-copy URL**
   (`…/d/<template>/edit?newcopy=true` + authuser, opened by
   intent — not a tap). A broken link ("unable to open the
   file") may appear, but the copy is still made
   (live-proven 2026-12-13). That screen is **not failure**
   and never triggers another copy.
3. **Broken link → back to script home** under the picked
   Gmail.
4. **Find the copy in the home list**, rename
   "Copy of Muse Bridge" → "Muse Bridge", tick on the name
   proof (own project, exactly that name; no code markers —
   owner rule, zoom makes code reading unreliable).

That is all of step 3. Everything below only makes this
sequence fast and stall-proof, using the step-2 system.

## The step-2 system, as it applies here

- **Event-driven first, poll as backstop.** `autoSetup()`
  runs on window/content change (600ms throttle), 1s poll in
  the browser, 3s elsewhere. Step 3 inherits this as-is.
- **Tap result verified, never trusted.** Same ask again on
  the identical screen = last tap did nothing → failure
  counted, escalate to a real gesture. A changed screen is
  progress and resets.
- **Gesture-first only where a tap remains:** opening the
  list row (step 1/4 above) and the rename tap/confirm.
  Chrome web rows lie about ACTION_CLICK (step 2's lesson),
  so these go gesture-first when bounds are real; zero
  bounds → nearest real-bounds row container, never 0,0.
  Nothing else in step 3 is tapped at all — the copy itself
  is a URL open, the return home is a URL open.
- **Failure bounded and told.** 3 ineffective taps = 60s
  cooldown + notification naming the exact place, then it
  retries by itself. Log names method and stage.

## Where the current code can still stall this sequence

| Stage | Risk today |
|---|---|
| List check | Row node may carry zero bounds → gesture refused, ineffective clicks until cooldown. Gesture-first + bounds rescue (above) is the fix. |
| Empty-list judgement | Wait is counted in cycles (`copyHomeCycles >= 3`); at event speed cycles pass before the list loads → URL opens while a copy exists → **duplicate**. Wait must be by time: list first seen at T, URL only if no matching row by T+4s **and** the list fingerprint has been stable ≥1s. "No projects" stays instant — it is the loaded, empty list. |
| URL open | Two independent triggers today (list path + 10s `K_COPY_CHECK` timeout), neither records anything. One `openCopyLink(reason)`: logs the reason, stamps the time, refuses a second open within 30s, and a second open only ever after a fresh list check found no copy — never on time alone. |
| Broken link → home | Rescue cooldown is 90s; if the first return lands wrong, step 3 sits quiet and looks dead. First return immediate, repeat cooldown 20s, one log/notification line saying it is waiting, max 3 returns then hand over with the exact place named. A known copy ID from the redirect URL may open that copy's editor directly instead of home — same thing, one less hop; never the template. |
| Rename | `ACTION_SET_TEXT` returning true is trusted, never verified. Next cycle must show the field reading exactly "Muse Bridge" before confirm; unchanged = failure count, gesture-tap the field, retry; 3 failures = notification naming the rename box. Rename field recognised by the dialog around it (editable + "Copy of…" / "Muse Bridge" / empty with Rename-OK beside it), not by one exact text. Stuck rename never freezes the list check, and "Copy of…" never ticks. |
| Tick | Lives in the wizard's 3s handler; wizard killed in background (MIUI) → proof on screen, no tick — step 2's old failure. Tick detection moves into the service, mirroring `detectApiOn`: own project named exactly "Muse Bridge", not the template (Viewer), not "No projects" → mark, notify, bring the wizard forward on step 4. Wizard evidence stays as second judge, same proof function. Proof broken ("No projects" under the picked Gmail) un-ticks; live bridge / saved /exec URL never broken. |
| Signed-in popup | Dismissed only when it names the picked Gmail — keep. It is a web dialog, so same gesture-first treatment as the row/rename taps. |

Explicitly **out** of this plan (owner decision): searching
for or tapping a "Make a copy" button, Overview navigation,
copy icon, zoom-out before button hunts. If a "Make a copy"
button happens to be on screen, automation ignores it — the
URL already did the work.

## Duplicate guards, explicit

- Existing "Muse Bridge" → open it, no URL.
- "Copy of Muse Bridge" → rename it, no URL.
- URL opens only from `openCopyLink(reason)` after a
  time-based list check found neither, once per 30s window.
- Broken link never re-opens the URL; it returns home and
  the list is checked again first.
- Trash is never touched; restoring is the owner's decision.

## Regression checklist (one build, one install, one live check)

- [ ] Step 1: Gmail picked → tick; not picked → picker opens
      once; wrong-account screen stops for the user.
- [ ] Step 2: API Off → automation On (log shows the
      escalation) → tick; already On → untouched; later Off
      → noticed, tick removed. Shared `autoClick` changes
      mean step 2 is re-proven in the same live check
      (without turning a working API Off to test).
- [ ] Step 3, existing project: row opens, no copy URL in log.
- [ ] Step 3, empty list: one URL open (one reason line),
      copy made, back home, rename to exactly
      "Muse Bridge", tick from the service, wizard advances
      to step 4.
- [ ] Step 3, broken link: return home, copy found in list,
      no second URL open, no duplicate in the list.
- [ ] Step 3, stuck rename: notification names the rename
      box; list check still runs; no false tick.
- [ ] No "Make a copy" button is searched for or tapped
      anywhere in the journey (log shows no such action).
- [ ] Consent/account/password screens: automation stops,
      exact tap shown, never auto-tapped.
- [ ] Touch pause respected; rotation untouched.
- [ ] Every file ≤ 2,000 lines (UiTreeService ~1,954 today —
      logic split first if additions demand it, same build).
- [ ] Owner's code untouched: event-driven cycle, 1s browser
      poll, package restriction, security/rate limiting,
      SetupUiHelpers split.
- [ ] One build → one install → one live check; phone ends
      timeout 30s, rotation OFF, Muse app in front.

## Order of work when approved

1. Logic split first if line count demands it (no behaviour
   change, same build — no extra build).
2. `openCopyLink(reason)` + time-based list wait.
3. Gesture-first row/rename taps + bounds rescue; remove any
   Make-a-copy button handling from the step-3 path.
4. Rename set-text verification + dialog-based field
   recognition.
5. Service-side step-3 tick + shared proof function.
6. Return-home cooldown 20s + waiting log line; stage
   notifications.
7. Update `docs/AUTOMATION-FROM-CODE.md` to match, then the
   one build / install / live check above.
