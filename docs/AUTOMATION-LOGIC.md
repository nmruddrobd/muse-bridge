# Setup automation logic (owner-approved 2026-12-13)

Since the user grants Accessibility, the app does as much of each
setup step as it safely can — it does not only verify and tick.
This is the spec the implementation follows
(`UiTreeService.autoSetup` + `SetupActivity` auto-check).

## The cycle, every step, every 3 seconds

1. **Read the screen** — which page/screen is showing.
2. **Recognise the state** — not done / halfway / done.
3. **One safe action** if there is one. One action per cycle,
   never a blind tap.
4. **Verify the result** — proof seen: tick + next step. No
   proof: cycle again. The same action failing 3 times stops
   automation for that action (5-minute cooldown) and tells the
   user exactly where to tap; the app keeps watching.

If the user touches the screen themselves, automation pauses
(20 seconds) — it never fights the user's own work.

## Per step

1. **Gmail** — picked: tick. Not picked: open the picker; the
   choice is the user's.
2. **Apps Script API** — read the settings row: On: tick. Off:
   the app taps the toggle On itself, then ticks only when it
   sees "On". Page not open: the wizard button opens it.
3. **Copy** — first look for an existing "Muse Bridge" project:
   if it exists, open and verify that one (never a duplicate
   copy). If none, open the template editor as
   script.google.com/home/projects/<template-id>/edit
   ?authuser=<picked> — live-proven 2026-12-13: every
   /d/<id>/edit shape (newcopy, authuser, /u/<n>/, and the
   AccountChooser wrap) dies with "unable to open the file"
   or drops the destination for a non-owner account, while
   /home/projects/<id>/edit opens the template editor under
   the picked account. If the wrong-link screen still appears
   in step 3, the rescue reopens the same editor link
   (cooldown/cap as step 4). The Overview/editor screen is
   zoomed big too (owner, 2026-12-13), so before looking
   for Overview / Make a copy the app pinches zoom-out
   **3 times** just below the URL bar, once per session,
   like step 4. In the template editor the app
   dismisses the signed-in popup and taps Overview, then
   taps "Make a copy" itself. Google names the copy
   "Copy of Muse Bridge" with no name dialog (live
   2026-12-13), so in the copy's editor the app renames it
   to exactly "Muse Bridge" itself (tap name/Rename, set
   the field, confirm). Permanent order: zoom-out x3 ->
   Overview copy icon -> rename. Tick
   only when the editor shows project name "Muse Bridge" AND
   code markers (`doPost` / `BRIDGE_VERSION`). The Make-a-copy
   screen alone, a wrong project, or the template's own editor
   never ticks. Live 2026-12-13: tapping Make a copy DOES
   create the copy, but Google then opens it via
   /accounts?authuser=<n>&continueUrl=...%2Fd%2F<new-id>%2Fedit,
   which dies "unable to open" — it only looks like the copy
   icon did nothing. The app reads the new copy's ID from
   that encoded URL and the rescue opens that copy's editor
   as /home/projects/<new-id>/edit?authuser=<picked> (after
   the signed-in popup's OK) — never the template again, so
   no duplicate copy per rescue.
4. **Deploy** — first zoom OUT: entering the editor zooms
   the text big, so on recognising the editor screen (project
   name + code markers, no deploy dialog yet) the app pinches
   two fingers just below the URL bar **3 times** (one pinch
   per cycle) before looking for the Deploy button. The count
   is remembered for the whole step-4 attempt — the same
   editor session is never pinched again; it resets only once
   the deployment exists. Then recognise the editor's Deploy
   button, then New deployment → type Web app → Execute as Me →
   Who has access Anyone, tapping each safe selection itself.
   Authorize/consent: stop and show the user the exact tap;
   the app never consents for the user. **Post-authorize
   rescue:** after permission, Google sometimes lands on a
   wrong link ("unable to open the file", "you need access",
   …). The accessibility service (always alive — the wizard
   activity sleeps in Chrome, which is why the old rescue
   never fired) recognises those screens, returns to the
   user's editor under the picked Gmail (`authuser`, script
   ID remembered from the address bar; script home + opening
   the existing project row if the ID is unknown), and
   restarts Deploy by itself: zoom-out x3, Deploy → New
   deployment, name, Web app, access. Only a returning
   permission screen stops for the user's tap. Cooldown 90s,
   max 3 rescues, then it asks for the user's hand. A saved
   `/exec` URL is proof deploy already succeeded: rescue
   never fires and it never re-deploys (no duplicate
   deployment). **Getting the web link — the real order:**
   the FIRST Deploy never reaches a success dialog:
   Authorize → permission → Google detours to the wrong
   link before any dialog. So the link comes after the
   rescue: permission is now granted, the app deploys
   again, no permission is asked this time, the success
   dialog appears, and the app reads the `/exec` URL
   straight off the screen (shape-validated
   `script.google.com/macros/s/…/exec`, saved by the
   service; tapping Copy for clipboard capture is only a
   backup, since clipboard reads need the app foreground).
   Alternative path, checked first after a rescue: if the
   first attempt already created the deployment, Deploy →
   Manage deployments lists it and the app reads its
   `/exec` URL from there — never a duplicate deployment.
   URL captured → step 5 claim + ping; tick only when the
   bridge answers live. **Deploy menu fallback:** Deploy
   tapped but no "New deployment" menu — wait and re-read
   the screen, pinch zoom-out once more (zoom may push the
   menu/button off-screen), retry, max 3 taps. Still no
   menu: stop, no blind taps, notify the user exactly
   where it is stuck (tap the blue Deploy button top
   right; the app continues from the menu). Editor not
   loaded / unrecognised screen for ~30s, or script home
   without the project (wrong account): likewise stop and
   say so, never create a duplicate.
5. **Connect** — URL capture, claim and ping are the app's own
   work. The pair is shown only after live proof.
6. **Firebase 6.1–6.6** — each sub-step: recognise the screen,
   tap the safe button/selection, copy/capture the URL itself.
   Terms/consent/account choice: stop for the user. Project
   creation is only assisted once the user is already on the
   create screens (duplicate safety — the app never starts
   creating from the project list). Database creation sequence
   and rules fill + Publish are done by the app where the
   screen allows it. Final tick only when the live Firebase
   test passes.

## Guard rules (never broken)

- No auto-tap on consent/authorize/password/Pay-Send-Delete
  type decisions; those are always the user's.
- Wrong account on screen (account chooser): stop, the user
  picks the setup Gmail.
- No duplicates: search/reuse first, create only when the
  thing provably does not exist.
- No tick without proof; proof broken (API seen Off, Firebase
  test refused) un-ticks the step again. A marker merely not
  being on the current screen is not proof of breakage and
  never un-ticks by itself.
- Manual "Check — I did it ✓" buttons verify evidence before
  ticking; with no proof they say what is missing and open the
  exact page so the cycle above can see/do it.
- Ticks saved before proof-based buttons existed are audited
  once per email: a tick with no downstream proof (live
  bridge, saved deployment/database link, passed test) comes
  off and must be re-earned from evidence. A real setup is
  never broken by the audit.
