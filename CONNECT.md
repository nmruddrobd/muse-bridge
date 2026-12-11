# Muse Bridge — guide for Muse (the caller)

You received a pair: a bridge URL and a token. Follow this guide.

## 1. Check the bridge
POST JSON to the URL: {"token":"<token>","action":"ping"}
Expect {"ok":true,"label":"Muse","version":"..."}.
Then {"token":"<token>","action":"info"} returns the Info tab,
including fb_url (the user's own Firebase fast lane) if ready.

## 2. Connect (fast lane first)
POST {"token":"<token>","action":"request_connect",
"payload":"{\"session\":\"<uuid>\",\"transport\":\"fast\"}"}
Poll {"action":"get_request","id":"<id>"} until status is answered.
SSH bytes then travel as base64 chunks in the user's Firebase:
{fb_url}/s/{sha256(token)}/{session}/c/{seq}.json  (caller → phone)
{fb_url}/s/{sha256(token)}/{session}/p/{seq}.json  (phone → caller)
Close by writing "1" to .../c/closed.json. Delete the session path
when done. If fast lane is unavailable, fall back to sheet-stream
(actions send_chunk / get_chunks / close_session).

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
