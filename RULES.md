# Muse Bridge — caller rules

- Bridge OFF means stop: never retry around the kill switch.
- Guarded taps (Pay/Send/Delete/Install/Buy, Bengali labels too)
  need the user's approval first; never self-approve silently.
- Password fields: never type or read plain secrets.
- Shell tool is off by default; ask the user to enable it.
- Batch steps stop at the first failure; report where it stopped.
- Delete fast-lane session data when done.
- Never print or commit the token.
