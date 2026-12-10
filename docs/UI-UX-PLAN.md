# Muse Bridge — Icon, UX and UI Design Plan

_Written 2026-12-10 after the owner installed v0.1.0 and sent screenshots of the
launcher icon, the home screen and the Termux SSH guide screen._

## What the screenshots showed

**Working well**
- The app installs, opens, and the Guide screen's "Test sshd" button really
  works — it reported `sshd is UP — banner: SSH-2.0-OpenSSH_10.6`.
- The launcher icon reads clearly at home-screen size.

**The one real problem**
- **Readability.** On the owner's phone (MIUI dark mode), Android's force-dark
  flipped the app's background to dark but left the app's hard-coded dark text
  dark — titles and body text are barely visible in both screenshots. Buttons
  (grey with white text) survived; plain text did not.

Everything below follows from those two facts: keep what works, fix contrast
first, then polish.

---

## 1. Icon plan

Current icon: teal gradient square, two phone shapes joined by bridge arcs,
keyhole/token in the centre.

- **Keep the concept and colours.** It is recognisable and matches the app's
  identity ("two devices, one bridge, one key").
- **Adaptive-icon safety:** move the artwork fully inside the centre ~66%
  safe zone so circle/squircle masks on different launchers never crop the
  phones or the arc.
- **Small-size test:** at 48dp the keyhole detail nearly disappears. Make the
  two phone shapes and the arc bolder (thicker strokes, more contrast between
  the phones and the background) so the icon still reads at smallest size.
- **Themed icon (Android 13+):** add a monochrome variant so the icon tints
  correctly when the user enables themed icons.
- **One icon everywhere:** same artwork for launcher, in-app header and the
  GitHub repo, all builds signed with the one project keystore as always.

## 2. UI plan (look and feel)

### Root fix — the app owns its colours
- The app must never rely on system force-dark again: set
  `android:forceDarkAllowed="false"` and paint **every** background and text
  from the app's own palette, in both themes.
- Ship an explicit **dark theme and light theme** (follow system), both
  checked for **WCAG AA contrast (≥ 4.5:1)** for body text.

### Palette (taken from the icon)
| Role | Dark theme | Light theme |
|---|---|---|
| Background | `#0E1A1C` deep slate-teal | `#F4F8F8` |
| Surface / card | `#173034` | `#FFFFFF` |
| Primary (buttons, links) | `#2DD4BF` teal | `#0D7377` |
| Primary gradient | `#0B5563 → #14B8A6` (icon gradient) | same |
| Text primary | `#EAF6F4` | `#10201F` |
| Text secondary | `#9FB8B3` | `#4A5D5A` |
| Success | `#4ADE80` | `#15803D` |
| Error | `#F87171` | `#B91C1C` |

### Type and spacing
- Title 24sp bold, section headers 17sp semibold, body 15sp, small 13sp.
- Line height ~1.35×; 8dp spacing grid; screen padding 20dp; cards with
  14dp rounded corners and 16dp inner padding.
- Buttons: minimum height 52dp, full width, rounded 12dp. Primary = teal
  fill with dark text; secondary = transparent with teal outline and text.

### Components to build once and reuse
- **Status card** (top of Home): coloured dot + one-line state + detail line.
- **Step card** (Guide): big number, title, body, and a **Copy** button for
  every command (`pkg install openssh`, `sshd`, …) so nobody types them.
- **Token row** (Tokens): label, masked token, Copy and Revoke actions.
- **Usage row** (Usage): caller label chip + action + time.
- **Empty state:** one friendly line + the single next action, never a
  blank screen.

### Screen-by-screen
- **Home:** status card first (server state + sshd state, both live —
  the sshd check that already works moves here too), then one primary
  action for the current state, then Tokens / Usage / Guide as list rows
  with icons and chevrons instead of four equal grey buttons.
- **Guide:** step cards; the sshd test result appears inline inside its
  step, green on success, red with a "what to check" hint on failure;
  the test also runs automatically when the screen opens.
- **Tokens / Usage:** real lists from Step 3, styled as the rows above;
  until then they keep honest placeholder text in the new style.

## 3. UX plan (flow and behaviour)

- **One clear state at a time.** Home always answers "where am I?":
  Not set up → Setting up… → Ready → Connected. No screen shows controls
  that cannot work yet.
- **First-run wizard (with Step 3):** Sign in with Google → automatic
  setup (sheet + script) with a progress list → Done, token shown with
  Copy / QR. Three screens, no dead ends, Back always safe.
- **Fewer taps, no typing:** every command and the token pair are
  copyable; the token pair is also shown as a QR code to hand to Muse.
- **Feedback for every action:** button presses show progress in place;
  success/failure is stated in words and colour, never silent.
- **Language:** English UI with a Bengali toggle in Settings later
  (owner's call — the design must keep strings in one file so this is
  a translation job, not a rewrite).
- **Touch and reading comfort:** targets ≥ 48dp, nothing important below
  13sp, works with system font scaling turned up.

## 4. Order of work

| Phase | What | When |
|---|---|---|
| **A — Readability fix** | Own palette, force-dark off, dark+light themes, contrast pass on all 4 screens | v0.1.1, before any new feature |
| **B — Polish** | Status card on Home, step cards + copy buttons in Guide, list-row navigation, icon safe-zone + monochrome variant | v0.2 |
| **C — Real flows** | First-run wizard, Tokens and Usage real UI | together with Step 3 |

## 5. How each phase is verified
- Screenshots of every screen in **both** themes on the owner's phone.
- Contrast numbers recorded for text/background pairs (target ≥ 4.5:1).
- Icon checked at 48dp, 72dp and in circle + squircle masks.
- APK size re-checked after each phase (budget: release stays < 1 MB).
