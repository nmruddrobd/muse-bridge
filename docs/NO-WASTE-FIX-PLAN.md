# No-Waste Fix Plan — create once, reuse always

Written 2026-12-12 after the Google-account cleanup found 11 orphan
fast-lane Cloud projects and 6 Muse Bridge Sheets. Root cause, verified
in code: creation points never search for an existing resource first, and
half-created resources are not recorded, so every retry creates a new one.

## The rule

1. **Search before create.** Nothing is created until the app has looked
   for an existing one (local store first, then the user's Drive/account).
2. **Record immediately.** The moment a resource exists, its ID is saved
   locally — before the next step, not after all steps succeed.
3. **Resume, don't restart.** Setup is a checklist of steps with saved
   state; a retry continues from the first unfinished step.
4. **Failures clean up or confess.** A half-created resource is either
   finished on retry, deleted, or shown to the user as incomplete —
   never silently abandoned.
5. **Sign-out forgets credentials, not resources.** Resource IDs are kept
   per email so signing back in reuses the same Sheet/project.

## Creation points found in code (2026-12-12 audit)

| Resource | Where | Guard today | Hole |
|---|---|---|---|
| Spreadsheet | `GoogleApi.createSheet`, called in `SetupActivity.runSetup` | `Store.isSetUp` check at setup start | Fail before IDs are saved → retry creates another; sign-out wipes IDs → new Sheet; no Drive search |
| Apps Script project | `GoogleApi.createScriptProject` | none | Same retry/sign-out holes; orphan scripts |
| Script version + deployment | `GoogleApi` POST versions/deployments | none | Retry can stack versions/deployments on the same script |
| Cloud project | `FirebaseSetup.provision` — random `muse-bridge-<suffix>` every call | none | Every call = new project; 5 call sites, none checks `fb_project` |
| Firebase / RTDB instance | `FirebaseSetup.provision` steps 2–4 | retry loops inside one call | Fail after project create → orphan project; next call starts over with a new project |

## Fixes, in order

### 1. Setup state machine (foundation for everything else)
- Persist per-email setup state: email, sheetId, scriptId, scriptUrl,
  fbProject, fbUrl, and a step checklist (sheet ✓, seeded ✓, script ✓,
  uploaded ✓, deployed ✓, ping ✓, fast lane ✓).
- Save each ID **immediately** after its create call returns.
- `runSetup` becomes "resume setup": read state, skip finished steps,
  run only what's missing. Safe to tap any number of times.

### 2. Sheet: search before create
- Before `createSheet`, search Drive for an existing "Muse Bridge"
  spreadsheet owned by the signed-in account (name + app marker in the
  Info tab). Found → adopt it (verify tabs/token, repair if needed).
- Only create when search finds nothing.
- Sign-out keeps the per-email resource map; only tokens are wiped.

### 3. Script + deployment: one per Sheet
- Script project is bound to the Sheet; before creating, check saved
  scriptId and the Sheet's bound script. Reuse if present.
- Deployment: list existing deployments first; update/reuse the live one
  instead of stacking new deployments on retry. New version only when
  script source actually changed (hash check).

### 4. Fast lane: reuse the project
- `provision()` first reads saved `fb_project`. Present → resume from
  whichever sub-step is missing (addFirebase / RTDB / rules), never
  create a second project.
- No saved project → search the account for an existing `muse-bridge-*`
  project with our marker before creating; adopt if found.
- Random suffix only for the very first creation, then saved forever.
- All 5 call sites go through one guarded entry point
  (`ensureFastLane()`), so no path can bypass the check.

### 5. Failure handling
- Any step that fails leaves state saved, so the next tap resumes.
- If a resource was created but cannot be completed or adopted, offer
  one-tap delete of that exact resource — shown to the user, never silent.
- Setup screen shows what already exists ("Sheet ✓ found, reusing")
  instead of pretending to start from zero.

### 6. New-design note
The app is moving to email-picker identity (no OAuth client, no sensitive
scopes), so some creation points above may be replaced by the
copy-template/manual flow. The rule still applies to whatever replaces
them: search first, record immediately, resume, clean up.

## Verification checklist (before calling it fixed)
- [ ] Run setup twice in a row → second run creates nothing new
- [ ] Kill the app mid-setup at each step, retry → resumes, no duplicates
- [ ] Sign out, sign back in, run setup → same Sheet/project reused
- [ ] Delete the Sheet in Drive, run setup → exactly one new Sheet
- [ ] Fast lane button tapped 3× → one project total
- [ ] Drive/Cloud console checked by hand: counts unchanged after retries
