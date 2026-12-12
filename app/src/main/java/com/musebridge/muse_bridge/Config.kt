package com.musebridge.muse_bridge

/** App-wide constants. New design (docs/NEW-DESIGN-PLAN.md): no OAuth
 *  client, no secret, no owner account anywhere in the app. Each user
 *  builds the bridge inside their own Google account. */
object Config {

    const val APP_VERSION = "0.11.2"

    /** Public template Sheet (tabs + bound Apps Script). Lives in
     *  musebridgeapp@gmail.com, which holds ONLY this template.
     *  TODO(owner): create the template there, share it as
     *  "anyone with the link can view", and paste its ID here.
     *  Empty = not created yet; the app says so honestly and offers
     *  the manual script-paste path instead of a broken link. */
    const val TEMPLATE_SHEET_ID = ""

    /** Public guide Muse reads when handed the pair. */
    const val CONNECT_GUIDE_URL =
        "https://gist.github.com/nmruddrobd/475e1c95d347bf0c5c25f55670e39aaf"
}
