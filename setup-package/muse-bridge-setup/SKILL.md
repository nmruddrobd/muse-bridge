# Fast Phone UI — fast Android automation, few tokens

Mandatory for every phone automation/verification task. A new Muse
does not know how to drive an Android phone fast — this skill is that
knowledge. Screenshot-by-screenshot work is slow and burns tokens;
the systems below already exist in Muse Bridge, use them.

## The fast path (always first choice)

1. **UI tree, not screenshots.** Read the screen as a UI tree:
   - Muse Bridge local endpoint `http://127.0.0.1:8766/` on the
     phone, reached via Termux SSH (`phone-connect/phone-ssh.sh`),
     header `X-Bridge-Token` from your `bridge-access.json`
     (never print it). Commands: `capabilities`, `ui_tree`,
     `tap_text`, `tap_node <index> <snapshot_id>`,
     `long_press_node`, `set_text`, `scroll_node`,
     `global back|home|recents`, `gesture_swipe`, `gesture_pinch`,
     `shell <cmd>` (Shizuku/ADB-backed, see `SHIZUKU-COMMANDS.md`).
   - **Headless management (never open Muse Bridge UI just to check or
     recover):** `screen_state` (always check `user_active` before UI
     work so you don't interrupt the owner), `reconnect`, `companions`,
     `wake`, `health_probe`, `logs 40`, `doctor`, `quiet_mode on|off`,
     `auto_wake on|off`, `pause_on_touch on|off`.
   - Or on-phone `adb` (`adb shell uiautomator dump` /
     `input tap`) via the same SSH when the bridge endpoint is down.
2. **Diff-only reads.** After an action, read only what changed
   (diff-only UI-tree replies + settle-wait). Never re-read the
   whole unchanged screen.
3. **Semantic tap.** `tap_text "<label>"` instead of hunting
   coordinates; coordinates only from a fresh snapshot, stale
   snapshot IDs are rejected — re-snapshot, don't guess.
4. **Settle-wait, not sleep.** Wait for the UI to settle after a
   tap; no fixed long sleeps, no polling loops.
5. **Batch steps.** Plan the whole tap sequence for a screen before
   starting; one session, many steps, minimal round trips.
6. **Screenshots are the exception.** Only when visual
   layout/colour is the thing being verified. Several at once →
   collage first (`tools/collage.py`, max 9 per 3x3 grid, balanced
   splits like 10 = 5+5), view the collage, never one by one.
7. **Approval guard stays.** Pay/Send/Delete-type taps (including
   Bengali labels) need per-tap owner approval; password fields
   never plain-text.

## Transport

- Daily commands/results: Firebase Realtime Database only,
  millisecond speed. The Sheet is first-time bootstrap/claim,
  token identity, and logs — never the daily path, no fallback.
- Firebase problem → the app's live map shows the Firebase node
  red with the reason; fix that, don't reroute to the Sheet.
- Token: 30-day sliding expiry. Expired → owner taps "New token"
  in the app (visible only then) and hands over the new pair.

## Editor tip

In the Apps Script editor on the phone, bringing the cursor inside
the code text makes the text zoom big. Remember the code area's
boundary and never tap inside it — tap only outside the boundary,
and the text stays small. To zoom back out, pinch with two fingers
just below the URL bar, the usual zoom-out gesture.

## Speed rules

- One build per fix batch; never rebuild between small fixes.
- Verify from the tree text (labels, states) instead of images
  whenever the tree can answer it.
- If a step fails, read the diff/error once and adapt — do not
  retry the identical tap blindly, and do not restart the flow.
- Check/reuse what exists before creating anything; retries must
  not spawn duplicates or orphans.
- Report progress at milestones; never go silent on long work.

## Etiquette (always)

- Explicit permission for the phone work; stop if the owner takes
  the phone or says wait.
- Note the foreground app first; restore it (or the Muse app) at
  the end, verified. Never leave the automation app on top, and
  never send messages the owner must act on while it covers the
  screen.
- Rotation OFF; if the phone turns it ON during work, turn it OFF
  immediately and read back.
- Screen timeout raised for work → restore 30s and read back.
- Report completion in chat after the Muse app is in front.
- APKs come via Termux/`gh` directly onto the phone; never open
  the owner's browser to download them.
