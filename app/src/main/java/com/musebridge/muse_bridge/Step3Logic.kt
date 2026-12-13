package com.musebridge.muse_bridge

/** Step 3 pure decisions (plan: docs/STEP3-AUTOMATION-PLAN.md).
 *  Split out of UiTreeService/SetupActivity so both stay within
 *  the owner's 2,000-line file rule, and so the service and the
 *  wizard judge step-3 proof by exactly the same function.
 *  Owner sequence: home check first -> Make-a-copy URL only ->
 *  broken link back home -> rename in list -> tick. The
 *  "Make a copy" button is never searched for or tapped. */
object Step3Logic {

    fun isNoProjects(screen: String): Boolean {
        if (screen.contains("No projects in trash", true) ||
            screen.contains("/home/trash", true) ||
            screen.contains("VIEW MY PROJECTS", true))
            return false
        return screen.contains("No projects", true) ||
            screen.contains("No projects found", true) ||
            screen.contains("You have no projects", true)
    }

    /** The copy URL alone does not always finish the copy:
     *  live 2026-12-13 it opened, but no copy was made —
     *  Google can land on a Make-a-copy dialog / template
     *  page whose own "Make a copy" button still needs the
     *  tap. Recognise that page so automation taps it. */
    fun isMakeCopyPage(screen: String): Boolean =
        screen.contains(Config.TEMPLATE_SCRIPT_ID) ||
            screen.contains("Copy document", true) ||
            (screen.contains("Project Details", true) &&
                screen.contains("Viewer", true)) ||
            (screen.contains(Config.SCRIPT_PROJECT_NAME) &&
                screen.contains("Make a copy", true) &&
                !screen.contains("My Projects", true))

    /** Tick proof: the user's OWN project named exactly
     *  "Muse Bridge" (list row or editor), never the template
     *  (Viewer / template ID on screen), never "Copy of ...",
     *  never the empty list. No code markers (owner rule). */
    fun proof(texts: List<String>, scriptId: String?): Boolean {
        val screen = texts.joinToString("\n")
        if (isNoProjects(screen)) return false
        if (screen.contains(Config.TEMPLATE_SCRIPT_ID))
            return false
        if (screen.contains("Rename Project", true) ||
            (texts.any { it.equals("Cancel", true) } &&
                texts.any { it.equals("Rename", true) }))
            return false
        val nameNode = texts.any {
            it.equals(Config.SCRIPT_PROJECT_NAME, true) ||
                it.startsWith(
                    "${Config.SCRIPT_PROJECT_NAME} - " +
                        "Apps Script project", true)
        }
        if (!nameNode) return false
        return screen.contains("Owned by Me", true) ||
            screen.contains("My Projects", true) ||
            (scriptId != null && screen.contains(scriptId)) ||
            (screen.contains("Deploy") &&
                !screen.contains("Viewer", true))
    }

    /** Empty-list judgement by time, not cycles: at event
     *  speed cycles pass before the list loads and a copy
     *  that exists would be duplicated. "No projects" is
     *  the loaded, empty list itself — instant. */
    fun listWaitReady(firstSeenAt: Long, stableSince: Long,
                      now: Long, emptyList: Boolean): Boolean =
        emptyList || (firstSeenAt > 0 &&
            now - firstSeenAt >= 4_000 &&
            now - stableSince >= 1_000)

    /** One copy-URL open per 30s window, ever. */
    fun copyLinkAllowed(lastOpenedAt: Long, now: Long): Boolean =
        now - lastOpenedAt >= 30_000

    /** Rename field recognised strictly: an editable field
     *  reading "Copy of ...", exactly the project name, or
     *  empty ONLY inside a real Rename dialog (never the
     *  empty Monaco/CodeMirror textarea on Code.gs). */
    fun isRenameField(text: String, editable: Boolean,
                      confirmBeside: Boolean,
                      hasCancelAndRename: Boolean = false): Boolean {
        if (!editable || text.length > 80) return false
        if (text.contains("/*") || text.contains("function ") ||
            text.contains("var ")) return false
        return confirmBeside && (text.startsWith("Copy of", true) ||
            text.equals(Config.SCRIPT_PROJECT_NAME, true) ||
            (text.isEmpty() && hasCancelAndRename))
    }
}
