package com.musebridge.muse_bridge

import android.content.Context
import java.security.SecureRandom

/** Single source of truth for Termux setup + Watcher v2 scripts.
 *  Uses $HOME, $PREFIX, and 127.0.0.1:8766 only — no hardcoded
 *  package data paths, so any terminal app works. */
object WatcherScript {

    fun secret(ctx: Context): String {
        Store.get(ctx, Store.K_WATCHER_SECRET)?.let {
            if (it.length >= 16) return it
        }
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val rnd = SecureRandom()
        val s = buildString(24) {
            repeat(24) { append(chars[rnd.nextInt(chars.length)]) }
        }
        Store.put(ctx, Store.K_WATCHER_SECRET, s)
        return s
    }

    /** Full one-time Termux setup command (Guide step 3). Ensures the
     *  initial key is present without wiping other existing keys,
     *  installs Watcher v2, restarts any old watcher, starts sshd. */
    fun oneCommand(ctx: Context, key: String): String {
        val sec = secret(ctx)
        val safeKey = shSingleQuote(key.trim())
        val watchBody = watcherBody(sec)
        return "export DEBIAN_FRONTEND=noninteractive && " +
            "apt-get update -y && " +
            "apt-get upgrade -y -o Dpkg::Options::=--force-confdef " +
            "-o Dpkg::Options::=--force-confold && " +
            "apt-get install -y openssh openssl curl && " +
            "mkdir -p ~/.ssh ~/.local/bin && " +
            "chmod 700 ~/.ssh && " +
            "touch ~/.ssh/authorized_keys && " +
            "chmod 600 ~/.ssh/authorized_keys && " +
            "KEY=$safeKey && " +
            "(grep -qxF \"\$KEY\" ~/.ssh/authorized_keys || " +
            "printf '%s\\n' \"\$KEY\" >> ~/.ssh/authorized_keys) && " +
            installWatcherSnippet(watchBody) + " && " +
            "ssh-keygen -A && (pgrep -x sshd >/dev/null || sshd) && " +
            "echo BRIDGE-READY user=\$(whoami)"
    }

    /** Short command to upgrade an existing Termux watcher to v2
     *  without touching packages or existing authorized_keys. */
    fun updateCommand(ctx: Context): String {
        val sec = secret(ctx)
        val watchBody = watcherBody(sec)
        return "mkdir -p ~/.ssh ~/.local/bin && " +
            "chmod 700 ~/.ssh && " +
            "touch ~/.ssh/authorized_keys && " +
            "chmod 600 ~/.ssh/authorized_keys && " +
            installWatcherSnippet(watchBody) + " && " +
            "echo WATCHER-V2-READY"
    }

    /** Fast command when SSH is already installed: appends key if
     *  missing and ensures Watcher v2 is running. */
    fun appendKeyAndWatchCommand(ctx: Context, key: String): String {
        val sec = secret(ctx)
        val safeKey = shSingleQuote(key.trim())
        val watchBody = watcherBody(sec)
        return "mkdir -p ~/.ssh ~/.local/bin && " +
            "chmod 700 ~/.ssh && " +
            "touch ~/.ssh/authorized_keys && " +
            "chmod 600 ~/.ssh/authorized_keys && " +
            "KEY=$safeKey && " +
            "(grep -qxF \"\$KEY\" ~/.ssh/authorized_keys || " +
            "printf '%s\\n' \"\$KEY\" >> ~/.ssh/authorized_keys) && " +
            installWatcherSnippet(watchBody) + " && " +
            "echo KEY-ACTIVE"
    }

    private fun installWatcherSnippet(watchBody: String): String {
        val b64 = android.util.Base64.encodeToString(
            watchBody.toByteArray(Charsets.UTF_8),
            android.util.Base64.NO_WRAP
        )
        val autoHook = "# muse-bridge-autostart\n" +
            "(command -v sshd >/dev/null 2>&1 && (pgrep -x sshd >/dev/null 2>&1 || sshd >/dev/null 2>&1)) || true\n" +
            "( [ -x \"\$HOME/.local/bin/muse-bridge-key-watch\" ] && (pgrep -f muse-bridge-key-watch >/dev/null 2>&1 || nohup \"\$HOME/.local/bin/muse-bridge-key-watch\" >/dev/null 2>&1 &) ) || true\n"
        val hookB64 = android.util.Base64.encodeToString(
            autoHook.toByteArray(Charsets.UTF_8),
            android.util.Base64.NO_WRAP
        )
        return "printf '%s' '$b64' | base64 -d > ~/.local/bin/muse-bridge-key-watch && " +
            "chmod +x ~/.local/bin/muse-bridge-key-watch && " +
            "mkdir -p ~/.termux && " +
            "(grep -q '^allow-external-apps' ~/.termux/termux.properties 2>/dev/null || " +
            "printf '\\nallow-external-apps = true\\n' >> ~/.termux/termux.properties) && " +
            "for rc in ~/.bashrc ~/.profile; do " +
            "touch \"\$rc\"; " +
            "grep -q 'muse-bridge-autostart' \"\$rc\" 2>/dev/null || " +
            "printf '\\n%s\\n' \"\$(printf '%s' '$hookB64' | base64 -d)\" >> \"\$rc\"; " +
            "done && " +
            "(pkill -f muse-bridge-key-watch >/dev/null 2>&1 || true) && " +
            "sleep 0.3 && " +
            "(nohup ~/.local/bin/muse-bridge-key-watch >/dev/null 2>&1 &)"
    }

