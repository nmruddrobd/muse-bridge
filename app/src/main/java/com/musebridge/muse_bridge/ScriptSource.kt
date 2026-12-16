package com.musebridge.muse_bridge

/** The Apps Script bridge source, embedded so setup can hand it to the
 *  user to paste into their standalone script project. Generated
 *  from apps-script/Code.gs — CI fails if the two drift apart. */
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
 *   - bootstrap only: first claim, token identity, info, log.
 *     Everyday transport is Firebase; there is no Sheet fallback.
 *
 * The phone app holds no Google permission. First run: the app "claims" a
 * fresh bridge once by writing its token hash; then claiming locks.
 *
 * Sheet layout
 *   Info:     key | value            (device name, created-at, version)
 *   Tokens:   Label | TokenHash | Created | Revoked | LastUsed | Expires
 *   Requests: Id | Time | Label | Action | Status | Payload | Answer
 *   Log:      Time | Label | Action | Result
 */

var BRIDGE_VERSION = '0.7.3';
var TOKEN_TTL_MS = 30 * 24 * 60 * 60 * 1000; // sliding expiry
var SHEETS = {
  INFO: 'Info',
  TOKENS: 'Tokens',
  REQUESTS: 'Requests',
  LOG: 'Log',
  STREAM: 'Stream'
};
var HEADERS = {
  Info: ['Key', 'Value'],
  Tokens: ['Label', 'TokenHash', 'Created', 'Revoked', 'LastUsed', 'Expires'],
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
  var tok = ss.getSheetByName('Tokens');
  if (tok) {
    if (!tok.getRange(1, 5).getValue()) tok.getRange(1, 5).setValue('LastUsed');
    if (!tok.getRange(1, 6).getValue()) tok.getRange(1, 6).setValue('Expires');
  }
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
 *   { "token": "...", "action": "info" }
 * Bootstrap only — everyday transport is Firebase, no Sheet fallback.
 */
function rlLimited_() {
  var cache = CacheService.getScriptCache();
  return Number(cache.get('rl_fail') || '0') > 120;
}
function rlFail_() {
  var cache = CacheService.getScriptCache();
  cache.put('rl_fail',
    String(Number(cache.get('rl_fail') || '0') + 1), 60);
}

function doPost(e) {
  // Only FAILED attempts count toward the limit, so a stranger
  // who knows the URL cannot lock the owner out by spamming.
  if (rlLimited_()) {
    return json_({ ok: false, error: 'rate_limited' });
  }
  var lock = LockService.getScriptLock();
  lock.waitLock(20000);
  try {
    var body = {};
    try {
      body = JSON.parse((e && e.postData && e.postData.contents) || '{}');
    } catch (err) {
      return json_({ ok: false, error: 'bad_json' });
    }

    if (body.action === 'claim') return claim_(body);
    if (body.action === 'claim_recover') return claimRecover_(body);
    if (body.action === 'recover_token') return recoverToken_(body);

    var auth = authenticate_(body.token || '');
    if (!auth.ok) {
      rlFail_();
      log_(auth.label, body.action || '(none)', 'rejected: ' + auth.error);
      return json_({ ok: false, error: auth.error });
    }

    // Owner-only actions: a caller token must never mint or
    // revoke tokens, move the Firebase pointer, use Drive, or read
    // the token list / usage log. Requires both the Muse token AND
    // the phone-only recovery_secret (once RECOVERY_HASH is set).
    var OWNER_ONLY = ['set_info', 'phone_status', 'tokens_list',
      'token_add', 'token_revoke', 'token_remove', 'usage_log',
      'set_recovery', 'rotate_token', 'drive_init', 'drive_share',
      'drive_delete'];
    if (OWNER_ONLY.indexOf(body.action) >= 0) {
      if (auth.label !== 'Muse') {
        log_(auth.label, body.action, 'rejected: owner_only');
        return json_({ ok: false, error: 'owner_only' });
      }
      var savedRecOwner = PropertiesService.getScriptProperties()
        .getProperty('RECOVERY_HASH') || '';
      if (savedRecOwner) {
        var recOwner = String(body.recovery_secret || '');
        if (!recOwner || sha256Hex_(recOwner) !== savedRecOwner) {
          rlFail_();
          log_(auth.label, body.action, 'rejected: owner_secret_required');
          return json_({ ok: false, error: 'owner_secret_required' });
        }
      }
    }

    switch (body.action) {
      case 'set_recovery': {
        var recHash = String(body.recovery_hash || '');
        if (!/^[0-9a-f]{64}$/.test(recHash)) {
          return json_({ ok: false, error: 'bad_hash' });
        }
        PropertiesService.getScriptProperties()
          .setProperty('RECOVERY_HASH', recHash);
        log_(auth.label, 'set_recovery', 'ok');
        return json_({ ok: true });
      }

      case 'ping':
        log_(auth.label, 'ping', 'ok');
        return json_({ ok: true, label: auth.label, version: BRIDGE_VERSION,
          token_expires: auth.expires,
          duplicate_sheets: duplicateSheets_() });

      case 'info': {
        // Firebase coordinates from the Info tab (fb_url etc.).
        var rows = sheet_(SHEETS.INFO).getDataRange().getValues();
        var info = {};
        for (var i = 1; i < rows.length; i++) {
          if (rows[i][0]) info[String(rows[i][0])] = String(rows[i][1] || '');
        }
        log_(auth.label, 'info', 'ok');
        return json_({ ok: true, info: info });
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

      case 'tokens_list': {
        var lrows = sheet_(SHEETS.TOKENS).getDataRange().getValues();
        var list = [];
        for (var li = 1; li < lrows.length; li++) {
          if (!String(lrows[li][0])) continue;
          var ldates = tokenDates_(lrows[li]);
          list.push({
            label: String(lrows[li][0]),
            created: String(lrows[li][2]),
            revoked: lrows[li][3] === true ||
              String(lrows[li][3]).toUpperCase() === 'TRUE',
            last_used: new Date(ldates.lastUsed).toISOString(),
            expires: new Date(ldates.expires).toISOString(),
            expired: Date.now() > ldates.expires,
            days_left: Math.max(0,
              Math.ceil((ldates.expires - Date.now()) / 86400000))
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
        var erows = sheet_(SHEETS.TOKENS).getDataRange().getValues();
        for (var ei = 1; ei < erows.length; ei++) {
          var erevoked = erows[ei][3] === true ||
            String(erows[ei][3]).toUpperCase() === 'TRUE';
          if (!erevoked && (String(erows[ei][0]) === alabel ||
              String(erows[ei][1]) === ahash)) {
            return json_({ ok: false, error: 'duplicate_token' });
          }
        }
        var aNow = new Date().toISOString();
        sheet_(SHEETS.TOKENS).appendRow(
          [alabel, ahash, aNow, false, aNow,
           new Date(Date.now() + TOKEN_TTL_MS).toISOString()]);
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

      case 'token_remove': {
        // Cleanup only: a REVOKED token row can be deleted from
        // the list (owner's design — revoked tokens stay visible
        // with a Remove button). An active token can never be
        // removed this way; revoke it first.
        var rlabel = String(body.label || '');
        var rcreated = String(body.created || '');
        var rsheet = sheet_(SHEETS.TOKENS);
        var rrows = rsheet.getDataRange().getValues();
        for (var ri = 1; ri < rrows.length; ri++) {
          var rrevoked = rrows[ri][3] === true ||
            String(rrows[ri][3]).toUpperCase() === 'TRUE';
          if (String(rrows[ri][0]) === rlabel && rrevoked &&
              (!rcreated || String(rrows[ri][2]) === rcreated)) {
            rsheet.deleteRow(ri + 1);
            log_(auth.label, 'token_remove', rlabel);
            return json_({ ok: true });
          }
        }
        return json_({ ok: false, error: 'revoked_not_found' });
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

      case 'drive_init': {
        var rawName = String(body.name || 'chunk.bin')
          .replace(/[^a-zA-Z0-9._-]/g, '_').slice(0, 80);
        var initRes = UrlFetchApp.fetch(
          'https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable',
          {
            method: 'post',
            contentType: 'application/json',
            headers: { Authorization: 'Bearer ' + ScriptApp.getOAuthToken() },
            payload: JSON.stringify({
              name: rawName,
              mimeType: 'application/octet-stream'
            }),
            muteHttpExceptions: true
          }
        );
        var initCode = initRes.getResponseCode();
        if (initCode < 200 || initCode >= 300) {
          log_(auth.label, 'drive_init', 'http_' + initCode);
          return json_({ ok: false, error: 'drive_init_' + initCode,
            detail: initRes.getContentText().slice(0, 200) });
        }
        var hdrs = initRes.getAllHeaders();
        var loc = hdrs.Location || hdrs.location || '';
        if (!loc) return json_({ ok: false, error: 'no_upload_location' });
        log_(auth.label, 'drive_init', 'ok');
        return json_({ ok: true, upload_url: String(loc) });
      }

      case 'drive_share': {
        var fidShare = String(body.file_id || '');
        if (!/^[a-zA-Z0-9_-]{8,120}$/.test(fidShare)) {
          return json_({ ok: false, error: 'bad_file_id' });
        }
        var shareRes = UrlFetchApp.fetch(
          'https://www.googleapis.com/drive/v3/files/' + fidShare + '/permissions',
          {
            method: 'post',
            contentType: 'application/json',
            headers: { Authorization: 'Bearer ' + ScriptApp.getOAuthToken() },
            payload: JSON.stringify({ role: 'reader', type: 'anyone' }),
            muteHttpExceptions: true
          }
        );
        var shareCode = shareRes.getResponseCode();
        if (shareCode < 200 || shareCode >= 300) {
          log_(auth.label, 'drive_share', 'http_' + shareCode);
          return json_({ ok: false, error: 'drive_share_' + shareCode });
        }
        log_(auth.label, 'drive_share', 'ok');
        return json_({
          ok: true,
          file_id: fidShare,
          download_url: 'https://drive.usercontent.google.com/download?id=' +
            fidShare + '&export=download&confirm=t'
        });
      }

      case 'drive_delete': {
        var fidDel = String(body.file_id || '');
        if (!/^[a-zA-Z0-9_-]{8,120}$/.test(fidDel)) {
          return json_({ ok: false, error: 'bad_file_id' });
        }
        var delRes = UrlFetchApp.fetch(
          'https://www.googleapis.com/drive/v3/files/' + fidDel,
          {
            method: 'delete',
            headers: { Authorization: 'Bearer ' + ScriptApp.getOAuthToken() },
            muteHttpExceptions: true
          }
        );
        var delCode = delRes.getResponseCode();
        if (delCode !== 200 && delCode !== 204 && delCode !== 404) {
          log_(auth.label, 'drive_delete', 'http_' + delCode);
          return json_({ ok: false, error: 'drive_delete_' + delCode });
        }
        log_(auth.label, 'drive_delete', 'ok');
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
      touchToken_(i + 1);
      return json_({ ok: true, already: true, label: String(rows[i][0]),
        duplicate_sheets: duplicateSheets_() });
    }
    if (String(rows[i][1])) {
      // A bridge that was ever claimed never accepts a fresh
      // unauthenticated claim again — even if every token was
      // revoked. Recovery goes through claim_recover with the
      // recovery secret.
      rlFail_();
      log_('UNKNOWN', 'claim', 'rejected: already_claimed');
      return json_({ ok: false, error: 'already_claimed',
        label: String(rows[i][0]),
        created: String(rows[i][2] || '') });
    }
  }
  var nowIso = new Date().toISOString();
  sheet_(SHEETS.TOKENS).appendRow(
    [label, hash, nowIso, false, nowIso,
     new Date(Date.now() + TOKEN_TTL_MS).toISOString()]);
  var recHash = String(body.recovery_hash || '');
  if (/^[0-9a-f]{64}$/.test(recHash)) {
    PropertiesService.getScriptProperties()
      .setProperty('RECOVERY_HASH', recHash);
  }
  setInfo_('status', 'online');
  log_(label, 'claim', 'ok');
  return json_({ ok: true, label: label,
    duplicate_sheets: duplicateSheets_() });
}


/** Claim-recover (owner's design): the app lost its saved record
 *  (reinstall / cleared data) but the bridge already exists in the
 *  owner's account. One button in the app recovers it: the active
 *  token row's hash is replaced with the app's fresh token, same
 *  Sheet, same deployment, old pair dies at once. Proof is the
 *  recovery secret kept only on the owner's phone — the URL
 *  alone proves nothing, since every pair contains it. */
function claimRecover_(body) {
  var hash = String(body.token_hash || '');
  if (!/^[0-9a-f]{64}$/.test(hash)) {
    return json_({ ok: false, error: 'bad_hash' });
  }
  var savedRec = PropertiesService.getScriptProperties()
    .getProperty('RECOVERY_HASH') || '';
  setup();
  var existing = sheet_(SHEETS.TOKENS).getDataRange().getValues();
  var everClaimed = existing.slice(1).some(function (r) {
    return !!String(r[1]);
  });
  if (everClaimed) {
    // Knowing the deployment URL is NOT proof of ownership:
    // every pair ever handed out contains it. The recovery
    // secret (kept only on the owner's phone) is required.
    var recSecret = String(body.recovery_secret || '');
    if (!savedRec || !recSecret ||
        sha256Hex_(recSecret) !== savedRec) {
      rlFail_();
      log_('UNKNOWN', 'claim_recover', 'rejected: bad_recovery_secret');
      return json_({ ok: false, error: 'bad_recovery_secret' });
    }
  }
  var rows = existing;
  var nowIso = new Date().toISOString();
  for (var i = 1; i < rows.length; i++) {
    var revoked = rows[i][3] === true ||
      String(rows[i][3]).toUpperCase() === 'TRUE';
    if (String(rows[i][1]) && !revoked) {
      var sh = sheet_(SHEETS.TOKENS);
      sh.getRange(i + 1, 2).setValue(hash);
      sh.getRange(i + 1, 4).setValue(false);
      sh.getRange(i + 1, 5).setValue(nowIso);
      sh.getRange(i + 1, 6)
        .setValue(new Date(Date.now() + TOKEN_TTL_MS).toISOString());
      log_(String(rows[i][0]), 'claim_recover', 'ok');
      return json_({ ok: true, recovered: true,
        label: String(rows[i][0]),
        duplicate_sheets: duplicateSheets_() });
    }
  }
  // No active token: a plain claim is the recover.
  return claim_(body);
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

function tokenDates_(row) {
  var last = row[4] ? new Date(row[4]).getTime()
    : new Date(row[2]).getTime();
  if (isNaN(last)) last = 0; // malformed row: expired, not immortal
  return { lastUsed: last, expires: last + TOKEN_TTL_MS };
}

function touchToken_(sheetRow) {
  var now = Date.now();
  var sh = sheet_(SHEETS.TOKENS);
  var prev = sh.getRange(sheetRow, 5).getValue();
  var prevMs = prev ? new Date(prev).getTime() : 0;
  if (now - prevMs > 3600000) { // at most one write per hour
    sh.getRange(sheetRow, 5).setValue(new Date(now).toISOString());
    sh.getRange(sheetRow, 6)
      .setValue(new Date(now + TOKEN_TTL_MS).toISOString());
  }
}

/** Recover: same Sheet, same label, new hash; the old token
 *  dies at once. A revoked token cannot recover. When a
 *  recovery secret is registered it is required; otherwise an
 *  expired token may recover only within 7 days of expiry, so
 *  a long-leaked pair cannot resurrect itself forever. */
function recoverToken_(body) {
  var oldHash = sha256Hex_(String(body.old_token || ''));
  var newHash = String(body.token_hash || '');
  if (!/^[0-9a-f]{64}$/.test(newHash)) {
    return json_({ ok: false, error: 'bad_hash' });
  }
  setup();
  var rows = sheet_(SHEETS.TOKENS).getDataRange().getValues();
  for (var i = 1; i < rows.length; i++) {
    if (String(rows[i][1]) === oldHash) {
      var revoked = rows[i][3] === true ||
        String(rows[i][3]).toUpperCase() === 'TRUE';
      if (revoked) return json_({ ok: false, error: 'token_revoked' });
      var savedRec2 = PropertiesService.getScriptProperties()
        .getProperty('RECOVERY_HASH') || '';
      if (savedRec2) {
        var recSecret2 = String(body.recovery_secret || '');
        if (!recSecret2 || sha256Hex_(recSecret2) !== savedRec2) {
          rlFail_();
          return json_({ ok: false, error: 'bad_recovery_secret' });
        }
      } else {
        var dates2 = tokenDates_(rows[i]);
        if (Date.now() > dates2.expires + 7 * 24 * 60 * 60 * 1000) {
          rlFail_();
          return json_({ ok: false, error: 'recovery_window_closed' });
        }
      }
      var nowIso = new Date().toISOString();
      var sh = sheet_(SHEETS.TOKENS);
      sh.getRange(i + 1, 2).setValue(newHash);
      sh.getRange(i + 1, 4).setValue(false);
      sh.getRange(i + 1, 5).setValue(nowIso);
      sh.getRange(i + 1, 6)
        .setValue(new Date(Date.now() + TOKEN_TTL_MS).toISOString());
      log_(String(rows[i][0]), 'recover_token', 'ok');
      return json_({ ok: true, label: String(rows[i][0]),
        expires: new Date(Date.now() + TOKEN_TTL_MS).toISOString() });
    }
  }
  return json_({ ok: false, error: 'bad_token' });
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
      var dates = tokenDates_(rows[i]);
      if (Date.now() > dates.expires) {
        return { ok: false, label: label, error: 'token_expired',
          expires: new Date(dates.expires).toISOString() };
      }
      touchToken_(i + 1); // sliding expiry: use extends life
      return { ok: true, label: label,
        expires: new Date(Date.now() + TOKEN_TTL_MS).toISOString() };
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

function cellSafe_(v) {
  var s = String(v == null ? '' : v);
  return /^[=+\-@]/.test(s) ? "'" + s : s;
}

function log_(label, action, result) {
  if (!ss_()) return;
  sheet_(SHEETS.LOG).appendRow([new Date().toISOString(),
    cellSafe_(label), cellSafe_(action), cellSafe_(result)]);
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
      sh.getRange(i + 1, 2).setValue(cellSafe_(value));
      return;
    }
  }
  sh.appendRow([cellSafe_(key), cellSafe_(value)]);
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
