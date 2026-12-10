package com.musebridge.muse_bridge

/** The Apps Script bridge source, embedded so setup can deploy it
 *  into the owner's account. Keep in sync with apps-script/Code.gs. */
object ScriptSource {
    const val CODE_GS = """/**
 * Muse Bridge — Apps Script bridge (Step 1)
 *
 * Bound to the owner's "Muse Bridge" Google Sheet. Deployed as a web
 * app that runs as the owner. External callers (e.g. Muse) hold only
 * this script's URL plus a personal token. The script:
 *   - validates the token (SHA-256 hash compared against the Tokens tab)
 *   - logs every call to the Log tab, under the token's label
 *   - writes connection requests to the Requests tab for the phone app
 *
 * The phone app (owner-authenticated, via the Sheets API) manages the
 * Tokens tab, reads Requests/Log, and writes answers/status back.
 *
 * Sheet layout
 *   Info:     key | value            (device name, created-at, version)
 *   Tokens:   Label | TokenHash | Created | Revoked (TRUE/FALSE)
 *   Requests: Id | Time | Label | Action | Status | Payload | Answer
 *   Log:      Time | Label | Action | Result
 */

var BRIDGE_VERSION = '0.2.2';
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

function setup() {
  var ss = SpreadsheetApp.getActiveSpreadsheet();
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

    var auth = authenticate_(body.token || '');
    if (!auth.ok) {
      log_(auth.label, body.action || '(none)', 'rejected: ' + auth.error);
      return json_({ ok: false, error: auth.error });
    }

    switch (body.action) {
      case 'ping':
        log_(auth.label, 'ping', 'ok');
        return json_({ ok: true, label: auth.label, version: BRIDGE_VERSION });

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

      default:
        log_(auth.label, body.action || '(none)', 'unknown_action');
        return json_({ ok: false, error: 'unknown_action' });
    }
  } finally {
    if (lock) lock.releaseLock();
  }
}

/* ------------------------------------------------------------------ */
/* Internals                                                           */
/* ------------------------------------------------------------------ */



/** Delete Stream/Requests rows older than 1 hour so the Sheet stays
 *  small and every read stays fast. Log is kept (usage history). */
function cleanupOld_() {
  var cutoff = Date.now() - 60 * 60 * 1000;
  [['Stream', 5], ['Requests', 2]].forEach(function (spec) {
    var sh = SpreadsheetApp.getActiveSpreadsheet().getSheetByName(spec[0]);
    if (!sh || sh.getLastRow() < 2) return;
    var times = sh.getRange(2, spec[1], sh.getLastRow() - 1, 1).getValues();
    var old = 0;
    for (var i = 0; i < times.length; i++) {
      var t = new Date(times[i][0]).getTime();
      if (t && t < cutoff) old++; else break;
    }
    if (old > 0) sh.deleteRows(2, old);
  });
  // Hard cap as a second guard.
  var stream = SpreadsheetApp.getActiveSpreadsheet().getSheetByName('Stream');
  if (stream && stream.getLastRow() > 1500) {
    stream.deleteRows(2, stream.getLastRow() - 1000);
  }
}

/** Stream tab, created on first use (older bridges predate it). */
function streamSheet_() {
  var ss = SpreadsheetApp.getActiveSpreadsheet();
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
  sheet_(SHEETS.LOG).appendRow([new Date().toISOString(), label, action, result]);
}

function sheet_(name) {
  var ss = SpreadsheetApp.getActiveSpreadsheet();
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

    const val MANIFEST_JSON =
        "{\"dependencies\":{},\"exceptionLogging\":\"STACKDRIVER\"," +
        "\"runtimeVersion\":\"V8\",\"timeZone\":\"Asia/Dhaka\"," +
        "\"webapp\":{\"access\":\"ANYONE_ANONYMOUS\",\"executeAs\":\"USER_DEPLOYING\"}}"
}
