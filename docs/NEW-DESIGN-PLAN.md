# Muse Bridge — New Design Plan (no OAuth, no owner account)

Written 2026-12-12. Decisions behind it (user, 2026-12-11/12):
- No money, no domain → no Google verification path.
- The owner's Gmail must not be involved at all.
- Login exists only so links open under the right account.
- Waste is not acceptable: see NO-WASTE-FIX-PLAN.md, which applies to
  every step below.

## Core idea

Each user builds the bridge inside **their own** Google account with
guided manual steps. The app never asks Google for any permission, so:
- No OAuth client, no consent screen, no sensitive scopes
- No 100-user limit, no verification, no domain needed
- Nothing of the owner's in the path — no project, no support email

User journey in one line: **pick email → copy Sheet → deploy → paste URL → done.**

## Flow, step by step

### 1. Pick email (identity only)
- Android account picker (`AccountManager.newChooseAccountIntent`):
  user picks their Gmail from accounts already on the phone.
- App receives only the email address. No password, no token, no
  Google permission.
- Every later link is opened with `?authuser=<email>` so Chrome opens
  it under that exact account — no account choosing, no wrong-account
  mistakes.
- Email can be changed later in Settings; resource map is kept per email.

### 2. Copy the template Sheet (one tap)
- App opens the template copy link under the picked email:
  `docs.google.com/spreadsheets/d/<template>/copy?authuser=<email>`
- Template contains the four tabs (Info/Tokens/Requests/Log) **and the
  bound Apps Script** — copying the Sheet copies the script with it,
  no copy-paste of code.
- User taps "Make a copy". The copy is theirs, in their Drive.
- No-waste: before showing this step, app checks saved state for this
  email; if a bridge already exists, this step shows ✓ and is skipped.

### 3. Deploy (the one manual step, picture guide)
- From the copied Sheet: Extensions → Apps Script → Deploy →
  New deployment → Web app → Execute as: Me → Access: Anyone → Deploy
  → Authorize → Allow.
- App shows a picture guide (annotated screenshots, one action per
  picture, big arrows) and keeps the step open until the next step
  verifies success — the app polls nothing, the user returns when done.
- Honest note in guide: "Anyone" access + the secret token is what
  protects the bridge; the token is generated in step 4 and never
  leaves the user's Sheet/app/Muse pair.

### 4. Paste URL → everything else auto
- User pastes the deployment URL into the app (paste button reads
  clipboard, validates the `script.google.com/macros/s/.../exec` shape).
- App generates the Muse token, shows the pair card (URL + token) with
  Copy-for-Muse prompt, and pings the bridge to verify.
- Ping states are truthful: waiting-for-approval / live / wrong URL,
  each with the exact next action. No false green.
- Token rotation: regenerate in app, update Sheet Tokens tab via the
  bridge itself, old token dies.

### 5. Fast lane (Firebase, guided manual)
- Optional, after the bridge is live. Console link opens under the
  picked email; user creates a Firebase project + Realtime Database,
  pastes the database URL into the app, copies the rules text the app
  provides into the console Rules tab.
- No-waste: saved fb URL per email; step shows ✓ if already done;
  re-entering never creates a second project.
- If the user skips it, the Sheet lane still works (slower).

### 6. Termux / SSH (unchanged)
- Live map Termux node: green = sshd awake, yellow = asleep,
  red + wave "Tap here" = not set up/stopped → copyable setup commands.
- Uninstall danger zone at the very bottom of Termux setup, different
  colour, button only when SSH is actually installed.

## What gets removed from the app
- OAuth sign-in flow (`Auth.kt` token machinery, PKCE, loopback listener)
- Sensitive scopes: spreadsheets, script.projects, script.deployments,
  cloud-platform, firebase
- Auto-provisioning code paths that needed those scopes
  (`createSheet`, `createScriptProject`, deploy-by-API, `FirebaseSetup`
  project creation) — replaced by the guided steps above
- Embedded OAuth client ID/secret in `Config.kt`
- Any reference to the owner's accounts/projects

