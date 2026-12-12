package com.musebridge.muse_bridge

/** The Apps Script bridge source, embedded so setup can hand it to the
 *  user to paste into their standalone script project. Keep in sync
 *  with apps-script/Code.gs. */
object ScriptSource {
    const val CODE_GS = """/**
 * Muse Bridge — Apps Script bridge (Step 1)
 *
 * Standalone script project in the owner's account. On first claim
 * it creates its own "Muse Bridge" Sheet and remembers its ID in
 * script properties, so retries reuse the same Sheet. Deployed as a web
 * app that runs as the owner. External callers (e.g. Muse) hold only
 * this script's URL plus a personal token. The script:
 *   - validates the token (SHA-256 hash compared against the Tokens tab)
 *   - logs every call to the Log tab, under the token's label
 *   - writes connection requests to the Requests tab for the phone app
 *
 * The phone app holds no Google permission: it talks to this script
 * with the same token (phone_* actions) to poll requests, answer,
 * manage tokens and read the log. First run: the app "claims" a
 * fresh bridge once by writing its token hash; then claiming locks.
 *
 * Sheet layout
 *   Info:     key | value            (device name, created-at, version)
 *   Tokens:   Label | TokenHash | Created | Revoked (TRUE/FALSE)
 *   Requests: Id | Time | Label | Action | Status | Payload | Answer
 *   Log:      Time | Label | Action | Result
 */

var BRIDGE_VERSION = '0.5.2';
var SHEETS = {
  INFO: 'Info',
  TOKENS: 'Tokens',
  REQUESTS: 'Requests',
  LOG: 'Log',
  STREAM: 'Stream'
};
var HEADERS = {
  Info: ['Key', 'Value'],
  Tokens: ['Label', 'TokenHash', 'Created', 'Revoked'],
  Requests: ['Id', 'Time', 'Label', 'Action', 'Status', 'Payload', 'Answer'],
  Log: ['Time', 'Label', 'Action', 'Result'],
  Stream: ['Session', 'Seq', 'From', 'Data', 'Time']
};
/** Pending requests older than this are treated as expired. */
var REQUEST_TTL_MS = 5 * 60 * 1000;

/* ------------------------------------------------------------------ */
/* Setup — run once by the app (or manually) after deployment          */
/* ------------------------------------------------------------------ */

function ss_() {
  var props = PropertiesService.getScriptProperties();
  var id = props.getProperty('sheet_id');
  if (id) {
    try { return SpreadsheetApp.openById(id); } catch (e) { /* fall through */ }
  }
  var active = SpreadsheetApp.getActiveSpreadsheet();
  if (active) {
    props.setProperty('sheet_id', active.getId());
    return active;
  }
  // No-duplicate rule: before ever creating a Sheet, search Drive
  // for an existing "Muse Bridge" spreadsheet that already has a
  // Tokens tab and adopt it. A new Sheet is created only when the
  // account truly has none.
  try {
    var files = DriveApp.getFilesByName('Muse Bridge');
    while (files.hasNext()) {
      var f = files.next();
      if (f.getMimeType() !== MimeType.GOOGLE_SHEETS) continue;
      try {
        var cand = SpreadsheetApp.openById(f.getId());
        if (cand.getSheetByName('Tokens')) {
          props.setProperty('sheet_id', cand.getId());
          return cand;
        }
      } catch (e2) { /* not readable; keep looking */ }
    }
  } catch (e) { /* Drive search unavailable; fall through */ }
  return null;
}

function ensureSheet_() {
  var ss = ss_();
  if (!ss) {
    ss = SpreadsheetApp.create('Muse Bridge');
    PropertiesService.getScriptProperties()
      .setProperty('sheet_id', ss.getId());
  }
  return ss;
}

function setup() {
  var ss = ensureSheet_();
  Object.keys(HEADERS).forEach(function (name) {
    var sh = ss.getSheetByName(name) || ss.insertSheet(name);
    if (sh.getLastRow() === 0) {
      sh.appendRow(HEADERS[name]);
    }
  });
  // Remove the default empty sheet if it is still there and unused.
  var def = ss.getSheetByName('Sheet1');
  if (def && def.getLastRow() === 0 && ss.getSheets().length > 1) {
    ss.deleteSheet(def);
  }
  setInfo_('version', BRIDGE_VERSION);
  if (!getInfo_('created_at')) {
    setInfo_('created_at', new Date().toISOString());
  }
  return { ok: true, version: BRIDGE_VERSION };
}

/* ------------------------------------------------------------------ */
/* HTTP entry points                                                   */
/* ------------------------------------------------------------------ */

/** Health check — no token needed, reveals nothing private. */
function doGet() {
  return json_({ ok: true, service: 'muse-bridge', version: BRIDGE_VERSION });
}

/**
 * All real work goes through doPost with a JSON body:
 *   { "token": "<plain token>", "action": "ping" }
 *   { "token": "...", "action": "request_connect", "payload": "<text>" }
 *   { "token": "...", "action": "get_request", "request_id": "<id>" }
 */
function doPost(e) {
  // Chunk traffic must not queue behind the script lock (it caused
  // HTTP 400s under load); appendRow/read are safe enough unlocked.
  var peek = {};
  try { peek = JSON.parse((e && e.postData && e.postData.contents) || '{}'); } catch (err) {}
  var lock = null;
  if (peek.action !== 'send_chunk' && peek.action !== 'get_chunks') {
    lock = LockService.getScriptLock();
    lock.waitLock(20000);
  }
  try {
    var body = {};
    try {
      body = JSON.parse((e && e.postData && e.postData.contents) || '{}');
    } catch (err) {
      return json_({ ok: false, error: 'bad_json' });
    }

    if (body.action === 'claim') return claim_(body);

    var auth = authenticate_(body.token || '');
    if (!auth.ok) {
      log_(auth.label, body.action || '(none)', 'rejected: ' + auth.error);
      return json_({ ok: false, error: auth.error });
    }

    switch (body.action) {
      case 'ping':
        log_(auth.label, 'ping', 'ok');
        return json_({ ok: true, label: auth.label, version: BRIDGE_VERSION,
          duplicate_sheets: duplicateSheets_() });

      case 'info': {
        // Fast-space coordinates from the Info tab (fb_url etc.).
        var rows = sheet_(SHEETS.INFO).getDataRange().getValues();
        var info = {};
        for (var i = 1; i < rows.length; i++) {
          if (rows[i][0]) info[String(rows[i][0])] = String(rows[i][1] || '');
        }
        log_(auth.label, 'info', 'ok');
        return json_({ ok: true, info: info });
      }

      case 'request_connect':
        cleanupOld_();
        var id = Utilities.getUuid();
        sheet_(SHEETS.REQUESTS).appendRow([
          id, new Date().toISOString(), auth.label, 'connect',
          'pending', String(body.payload || ''), ''
        ]);
        log_(auth.label, 'request_connect', 'pending ' + id);
        return json_({ ok: true, request_id: id, status: 'pending' });

      case 'get_request':
        var req = findRequest_(String(body.request_id || ''));
        if (!req) {
          log_(auth.label, 'get_request', 'not_found');
          return json_({ ok: false, error: 'not_found' });
        }
        if (req.label !== auth.label) {
          log_(auth.label, 'get_request', 'forbidden_other_label');
          return json_({ ok: false, error: 'forbidden' });
        }
        var status = req.status;
        if (status === 'pending' &&
            Date.now() - new Date(req.time).getTime() > REQUEST_TTL_MS) {
          status = 'expired';
        }
        return json_({
          ok: true, request_id: req.id, status: status, answer: req.answer
        });


      case 'send_chunk': {
        // Caller -> phone data chunk (base64 of SSH ciphertext).
        // Not logged per chunk (would flood the Log tab).
        var session = String(body.session || '');
        if (!session) return json_({ ok: false, error: 'missing_session' });
        streamSheet_().appendRow([
          session, Number(body.seq || 0), 'caller',
          String(body.data || ''), new Date().toISOString()
        ]);
        return json_({ ok: true });
      }

      case 'get_chunks': {
        // Phone -> caller chunks with seq > after.
        var sess = String(body.session || '');
        var after = Number(body.after || 0);
        var rows = streamSheet_().getDataRange().getValues();
        var chunks = [];
        for (var i = 1; i < rows.length && chunks.length < 60; i++) {
          if (String(rows[i][0]) === sess && String(rows[i][2]) === 'phone' &&
              Number(rows[i][1]) > after) {
            chunks.push({ seq: Number(rows[i][1]), data: String(rows[i][3]) });
          }
        }
        chunks.sort(function (a, b) { return a.seq - b.seq; });
        return json_({ ok: true, chunks: chunks });
      }

      case 'close_session': {
        var cs = String(body.session || '');
        var reqRows = sheet_(SHEETS.REQUESTS).getDataRange().getValues();
        for (var j = 1; j < reqRows.length; j++) {
          if (String(reqRows[j][5]).indexOf(cs) !== -1 &&
              String(reqRows[j][4]) !== 'closed') {
            sheet_(SHEETS.REQUESTS).getRange(j + 1, 5).setValue('closed');
          }
        }
        log_(auth.label, 'close_session', cs);
        cleanupOld_();
        return json_({ ok: true });
      }

      case 'rotate_token': {
        // App regenerates its own token; old hash dies immediately.
        var newHash = String(body.token_hash || '');
        if (!/^[0-9a-f]{64}$/.test(newHash)) {
          return json_({ ok: false, error: 'bad_hash' });
        }
        var trows = sheet_(SHEETS.TOKENS).getDataRange().getValues();
        for (var ti = 1; ti < trows.length; ti++) {
          if (String(trows[ti][0]) === auth.label) {
            sheet_(SHEETS.TOKENS).getRange(ti + 1, 2).setValue(newHash);
            sheet_(SHEETS.TOKENS).getRange(ti + 1, 4).setValue(false);
            log_(auth.label, 'rotate_token', 'ok');
            return json_({ ok: true });
          }
        }
        return json_({ ok: false, error: 'label_not_found' });
      }

      case 'set_info':
        setInfo_(String(body.key || ''), String(body.value || ''));
        return json_({ ok: true });

      case 'phone_status':
        setInfo_('status', String(body.status || 'online'));
        setInfo_('last_seen', new Date().toISOString());
        return json_({ ok: true });

      case 'phone_poll': {
        cleanupOld_();
        var prows = sheet_(SHEETS.REQUESTS).getDataRange().getValues();
        var pending = [];
        for (var pi = 1; pi < prows.length; pi++) {
          if (String(prows[pi][4]) === 'pending') {
            pending.push({
              id: String(prows[pi][0]), time: String(prows[pi][1]),
              label: String(prows[pi][2]),
              payload: String(prows[pi][5])
            });
          }
        }
        return json_({ ok: true, pending: pending });
      }

      case 'phone_answer': {
        var arows = sheet_(SHEETS.REQUESTS).getDataRange().getValues();
        for (var ai = 1; ai < arows.length; ai++) {
          if (String(arows[ai][0]) === String(body.request_id || '')) {
            sheet_(SHEETS.REQUESTS).getRange(ai + 1, 5)
              .setValue(String(body.status || 'answered'));
            sheet_(SHEETS.REQUESTS).getRange(ai + 1, 7)
              .setValue(String(body.answer || ''));
            return json_({ ok: true });
          }
        }
        return json_({ ok: false, error: 'not_found' });
      }

      case 'phone_chunks': {
        var csess = String(body.session || '');
        var cafter = Number(body.after || 0);
        var crows = streamSheet_().getDataRange().getValues();
        var cchunks = [];
        for (var ci = 1; ci < crows.length && cchunks.length < 60; ci++) {
          if (String(crows[ci][0]) === csess &&
              String(crows[ci][2]) === 'caller' &&
              Number(crows[ci][1]) > cafter) {
            cchunks.push({ seq: Number(crows[ci][1]),
              data: String(crows[ci][3]) });
          }
        }
        cchunks.sort(function (a, b) { return a.seq - b.seq; });
        var rrows = sheet_(SHEETS.REQUESTS).getDataRange().getValues();
        var rstatus = '';
        for (var ri = 1; ri < rrows.length; ri++) {
          if (String(rrows[ri][5]).indexOf(csess) !== -1) {
            rstatus = String(rrows[ri][4]);
          }
        }
        return json_({ ok: true, chunks: cchunks, request_status: rstatus });
      }

      case 'phone_send': {
        var psess = String(body.session || '');
        if (!psess) return json_({ ok: false, error: 'missing_session' });
        streamSheet_().appendRow([
          psess, Number(body.seq || 0), 'phone',
          String(body.data || ''), new Date().toISOString()
        ]);
        return json_({ ok: true });
      }

      case 'tokens_list': {
        var lrows = sheet_(SHEETS.TOKENS).getDataRange().getValues();
        var list = [];
        for (var li = 1; li < lrows.length; li++) {
          if (!String(lrows[li][0])) continue;
          list.push({
            label: String(lrows[li][0]),
            created: String(lrows[li][2]),
            revoked: lrows[li][3] === true ||
              String(lrows[li][3]).toUpperCase() === 'TRUE'
          });
        }
        return json_({ ok: true, tokens: list });
      }

      case 'token_add': {
        var alabel = String(body.label || '').trim();
        var ahash = String(body.token_hash || '');
        if (!alabel || !/^[0-9a-f]{64}$/.test(ahash)) {
          return json_({ ok: false, error: 'bad_label_or_hash' });
        }
        sheet_(SHEETS.TOKENS).appendRow(
          [alabel, ahash, new Date().toISOString(), false]);
        log_(auth.label, 'token_add', alabel);
        return json_({ ok: true });
      }

      case 'token_revoke': {
        var vlabel = String(body.label || '');
        var vrows = sheet_(SHEETS.TOKENS).getDataRange().getValues();
        for (var vi = 1; vi < vrows.length; vi++) {
          if (String(vrows[vi][0]) === vlabel) {
            sheet_(SHEETS.TOKENS).getRange(vi + 1, 4).setValue(true);
            log_(auth.label, 'token_revoke', vlabel);
            return json_({ ok: true });
          }
        }
        return json_({ ok: false, error: 'label_not_found' });
      }

      case 'usage_log': {
        var urows = sheet_(SHEETS.LOG).getDataRange().getValues();
        var entries = [];
        for (var ui = 1; ui < urows.length; ui++) {
          entries.push({
            time: String(urows[ui][0]), label: String(urows[ui][1]),
            action: String(urows[ui][2]), result: String(urows[ui][3])
          });
        }
        return json_({ ok: true, entries: entries.slice(-200) });
      }

      default:
        log_(auth.label, body.action || '(none)', 'unknown_action');
        return json_({ ok: false, error: 'unknown_action' });
    }
  } finally {
    if (lock) lock.releaseLock();
  }
}


/** First-run claim: a fresh bridge (no active token) accepts exactly
 *  one claim writing the app's token hash, then locks forever.
 *  Re-claiming with the same hash is a no-op so retries are safe. */
/* ONE-NAME REUSE duplicate check: many Sheets can share the name
 * "Muse Bridge", but each has its own ID and only real bridges
 * carry the Tokens-tab marker. The app has no Drive permission,
 * so the script itself searches Drive, matches the marker, and
 * reports duplicates (with dates) to the app. It never deletes
 * anything. Cached for an hour to save quota. */
function duplicateSheets_() {
  var props = PropertiesService.getScriptProperties();
  var cached = props.getProperty('dup_check');
  if (cached) {
    try {
      var c = JSON.parse(cached);
      if (Date.now() - c.at < 3600000) return c.result;
    } catch (e) { /* recompute */ }
  }
  var mine = props.getProperty('sheet_id') || '';
  var others = [];
  try {
    var files = DriveApp.getFilesByName('Muse Bridge');
    while (files.hasNext()) {
      var f = files.next();
      if (f.getMimeType() !== MimeType.GOOGLE_SHEETS) continue;
      if (f.getId() === mine) continue;
      try {
        var cand = SpreadsheetApp.openById(f.getId());
        if (cand.getSheetByName('Tokens')) {
          others.push({
            created: f.getDateCreated().toISOString(),
            updated: f.getLastUpdated().toISOString()
          });
        }
      } catch (e2) { /* unreadable; skip */ }
    }
  } catch (e) { /* Drive unavailable */ }
  var result = { count: others.length, others: others };
  try {
    props.setProperty('dup_check',
      JSON.stringify({ at: Date.now(), result: result }));
  } catch (e) { /* cache is optional */ }
  return result;
}

function claim_(body) {
  var hash = String(body.token_hash || '');
  var label = String(body.label || 'Muse');
  if (!/^[0-9a-f]{64}$/.test(hash)) {
    return json_({ ok: false, error: 'bad_hash' });
  }
  setup(); // creates the Sheet once; retries reuse it via properties
  var rows = sheet_(SHEETS.TOKENS).getDataRange().getValues();
  for (var i = 1; i < rows.length; i++) {
    var revoked = rows[i][3] === true ||
      String(rows[i][3]).toUpperCase() === 'TRUE';
    if (String(rows[i][1]) === hash && !revoked) {
      return json_({ ok: true, already: true, label: String(rows[i][0]),
        duplicate_sheets: duplicateSheets_() });
    }
    if (String(rows[i][1]) && !revoked) {
      log_('UNKNOWN', 'claim', 'rejected: already_claimed');
      return json_({ ok: false, error: 'already_claimed' });
    }
  }
  sheet_(SHEETS.TOKENS).appendRow(
    [label, hash, new Date().toISOString(), false]);
  setInfo_('status', 'online');
  log_(label, 'claim', 'ok');
  return json_({ ok: true, label: label,
    duplicate_sheets: duplicateSheets_() });
}

/* ------------------------------------------------------------------ */
/* Internals                                                           */
/* ------------------------------------------------------------------ */



/** Keep the Sheet small and fast: whenever Stream or Requests grows
 *  past 200 rows, the oldest rows are deleted automatically.
 *  Usage Log is kept as history. */
function cleanupOld_() {
  var ss = ss_();
  if (!ss) return;
  ['Stream', 'Requests'].forEach(function (name) {
    var sh = ss.getSheetByName(name);
    if (!sh) return;
    var excess = sh.getLastRow() - 1 - 200;
    if (excess > 0) sh.deleteRows(2, excess);
  });
}

/** Stream tab, created on first use (older bridges predate it). */
function streamSheet_() {
  var ss = ensureSheet_();
  var sh = ss.getSheetByName(SHEETS.STREAM);
  if (!sh) {
    sh = ss.insertSheet(SHEETS.STREAM);
    sh.appendRow(HEADERS.Stream);
  }
  // Keep the tab bounded: drop the oldest rows past 4000.
  var last = sh.getLastRow();
  if (last > 4000) {
    sh.deleteRows(2, last - 2000);
  }
  return sh;
}

function authenticate_(plainToken) {
  if (!plainToken) return { ok: false, label: 'UNKNOWN', error: 'missing_token' };
  if (!ss_()) return { ok: false, label: 'UNKNOWN', error: 'not_claimed' };
  var hash = sha256Hex_(plainToken);
  var rows = sheet_(SHEETS.TOKENS).getDataRange().getValues();
  for (var i = 1; i < rows.length; i++) {
    var label = String(rows[i][0]);
    var stored = String(rows[i][1]);
    var revoked = rows[i][3] === true || String(rows[i][3]).toUpperCase() === 'TRUE';
    if (stored === hash) {
      if (revoked) return { ok: false, label: label, error: 'token_revoked' };
      return { ok: true, label: label };
    }
  }
  return { ok: false, label: 'UNKNOWN', error: 'bad_token' };
}

function findRequest_(id) {
  if (!id) return null;
  var rows = sheet_(SHEETS.REQUESTS).getDataRange().getValues();
  for (var i = 1; i < rows.length; i++) {
    if (String(rows[i][0]) === id) {
      return {
        id: String(rows[i][0]), time: rows[i][1], label: String(rows[i][2]),
        action: String(rows[i][3]), status: String(rows[i][4]),
        payload: String(rows[i][5]), answer: String(rows[i][6])
      };
    }
  }
  return null;
}

function log_(label, action, result) {
  if (!ss_()) return;
  sheet_(SHEETS.LOG).appendRow([new Date().toISOString(), label, action, result]);
}

function sheet_(name) {
  var ss = ss_();
  if (!ss) throw new Error('Bridge not claimed yet.');
  var sh = ss.getSheetByName(name);
  if (!sh) throw new Error('Missing sheet tab: ' + name + ' — run setup() first.');
  return sh;
}

function getInfo_(key) {
  var rows = sheet_(SHEETS.INFO).getDataRange().getValues();
  for (var i = 1; i < rows.length; i++) {
    if (String(rows[i][0]) === key) return String(rows[i][1]);
  }
  return '';
}

function setInfo_(key, value) {
  var sh = sheet_(SHEETS.INFO);
  var rows = sh.getDataRange().getValues();
  for (var i = 1; i < rows.length; i++) {
    if (String(rows[i][0]) === key) {
      sh.getRange(i + 1, 2).setValue(value);
      return;
    }
  }
  sh.appendRow([key, value]);
}

function sha256Hex_(text) {
  var bytes = Utilities.computeDigest(
    Utilities.DigestAlgorithm.SHA_256, text, Utilities.Charset.UTF_8);
  return bytes.map(function (b) {
    var v = b < 0 ? b + 256 : b;
    return ('0' + v.toString(16)).slice(-2);
  }).join('');
}

function json_(obj) {
  return ContentService
    .createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}
"""
}
