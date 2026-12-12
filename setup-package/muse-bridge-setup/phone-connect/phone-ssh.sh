#!/bin/bash
# SSH into the owner's phone (Termux sshd, port 8022).
# Fill in the placeholders for THIS phone before first use:
#   PHONE_HOST  - phone address reachable from Muse
#   PHONE_USER  - Termux username (run `whoami` in Termux)
#   PHONE_PORT  - sshd port (8022 unless changed)
#   PHONE_SSH_KEY - path to Muse's SSH private key
# Usage: ./phone-ssh.sh [remote command]   (no args = shell)
# If your Muse runtime needs an HTTP CONNECT proxy to reach the
# phone, set USE_PROXY=1 and keep proxy_connect.py beside this file.
set -euo pipefail
PHONE_HOST="${PHONE_HOST:-PASTE_PHONE_HOST}"
PHONE_USER="${PHONE_USER:-PASTE_TERMUX_USER}"
PHONE_PORT="${PHONE_PORT:-8022}"
PHONE_SSH_KEY="${PHONE_SSH_KEY:-$HOME/.ssh/id_ed25519}"
DIR="$(cd "$(dirname "$0")" && pwd)"
ARGS=(-o StrictHostKeyChecking=accept-new
      -o "UserKnownHostsFile=$DIR/known_hosts"
      -i "$PHONE_SSH_KEY" -p "$PHONE_PORT")
if [ "${USE_PROXY:-0}" = "1" ]; then
  ARGS+=(-o "ProxyCommand=python3 $DIR/proxy_connect.py %h %p")
fi
exec ssh "${ARGS[@]}" "$PHONE_USER@$PHONE_HOST" "$@"