## What stays
- Always-on BridgeService, notification ON/OFF, boot receiver
- Live map, sidebar, Tokens/Usage pages, pair card + copy prompt
- UI-tree phone control, approval guard, capability reporting
- Setup state machine + no-waste rules (search/reuse/resume)

## Open questions to settle before coding
1. **Template hosting — DECIDED 2026-12-12:** the public template Sheet
   lives in musebridgeapp@gmail.com, and that account holds *only* the
   template, nothing else. Owner's personal Gmail is never involved.
2. **Bound-script copy check:** verify on a real account that copying
   the template Sheet really carries the bound Apps Script and that
   Deploy works from the copy. Test once, carefully, on a throwaway
   account — no repeated copies.
3. **Token write-back:** with no Sheets API permission, the app writes
   the token hash through the deployed script itself (first-run setup
   call). Script must accept exactly one first-run claim, then lock.

## Build order
1. No-waste state machine (in progress, NO-WASTE-FIX-PLAN.md)
2. Email picker + authuser links; remove OAuth flow
3. Template Sheet + copy step + deploy picture guide
4. Paste-URL + token + ping verification states
5. Fast-lane guided step
6. Remove dead auto-provisioning code + Config secrets; shrink APK
7. Fresh-user test on a clean account, button by button, one pass

## Verification checklist
- [ ] Fresh phone/account: pick email → copy → deploy → paste → ping live
- [ ] Every link opens under the picked email, never another account
- [ ] Re-running setup creates nothing new (Drive/console counts checked)
- [ ] Wrong URL / skipped approval shows truthful state + next action
- [ ] No consent screen anywhere; no owner email visible anywhere
- [ ] APK size checked; single signing signature kept

## Implementation status — v0.11.0 (2026-12-12)
Implemented: email picker + authuser links, guided setup (template
copy step, deploy guide, paste URL with claim+ping truthful states,
token rotate), guided fast lane, script phone_* actions + one-time
claim, OAuth/auto-provisioning code and Config secret removed.
Pending: annotated deploy screenshots, fresh-account test.

