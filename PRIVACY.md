# Privacy

Short version: there is no developer server, no developer account,
no analytics, no ads and no crash reporting. The road between your
phone and your Muse runs through your own Google account.

## What data moves, and where

| Data | Destination | Notes |
|---|---|---|
| Screen content, UI-tree, screenshots, command results | Your Muse, through your own Firebase Realtime Database | Encrypted with AES-256-GCM keyed by your token before transport; the database holds ciphertext |
| Commands from your Muse | Your phone, same road back | Only from a caller holding a pair you issued |
| Token (pair) | Only the caller you hand it to | Stored encrypted on the phone (Android KeyStore); your bridge script stores a hash, not the token |
| Setup state, token list, activity log | A Sheet and Apps Script in your own Google account | Created during guided setup, owned by you; old log rows are trimmed automatically (last 200 kept) |
| On-phone usage log | Stays on the phone | Last 200 lines, readable in the app |
| Update checks | GitHub Releases | The request identifies the app; no phone content is sent |
| Optional public MQTT transport | HiveMQ/EMQX public broker, only if you choose it | Ciphertext plus connection metadata; Firebase in your own account is the default and recommended road |

## What never happens

- No data is sent to the developer. There is no server of ours to
  send it to.
- No analytics, advertising or crash-reporting SDK is included in
  the app. Setup turns Google Analytics **off** in the Firebase
  project it helps you create.
- Password fields are masked in the UI-tree and never read out to a
  caller.
- The app does not read your messages, contacts, photos or files on
  its own. Your Muse can only see what the control paths you
  enabled let it reach, when it asks.

## Your controls

- **Revoke** any token in the app and that caller loses access
  immediately. Tokens also expire after 30 days without use.
- **Turn the bridge off** from its permanent notification; the
  phone stops answering until you turn it back on.
- **Choose the control path** — Accessibility, ADB or Shizuku — and
  enable only what you need. Turning a path off in Android settings
  removes that capability at once.
- **Delete your side anytime:** the Firebase project, the Apps
  Script and the Sheet live in your Google account, under your
  control. Uninstalling the app removes its on-phone data; app data
  is excluded from Android backups.

## Third parties you choose

Google (Firebase, Apps Script, Sheets) processes the transport and
logs inside your own account, under Google's terms. GitHub serves
the app download and update checks. If you pick the optional public
MQTT broker, that operator sees ciphertext and metadata. Your Muse
receives what it requests from your phone, under the terms of the
service you use it through.
