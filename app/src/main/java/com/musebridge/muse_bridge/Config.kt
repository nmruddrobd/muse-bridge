package com.musebridge.muse_bridge

/** App-wide constants. New design (docs/NEW-DESIGN-PLAN.md): no OAuth
 *  client, no secret, no owner account anywhere in the app. Each user
 *  builds the bridge inside their own Google account. */
object Config {

    const val APP_VERSION = "0.11.4"

    /** Public template Sheet (tabs + bound Apps Script). Lives in
     *  musebridgeapp@gmail.com, which holds ONLY this template.
     *  Shared "anyone with the link can view" so the copy link works
     *  for every user; nobody can edit the template itself. */
    const val TEMPLATE_SHEET_ID =
        "1QQS8uoI-vLceMIWEEpOtcMvpxZWJ5STqS9Y81nhBJZw"

    /** Public guide Muse reads when handed the pair. */
    const val CONNECT_GUIDE_URL =
        "https://gist.github.com/nmruddrobd/475e1c95d347bf0c5c25f55670e39aaf"
}