    private fun shSingleQuote(s: String): String =
        "'" + s.replace("'", "'\"'\"'") + "'"

    /** POSIX sh Watcher v2 script:
     *  - Watches ~/.ssh/authorized_keys
     *  - Syncs inventory to http://127.0.0.1:8766/watcher/sync on change or 30s
     *  - Applies OP ADD / OP REMOVE / OP DEDUPE atomically inside ~/.ssh/ */
    internal fun watcherBody(sec: String): String = """#!/bin/sh
AK="${'$'}HOME/.ssh/authorized_keys"
URL="http://127.0.0.1:8766/watcher/sync"
SEC="$sec"

j_esc() {
  printf '%s' "${'$'}1" | sed 's/\\/\\\\/g; s/"/\\"/g' | tr -d '\r\n'
}

line_fp() {
  command -v openssl >/dev/null 2>&1 || return
  printf '%s' "${'$'}1" | base64 -d 2>/dev/null | openssl dgst -sha256 -binary 2>/dev/null | base64 | tr -d '=\r\n'
}

parse_key_line() {
  # Sets P_TYPE P_BLOB P_COMMENT P_FP P_OPT P_MAL
  P_TYPE=""; P_BLOB=""; P_COMMENT=""; P_FP=""; P_OPT=0; P_MAL=0
  L="${'$'}1"
  set -- ${'$'}L
  [ "${'$'}#" -lt 2 ] && { P_MAL=1; return; }
  idx=0
  found=0
  for tok in "${'$'}@"; do
    case "${'$'}tok" in
      ssh-ed25519|ssh-rsa|ssh-dss|ecdsa-sha2-nistp256|ecdsa-sha2-nistp384|ecdsa-sha2-nistp521|sk-ssh-ed25519@openssh.com|sk-ecdsa-sha2-nistp256@openssh.com)
        found=1
        break
        ;;
    esac
    idx=${'$'}((idx + 1))
  done
  [ "${'$'}found" -eq 0 ] && { P_MAL=1; return; }
  [ "${'$'}idx" -gt 0 ] && P_OPT=1
  while [ "${'$'}idx" -gt 0 ]; do
    shift
    idx=${'$'}((idx - 1))
  done
  [ "${'$'}#" -lt 2 ] && { P_MAL=1; return; }
  P_TYPE="${'$'}1"
  P_BLOB="${'$'}2"
  shift 2
  P_COMMENT="${'$'}*"
  d=${'$'}(line_fp "${'$'}P_BLOB")
  [ -n "${'$'}d" ] && P_FP="SHA256:${'$'}d"
}

build_json() {
  now=${'$'}(date +%s 2>/dev/null || echo 0)
  ehome=${'$'}(j_esc "${'$'}HOME")
  out="{\"version\":2,\"ts\":${'$'}now,\"home\":\"${'$'}ehome\",\"keys\":["
  first=1
  if [ -f "${'$'}AK" ]; then
    while IFS= read -r raw || [ -n "${'$'}raw" ]; do
      case "${'$'}raw" in
        ""|\#*) continue ;;
      esac
      case "${'$'}raw" in
        *[![:space:]]*) ;;
        *) continue ;;
      esac
      parse_key_line "${'$'}raw"
      [ "${'$'}first" -eq 0 ] && out="${'$'}out,"
      first=0
      if [ "${'$'}P_MAL" -eq 1 ]; then
        eraw=${'$'}(j_esc "${'$'}raw")
        out="${'$'}out{\"malformed\":true,\"options\":false,\"raw\":\"${'$'}eraw\"}"
      else
        ec=${'$'}(j_esc "${'$'}P_COMMENT")
        pk="${'$'}P_TYPE ${'$'}P_BLOB"
        [ -n "${'$'}P_COMMENT" ] && pk="${'$'}pk ${'$'}P_COMMENT"
        epk=${'$'}(j_esc "${'$'}pk")
        ob="false"; [ "${'$'}P_OPT" -eq 1 ] && ob="true"
        out="${'$'}out{\"malformed\":false,\"options\":${'$'}ob,\"type\":\"${'$'}P_TYPE\",\"fp\":\"${'$'}P_FP\",\"comment\":\"${'$'}ec\",\"pubkey\":\"${'$'}epk\"}"
      fi
    done < "${'$'}AK"
  fi
  printf '%s]}' "${'$'}out"
}

apply_ops() {
  changed=0
  while IFS= read -r op || [ -n "${'$'}op" ]; do
    case "${'$'}op" in
      OP\ ADD\ *)
        pk="${'$'}{op#OP ADD }"
        mkdir -p "${'$'}HOME/.ssh" && chmod 700 "${'$'}HOME/.ssh"
        touch "${'$'}AK" && chmod 600 "${'$'}AK"
        if ! grep -qxF "${'$'}pk" "${'$'}AK" 2>/dev/null; then
          cp "${'$'}AK" "${'$'}AK.bak" 2>/dev/null || true
          printf '%s\n' "${'$'}pk" >> "${'$'}AK"
          chmod 600 "${'$'}AK"
          changed=1
        fi
        ;;
      OP\ REMOVE\ *)
        target_blob="${'$'}{op#OP REMOVE }"
        [ -f "${'$'}AK" ] || continue
        cp "${'$'}AK" "${'$'}AK.bak" 2>/dev/null || true
        : > "${'$'}AK.tmp"
        while IFS= read -r raw || [ -n "${'$'}raw" ]; do
          case "${'$'}raw" in
            ""|\#*) printf '%s\n' "${'$'}raw" >> "${'$'}AK.tmp"; continue ;;
          esac
          parse_key_line "${'$'}raw"
          if [ "${'$'}P_MAL" -eq 0 ] && [ "${'$'}P_OPT" -eq 0 ] && [ "${'$'}P_BLOB" = "${'$'}target_blob" ]; then
            changed=1
            continue
          fi
          printf '%s\n' "${'$'}raw" >> "${'$'}AK.tmp"
        done < "${'$'}AK"
        chmod 600 "${'$'}AK.tmp" && mv "${'$'}AK.tmp" "${'$'}AK"
        ;;
      OP\ DEDUPE)
        [ -f "${'$'}AK" ] || continue
        cp "${'$'}AK" "${'$'}AK.bak" 2>/dev/null || true
        : > "${'$'}AK.tmp"
        seen=""
        while IFS= read -r raw || [ -n "${'$'}raw" ]; do
          case "${'$'}raw" in
            ""|\#*) printf '%s\n' "${'$'}raw" >> "${'$'}AK.tmp"; continue ;;
          esac
          parse_key_line "${'$'}raw"
          if [ "${'$'}P_MAL" -eq 0 ] && [ "${'$'}P_OPT" -eq 0 ]; then
            case " ${'$'}seen " in
              *" ${'$'}P_BLOB "*) changed=1; continue ;;
            esac
            seen="${'$'}seen ${'$'}P_BLOB"
          fi
          printf '%s\n' "${'$'}raw" >> "${'$'}AK.tmp"
        done < "${'$'}AK"
        chmod 600 "${'$'}AK.tmp" && mv "${'$'}AK.tmp" "${'$'}AK"
        ;;
    esac
  done <<EOF
${'$'}1
EOF
  return "${'$'}changed"
}

last_sum=""
ticks=0
while true; do
  cur_sum=""
  [ -f "${'$'}AK" ] && cur_sum=${'$'}(cksum "${'$'}AK" 2>/dev/null || echo "0")
  ticks=${'$'}((ticks + 1))
  if [ "${'$'}cur_sum" != "${'$'}last_sum" ] || [ "${'$'}ticks" -ge 15 ]; then
    (command -v sshd >/dev/null 2>&1 && (pgrep -x sshd >/dev/null 2>&1 || sshd >/dev/null 2>&1)) || true
    payload=${'$'}(build_json)
    resp=${'$'}(curl -sS --max-time 3 -X POST -H "X-Watcher-Secret: ${'$'}SEC" -H "Content-Type: application/json" -d "${'$'}payload" "${'$'}URL" 2>/dev/null || true)
    if [ -n "${'$'}resp" ]; then
      last_sum="${'$'}cur_sum"
      ticks=0
      if printf '%s\n' "${'$'}resp" | grep -q '^OP '; then
        apply_ops "${'$'}resp" || true
        last_sum=""
        continue
      fi
    fi
  fi
  sleep 2
done
"""
}
