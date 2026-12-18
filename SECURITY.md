# Security

Muse Bridge gives a caller — normally your own Muse — control of
your phone. That is the point of the app, and it is also the risk.
This page states the model and its limits plainly, so you (or your
Muse, auditing the code) can judge it without marketing.

## Reporting a problem

Email **musebridgeapp@gmail.com** with what you found. Please do not
post exploit details, tokens, or pairs in a public issue. If the
problem involves a token you handed out, revoke that token in the
app first, then report.

Only the current release is supported with fixes.

## Who can control the phone

- A caller needs a **pair**: your bridge link plus a named token you
  created in the app and handed over yourself. There is no developer
  account, no master key, and no server of ours that can issue
  commands.
- Tokens are named per caller, expire after 30 days without use
  (use extends them), and can be revoked in the app at any time.
  Revoking takes effect on the bridge script immediately.
- On the phone, secrets are stored encrypted with a key held in the
  Android KeyStore; only ciphertext sits in app preferences. The app
  sets `allowBackup="false"`, so its data is excluded from Android
  backups.
- Your bridge script (running in your own Google account) stores a
  **hash** of each token, not the token itself.
- Treat a pair like a password: whoever holds it can use every
  control path you enabled. If you suspect a pair leaked, revoke it
  and issue a new one.

## Safety rule: use a new or unused Gmail account

Set Muse Bridge up with a **new Gmail account made for it, or an
unused Gmail account** you don't rely on for anything else — not your
main personal account. Your bridge script, Sheet, Firebase project
and Drive transfer chunks all live in that account. Keeping it
separate means a problem there can never touch your personal mail,
photos, or files, and you can retire the whole bridge by retiring
that one account.

## Transport

- Commands and replies travel through **your own** Firebase Realtime
  Database, set up in your Google account during guided setup. The
  Apps Script in your account handles identity, tokens and logs; a
  Sheet in your account holds the log.
- Session bytes are encrypted end to end with AES-256-GCM, keyed by
  SHA-256 of the token, before they touch the transport. The
  database therefore holds ciphertext, not your screen content.
- An "Other server" (public MQTT broker) choice exists in the
  app's server picker, but it is **not active yet**: choosing it
  only records the preference. Firebase in your own account is
  the only working transport today.
- The local UI-tree endpoint binds to `127.0.0.1` only and requires
  the token. Termux SSH is key-authenticated and also reached
  locally through the bridge.
- Large files (> 500 KB) travel through **your own** Google Drive
  (`drive.file` scope inside your Apps Script; no OAuth client in the
  phone app) in `enc2` 1 MB AES-256-GCM frames, requiring your
  approval (`BulkApprovalOverlay` or notification) unless you opt into
  a 15-minute session pass or turn off the prompt in Settings. Each
  Drive chunk is permanently deleted after `ack`.
- Owner-only Apps Script actions (`set_recovery`, `rotate_token`,
  `token_add`, `token_revoke`, `token_remove`, `set_info`,
  `tokens_list`, `usage_log`, `phone_status`, `drive_init`,
  `drive_share`, `drive_delete`) require the phone-only
  `recovery_secret` (once `RECOVERY_HASH` is set), so a caller holding
  the `Muse` pair cannot invoke them.

## Approval guard — what it does and does not do

- UI taps whose label matches sensitive words (Pay, Send, Delete,
  Buy, Install, Sign in, and similar, in English and Bengali) are
  blocked until you approve: the app shows you a short code, and the
  tap proceeds only when that code comes back through your Muse.
  Approval is single-use and tied to that tap's label.
- Password fields are masked in the UI-tree and are never typed into
  by the automation path.
- Limits, honestly: the guard is a **word-list check**, not a proof.
  A sensitive action with an unusual label can slip past it, and a
  harmless tap can be stopped by it. It covers UI taps only — it
  does not limit shell (ADB/Shizuku) or SSH commands from a caller
  you already trusted with a pair. Only enable the power paths you
  actually need.

## Updates

- The app checks GitHub Releases for updates and shows you the
  release notes. Nothing installs silently: you tap **Update now**,
  then confirm Android's own install dialog.
- Every build is signed with the same signing key, held by the
  maintainer. Android refuses an update signed with a different key,
  and the app only offers builds newer than the installed one.
- The app verifies the download before installing: the SHA-256
  digest GitHub publishes for the release asset must match the
  downloaded bytes, the download host must be GitHub over HTTPS,
  and Android's same-signer rule applies on top.
- Trust limit: a future release is only as trustworthy as the
  maintainer and the signing key. Read the release notes before
  updating, and let your Muse audit the diff if you want more than
  our word.

## Known limitations

- **Prompt injection is a real risk of any phone-control setup.**
  Text on your screen, in messages or in email can try to talk your
  Muse into actions you did not ask for. The approval guard blunts
  the most sensitive taps; it cannot remove this risk.
- Presence can go stale if the phone kills the service; a green
  node is a recent report, not a guarantee. Callers are told to
  treat presence older than 120 seconds as offline (see
  CONNECT.md).
- There is no independent security audit yet. The README invites
  your own Muse to audit the code before you install — please do.
