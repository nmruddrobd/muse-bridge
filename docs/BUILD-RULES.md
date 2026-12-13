# Build rules (owner, 2026-12-13)

1. **Finish all the work first, then ONE build, ONE install, ONE live
   check.** No repeated intermediate builds or installs on the phone
   while a fix is still being worked out.
2. Mid-work verification is by reading code (and at most a compile
   check) — never by installing on the owner's phone.
3. **Every code file stays within 2,000 lines.** A file that grows
   past that is split by logic into separate files (setup automation,
   tick proof, rescue, deploy, Firebase, health check, …), never cut
   arbitrarily. Small files are not split for no reason.
4. One signing signature for every build, so updates install over
   the old version.
