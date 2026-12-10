# Muse Bridge — Privacy Policy

_Last updated: 2026-12-10_

Muse Bridge is a personal app that connects your own phone to callers
you name (for example, your own AI assistant). It has no developer-run
server, no relay, and no VPS in between.

## What the app does with your Google account

When you sign in and run setup, the app uses the permissions you grant
only to, inside **your own** Google account:

- create a Google Sheet that acts as the bridge's notice board
  (device info, caller tokens stored as SHA-256 hashes, connection
  requests, and a usage log), and
- create and deploy a Google Apps Script bound to that sheet, which
  checks caller tokens and records who used the bridge and when.

## What data is collected

None by the developer. The app does not send your data to the
developer or to any third party. Everything the app creates stays in
your Google account, under your control. Caller tokens are generated
on your phone; only their SHA-256 hashes are written to your sheet.
You can revoke any token, delete the sheet, or remove the app's access
at any time from your Google Account permissions page.

## Contact

Use the support email shown on the Google consent screen.
