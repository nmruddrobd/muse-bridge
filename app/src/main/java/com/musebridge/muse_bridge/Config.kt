package com.musebridge.muse_bridge

/** App-wide constants. New design (docs/NEW-DESIGN-PLAN.md): no OAuth
 *  client, no secret, no owner account anywhere in the app. Each user
 *  builds the bridge inside their own Google account. */
object Config {


    /* ---------------------------------------------------------------
     * ONE-NAME REUSE (the owner's no-duplicate rule, named):
     * every bridge resource has ONE fixed name, forever. Setup
     * always looks for that exact name first and reuses what it
     * finds; a new resource is created only when nothing with
     * that name exists, and it is created with that same name.
     * There is no path that creates a second, differently-named
     * copy. The record (SetupState, per email, with dates) is
     * internal bookkeeping — the user only sees simple steps.
     * --------------------------------------------------------------- */
    /** Apps Script project name — always exactly this. */
    const val SCRIPT_PROJECT_NAME = "Muse Bridge"
    /** Spreadsheet name the script creates/reuses — exactly this. */
    const val SHEET_NAME = "Muse Bridge"
    /** Firebase project name — always exactly this. */
    const val FIREBASE_PROJECT_NAME = "muse-bridge"

    /** Public guide Muse reads when handed the pair. */
    const val CONNECT_GUIDE_URL =
        "https://gist.github.com/nmruddrobd/475e1c95d347bf0c5c25f55670e39aaf"

    /** Public template script ID — a public identifier, NOT a
     *  secret. The template lives in the musebridgeapp account
     *  and holds code only, no personal data. Setup step 3 opens
     *  its editor under the picked account and the app taps
     *  Overview -> Make a copy, so Google makes the user's own
     *  copy inside their own account; the copy is theirs alone.
     *  Live-proven 2026-12-13: /d/<id>/edit (with or without
     *  ?newcopy=true, authuser, or /u/<n>/) dies with "Sorry,
     *  unable to open the file" for a non-owner account, while
     *  /home/projects/<id>/edit opens the template editor fine
     *  under that same account. */
    const val TEMPLATE_SCRIPT_ID =
        "18zym-Y55iCcUC33uYJFtweEcKKDipNHdoiaESFn7FfU4n70v6CFMVhrU"

    /** Template editor URL that opens for a non-owner account. */
    const val TEMPLATE_EDITOR_URL =
        "https://script.google.com/home/projects/" +
            TEMPLATE_SCRIPT_ID + "/edit"
}
