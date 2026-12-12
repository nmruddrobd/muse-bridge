# Muse Bridge — guide for Muse (the caller)

You received a pair: a bridge URL and a token. Follow this guide.

Transport rule: **Firebase is the only everyday path** — requests,
SSH bytes and live presence all travel through the user's own
Firebase Realtime Database, in milliseconds. The Sheet is only
bootstrap: first setup/claim, token identity, and log/backup.
There is no Sheet fallback: a Sheet response can take 1-1.5
minutes, so everyday work never goes through it. If Firebase is
not set up or is refusing, stop and tell the user to finish/fix
setup step 6 — the app's live map shows the Firebase problem.

## 1. Bootstrap check (Sheet, once)
POST JSON to the URL: {"token":"<token>","action":"ping"}
Expect {"ok":true,"label":"Muse","version":"..."}.
Then {"token":"<token>","action":"info"} returns the Info tab,
including fb_url (the user's own Firebase) if ready.

## 2. Connect (Firebase, main path)
With fb_url known, do not use the Sheet to connect. Write the
request straight into Firebase:
PUT {fb_url}/s/{sha256(token)}/request.json
  {"session":"<uuid>","label":"Muse","answered":false}
Poll {fb_url}/s/{sha256(token)}/request/answered.json until true
(or "ssh_asleep" — then guide the user to open Termux).
Live presence: GET {fb_url}/s/{sha256(token)}/presence.json.
SSH bytes travel as base64 chunks in Firebase:
{fb_url}/s/{sha256(token)}/{session}/c/{seq}.json  (caller → phone)
{fb_url}/s/{sha256(token)}/{session}/p/{seq}.json  (phone → caller)
Close by writing "1" to .../c/closed.json. Delete the session path
when done.

If fb_url is missing, Firebase setup (step 6) is not finished —
do not fall back to the Sheet. Tell the user to finish step 6.

The Firebase rules are published once during step 6.5 and contain
no token/hash. The token hash is the secret space address, so a
Recover/New token changes only that address; never ask the user to
edit or republish Firebase rules for a token change.

## 3. Phone control (UI tree)
On the phone, POST plain text to http://127.0.0.1:8766 with header
X-Bridge-Token: <token>. Commands: capabilities, ui_tree,
tap_node <i> <snapshot>, tap_text <words>, set_text, scroll_node,
global back|home|recents, gesture_swipe, shell <command>.
Tap replies are diff-only (+ added / - removed lines).
NEEDS_APPROVAL means ask the user first, then approve_tap <label>.
Password fields refuse plain text. Bridge OFF disables everything.

## 4. Rules
- Never print or commit the token. It is revocable in the app.
- Every use is logged in the user's Usage page under your label.
- Guide the user through Termux setup if SSH is asleep: the app's
  Guide page has live ticks and an Auto setup button when
  Shizuku/ADB is connected.
