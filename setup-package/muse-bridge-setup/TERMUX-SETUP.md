# Termux + sshd setup on the phone

The Muse Bridge app guides the owner through this (Guide page,
with copyable commands and a live sshd test). With Shizuku/ADB
connected, the app can even send the install command itself.
A new Muse only verifies — never create duplicates, reuse what
is already installed.

## What gets installed (owner taps, app guides)

1. Termux (or the owner's Termux-based app) on the phone.
2. SSH server package, in Termux:

   ```sh
   pkg install openssh -y
   sshd            # listens on port 8022
   ```

   One-line form the app copies for the owner:
   `pkg install openssh -y; sshd`
3. Optional packages, only if a task needs them (check first,
   reuse what exists):

   ```sh
   pkg install python nodejs android-tools gh
   ```

   - `python` — helper scripts on the phone
   - `nodejs` — JS tooling in Termux
   - `android-tools` — on-phone `adb`
   - `gh` — GitHub CLI (APKs land via Termux/`gh`, never via the
     owner's browser)

## Connecting from Muse

- Fill the placeholders in `phone-connect/phone-ssh.sh`
  (PHONE_HOST / PHONE_USER / PHONE_PORT=8022 / key path) with the
  owner's phone values, then test: `./phone-ssh.sh 'echo ok'`.
- If SSH dies, first ask whether Termux/sshd is still running —
  closing Termux kills sshd, and reopening Termux alone does not
  restart it until `sshd` runs again.
- Uninstall path (app shows it in a red danger zone at the bottom
  of Termux setup, only when SSH is actually installed):
  `pkg uninstall openssh`.

## What Muse Bridge itself needs on the phone

- Accessibility service ON (universal UI-control baseline; the
  app guides the owner to Settings and verifies live).
- Optional power tiers: Shizuku, and/or the app's built-in ADB
  client pairing with the phone's own adbd. Both are offered in
  the app; neither is required.
- The app reports its real capabilities (`capabilities` command)
  so Muse picks the route per phone instead of assuming.
