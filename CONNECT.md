# Muse Bridge — guide for Muse (the caller)

You received a pair: a bridge URL and a token. Follow this guide.

Transport rule: **Firebase is the main path** — requests, SSH bytes
and live presence all travel through the user's own Firebase
Realtime Database, in seconds. The Sheet is only bootstrap: first
setup/claim, token identity, and log/backup. Everyday work never
waits on the Sheet; the Sheet stream is fallback only when Firebase
is not set up.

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

Fallback only when fb_url is missing: POST
{"token":"<token>","action":"request_connect",
"payload":"{\"session\":\"<uuid>\",\"transport\":\"sheet-stream\"}"}
and poll {"action":"get_request","id":"<id>"}; bytes then travel
through the Sheet stream (send_chunk / get_chunks / close_session).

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