## Status — 2026-12-12 evening (v0.11.3)
- Template Sheet created in musebridgeapp@gmail.com ("Muse Bridge
  Template", only file there), shared anyone-with-link-can-view, ID in
  Config.TEMPLATE_SHEET_ID, v0.11.3 built + installed, setup copy step
  live. Email picker picked moviebuzzlink@gmail.com; template copy
  made once under that account ("Copy of Muse Bridge Template").
- BLOCKER (Google multi-account glitch): Extensions → Apps Script
  fails with "Sorry, unable to open the file at this time" for every
  non-primary account (authuser=7/8), in both the template account
  and the test account. So the template has no bound script/tabs yet
  (copy has only Sheet1), and deploy/claim/ping/fast-lane could not
  be verified. Known workaround: incognito window signed in to ONLY
  that account, or make it the primary account. The deploy picture
  guide must include this.
- Apps Script API toggle in musebridgeapp was turned On to test,
  then back Off (verified).

## Status — 2026-12-12 later (v0.11.4)
- User direction: no incognito workaround for ordinary users; first
  turn ON Apps Script API, then write the script. Also the setup flow
  itself must make the USER turn it ON (real step, not a footnote).
- Done: Apps Script API toggle ON + verified in BOTH musebridgeapp
  (was Off) and moviebuzzlink (already On), left ON. Setup flow now
  has step "3 · Turn ON Apps Script API" (authuser settings link,
  toggle description, "I turned it ON" confirmation recorded per
  email); deploy/paste/fast-lane renumbered 4/5/6. v0.11.4 built on
  GitHub and installed on the phone via Termux direct download
  (no browser in front), version verified.
- Result of the test, honestly: Extensions → Apps Script STILL fails
  with "Sorry, unable to open the file at this time" in the template
  account even with the API ON (tried authuser link and /u/8/ path).
  script.google.com home opens fine under that account ("No
  projects"). So the API toggle alone does not fix the multi-account
  bound-script glitch; bound script/tabs, deploy, claim, ping,
  no-waste reuse and fast-lane verification remain UNVERIFIED.
  Next design question: standalone script project (editor home
  works) that creates/owns its Sheet on claim, avoiding the bound
  Extensions path entirely — needs user decision.

## Status — 2026-12-12 night (v0.12.0, standalone script)
- User decision: standalone script path; bound script/template copy
  dropped. New flow: pick Gmail -> turn ON Apps Script API ->
  standalone project at script.google.com/home (authuser link) ->
  paste bridge code (copy button in app) -> deploy -> paste URL ->
  claim. On claim the script creates its own "Muse Bridge" Sheet
  once (Info/Tokens/Requests/Log/Stream), stores the sheet ID in
  script properties, and retries reuse the same Sheet — no
  duplicates. Script version 0.5.0; unclaimed ping answers
  not_claimed instead of erroring.
- Template copy step and Config.TEMPLATE_SHEET_ID removed. The
  template Sheet in musebridgeapp@gmail.com is now unnecessary; it
  was NOT deleted — the owner can remove it if they wish (that
  account then holds nothing). The incomplete copy in the test
  account is likewise left for the owner to remove.

## Status — 2026-12-12 night (v0.12.1, picture guide)
- Real cropped screenshots, marked with numbered badges, now in the
  setup guide: API toggle row, Copy/Open buttons, New project,
  editor (with the owner's tip: do NOT tap inside the code text or
  it zooms big — tap outside it, then paste), project row, Deploy
  button. Images ~14-58 KB each in drawable-nodpi.
- Fresh journey progress: existing Muse Bridge project reused,
  code replaced with v0.5.0 and saved ("Saved to Drive").
  Deploy -> URL paste -> claim -> ping, no-waste reuse and
  fast-lane verification still pending (phone taken back by owner
  mid-flow; editor focus-zoom made Deploy taps unreliable).
- Remaining guide pictures to capture during that finish:
  New deployment menu, Web app/Anyone choice, Authorize/Allow,
  deployment URL copy, app URL paste.

## Evaluation — "Run only, no deploy?" (2026-12-12, owner idea)
- Current design: all traffic enters via doGet/doPost, which only exist
  at a deployed Web app URL. Run alone creates no URL, so neither the
  phone app nor Muse can reach the script. Deploy is what mints the URL.
- Alternative: Run once to authorize + setup() creates the Sheet, then a
  time-driven trigger polls the Sheet queue. But without a URL, nothing
  outside can write requests into that Sheet: the phone app has no Google
  permission (by design), and Muse has no access to the user's Sheet.
  A trigger alone cannot receive anything — some inbound door is still
  needed (deployed URL, or a shared Sheet/Firebase both sides can write).
- Trigger limits if used as the engine: minimum interval 1 minute,
  consumer quota ~90 min trigger runtime/day; latency would be up to
  ~1 min per hop vs seconds for the deployed URL + Firebase fast lane.
- Verdict: deploy step stays; it is one guided step with pictures.
  Run-only would trade that one step for ~minute-scale latency and
  still needs an inbound channel. Decision remains the owner's.

## Status — 2026-12-12 late (v0.12.2 installed, wizard verified)
- v0.12.2 installed via Termux (no browser download); wizard verified
  on screen: steps 1-6 on top, 1-2 ticked green, 3 highlighted,
  Back left / Next right, Next locked with reason until step done.
- Deploy menu opened in the editor; owner took the phone back before
  New deployment could be tapped. Deploy -> URL paste -> claim ->
  ping, remaining guide pictures, no-waste reuse and fast-lane
  verification still pending. Phone restored: timeout 30s,
  rotation OFF, Muse app in front.

## One-Name Reuse (owner's rule, named 2026-12-12)

The no-duplicate/reuse logic is called **One-Name Reuse**: every bridge
resource has one fixed name forever — Apps Script project "Muse Bridge",
Sheet "Muse Bridge", Firebase project "muse-bridge" (constants in
Config.kt). Setup looks for that exact name first and reuses it; creation
happens only when nothing with that name exists, always under the same
name. The per-email record with dates (SetupState) is internal
bookkeeping and is NOT shown to the user — simple steps only.
