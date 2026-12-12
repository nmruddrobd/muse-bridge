# Shizuku / ADB shell — commands you can take directly

When Shizuku or the app's built-in ADB client is connected, the
bridge endpoint accepts `shell <cmd>` and runs it with shell
privileges. Check `capabilities` first — only use the shell when
the phone reports it. Accessibility (UI tree + tap_text) is the
universal baseline; Shizuku/ADB are optional power tiers. The app
never requests root.

## Everyday commands

```sh
# Screen / input
input tap <x> <y>
input swipe <x1> <y1> <x2> <y2> <ms>
input keyevent 4            # Back   (3=Home, 187=Recents, 66=Enter)
input text 'hello'          # spaces need %s
uiautomator dump /sdcard/window_dump.xml

# Apps / activities
am start -n <package>/<activity>
am force-stop <package>
pm list packages | grep <name>
dumpsys window windows | grep -i mCurrentFocus
dumpsys power | grep -i wakefulness

# Settings (read back after every change)
settings get system screen_off_timeout
settings put system screen_off_timeout 30000
settings get system accelerometer_rotation
settings put system accelerometer_rotation 0
settings get secure enabled_accessibility_services

# Permissions / app ops
pm grant <package> <permission>
cmd appops set <package> <op> allow

# Screenshot (exception path only — see SKILL.md)
screencap -p /sdcard/shot.png

# Termux auto-setup (what the app's Guide button sends)
am start -n ai.antigem/.app.TermuxActivity
input text 'pkg install openssh -y; sshd'
input keyevent 66
```

## Rules

- Read back every setting you change; restore timeout (30s) and
  rotation (OFF) when the work ends.
- Approval guard still applies: a shell command must never be
  used to bypass per-tap approval for Pay/Send/Delete actions,
  and never type into password fields.
- Prefer `tap_text`/UI tree over raw `input tap` coordinates.
- One command batch per screen where possible; read the error
  once and adapt instead of blind retries.
