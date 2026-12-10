# Apps Script bridge

`Code.gs` is the gatekeeper that lives in the owner's own Google
account, bound to the owner's "Muse Bridge" sheet.

## What it does

- `setup()` — creates the `Info`, `Tokens`, `Requests`, `Log` tabs.
- `doGet()` — public health check: `{ok, service, version}`.
- `doPost()` — token-authenticated actions:
  - `ping` — prove a token works; returns the token's label.
  - `request_connect` — create a pending connection request for the
    phone app; returns `request_id`.
  - `get_request` — poll a request's status/answer by id (only the
    same token label may read it). Pending requests expire in 5 min.

Tokens are never stored in plain text: the app writes only the
SHA-256 hash into the `Tokens` tab, with a label and a revoked flag.

## Deploy (manual test deployment)

1. Create a Google Sheet; open **Extensions → Apps Script**.
2. Replace the editor content with `Code.gs`; add `appsscript.json`
   via **Project Settings → Show "appsscript.json" manifest file**.
3. Run `setup()` once and approve the permissions.
4. **Deploy → New deployment → Web app**, execute as *Me*,
   access *Anyone*. Copy the web app URL.
5. Add a row to `Tokens`: your label, the SHA-256 hash of your test
   token, a date, `FALSE`.
6. Test:
   `curl -L -X POST <url> -d '{"token":"<plain>","action":"ping"}'`

In the real product this whole sequence is done by the Android app
through the Apps Script API (Step 3 of the roadmap); the manual path
exists so Step 1 can be tested on its own first.
