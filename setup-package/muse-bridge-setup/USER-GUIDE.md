# Fast Phone UI — user guide (for another agent)

Hand this package to any agent and it can automate the phone
fast, with few tokens. The core skill file is `SKILL.md`; start
with `README-SETUP.md` for automatic setup.

## The idea in one line

Don't tap by looking at screenshots — read the screen as a
**UI tree**: every label/button as text with its tap centre, tap
by name, and after each action read only **what changed**. Faster,
cheaper, fewer wrong taps.

## Steps

### 1. Connect
- **Muse Bridge endpoint:** `http://127.0.0.1:8766/` on the
  phone, header `X-Bridge-Token` (from your `bridge-access.json`;
  never print/commit it), reached via Termux SSH.
- **On-phone adb:** via the same SSH, `adb shell uiautomator
  dump` and `adb shell input tap x y`.
- Daily transport is Firebase only; the Sheet is bootstrap/log.

### 2. Read the screen
- `ui_tree` returns a snapshot: index, text, class, centre
  coordinates, flags, and a `snapshot_id` per node list.
- Never re-read the whole screen — take the diff-only reply
  after each action.

### 3. Tap
- First choice, semantic: `tap_text "Settings"`.
- No label? `tap_node <index> <snapshot_id>` from a fresh
  snapshot. Stale snapshot IDs are rejected — re-snapshot.
- After a tap: settle-wait, not fixed sleep, then read the diff.

### 4. Other commands
- `long_press_node`, `set_text`, `scroll_node`
- `global back|home|recents`, `gesture_swipe`, `gesture_pinch`
- `capabilities` — learn what this phone can actually do first
- `shell <cmd>` — Shizuku/ADB shell, see `SHIZUKU-COMMANDS.md`

### 5. Screenshots — when
Only when colour/layout itself is being verified. Several at
once: build one grid collage first (`tools/collage.py`, max 9
per 3x3, balanced splits), view that, never one by one.

## Safety and etiquette

- Explicit owner permission before phone work; stop if the
  owner takes the phone or says wait.
- Per-tap approval for Pay/Send/Delete (Bengali labels too);
  password fields never plain-text.
- Note the foreground app first; restore it (or Muse) at the
  end, verified — never leave the automation app on top.
- Rotation OFF; if it turns ON, turn OFF immediately, read back.
- Timeout raised for work → restore 30s, read back.
- Token/secret: never print, commit, or send in chat.
- Reuse before create: one fixed name per resource, no
  duplicates or orphans from retries.

## Speed checklist

- [ ] Reading the tree, not screenshots
- [ ] Diff-only reads, not the whole screen
- [ ] `tap_text` wherever possible
- [ ] Settle-wait, not fixed sleep
- [ ] Batching one screen's steps
- [ ] Fixes batched into one build
- [ ] On failure: read the error once, change path, no blind retry
