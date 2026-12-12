package com.musebridge.muse_bridge

/** App-wide constants. New design (docs/NEW-DESIGN-PLAN.md): no OAuth
 *  client, no secret, no owner account anywhere in the app. Each user
 *  builds the bridge inside their own Google account. */
object Config {

    const val APP_VERSION = "0.12.16"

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
}
