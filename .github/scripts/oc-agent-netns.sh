#!/usr/bin/env bash
# Runs Claude Code as its own user, oc-claude, in a network namespace whose only way
# out is the model broker (oc-agent-model-broker), which takes Claude Code's
# model calls in plain HTTP, adds the job's key and sends them on; it refuses
# every other request. Installed root-owned as
# /usr/libexec/oc-agent/oc-agent-netns and run through sudo by the agent jobs:
#
#   sudo -n --preserve-env=ANTHROPIC_API_KEY /usr/libexec/oc-agent/oc-agent-netns -- \
#     env PATH="$PATH" HOME=/home/oc-claude claude -p ...
#
# --preserve-env keeps the model key (sudo-rs ignores -E). It goes to the broker's
# root-only key file, and Claude Code gets a placeholder. The namespace has loopback only,
# and the resolver's, Docker's and snapd's sockets are hidden, since each would carry a
# request out past it. Commands the agent runs keep this namespace, except the
# test runs, which oc-agent-exec moves back to the host's as the agent user.
set -euo pipefail

usage() { echo "usage: oc-agent-netns -- <command> [args]..." >&2; exit 2; }
[ "${1:-}" != -- ] || shift
[ "$#" -gt 0 ] || usage
[ "$(id -u)" = 0 ] || { echo "oc-agent-netns: must run as root, through sudo" >&2; exit 1; }
[ -n "${SUDO_UID:-}" ] && [ "$SUDO_UID" != 0 ] && [ -n "${SUDO_GID:-}" ] \
  || { echo "oc-agent-netns: must run through sudo from the runner user" >&2; exit 1; }
sock=/run/oc-agent-egress/broker.sock
[ -S "$sock" ] || { echo "oc-agent-netns: the model broker is not running" >&2; exit 1; }
key_file=/run/oc-agent-egress/model-key
# One launch at a time: each writes and removes the same key file.
exec 9>/run/oc-agent-egress/netns.lock
flock -n 9 || { echo "oc-agent-netns: another launch is running" >&2; exit 1; }
# This shell outlives the namespace so that the key goes whatever way the run ends,
# and a later launch without a key cannot use this one.
trap 'rm -f "$key_file" "${key_file}.tmp"' EXIT
rm -f "$key_file" "${key_file}.tmp"
if [ -n "${ANTHROPIC_API_KEY:-}" ]; then
  (umask 077 && printf '%s\n' "$ANTHROPIC_API_KEY" > "${key_file}.tmp" && mv -f "${key_file}.tmp" "$key_file") \
    || { echo "oc-agent-netns: cannot hand the key to the model broker" >&2; exit 1; }
fi
unset ANTHROPIC_API_KEY

# shellcheck disable=SC2016 # expanded by the inner shell
unshare --net --mount --propagation private 9>&- -- /bin/bash -c '
  set -uo pipefail
  sock=$1; shift
  # As in oc-agent-exec: hosted images leave directories here writable by
  # everyone, some behind symlinks, and the runner later executes them.
  for dir in /usr /opt /etc; do
    if [ -d "$dir" ] && [ ! -L "$dir" ]; then
      mount --bind "$dir" "$dir" && mount -o remount,bind,ro "$dir" || exit 1
    fi
  done
  for dir in /run/systemd/resolve /run/dbus /run/nscd /run/containerd; do
    if [ -d "$dir" ] && [ ! -L "$dir" ]; then
      mount -t tmpfs -o mode=000,size=4k oc-agent-hidden "$dir" || exit 1
    fi
  done
  for hidden in /run/docker.sock /run/snapd.socket /run/snapd-snap.socket; do
    if [ -S "$hidden" ]; then
      mount --bind /dev/null "$hidden" || exit 1
    fi
  done
  /usr/bin/python3 -I -c "import fcntl, socket, struct
fcntl.ioctl(socket.socket(), 0x8914, struct.pack(\"16sH\", b\"lo\", 0x1 | 0x8 | 0x40))" || exit 1

  /usr/bin/python3 -I /usr/libexec/oc-agent/oc-agent-egress-bridge "$sock" 3128 &
  bridge=$!
  for _ in $(seq 50); do
    (exec 3<>/dev/tcp/127.0.0.1/3128) 2>/dev/null && break
    kill -0 "$bridge" 2>/dev/null || { echo "oc-agent-netns: the egress bridge did not start" >&2; exit 1; }
    sleep 0.1
  done

  # Plain HTTP to the bridge, so no proxy may take the model calls instead.
  setpriv --reuid=oc-claude --regid=oc-claude --init-groups -- \
    env -u NO_PROXY -u no_proxy -u ALL_PROXY -u all_proxy -u HTTPS_PROXY -u https_proxy \
    -u HTTP_PROXY -u http_proxy -u ANTHROPIC_AUTH_TOKEN \
    ANTHROPIC_BASE_URL=http://127.0.0.1:3128 ANTHROPIC_API_KEY=oc-agent-broker-placeholder "$@" &
  child=$!
  # timeout and the runner stop a step with SIGTERM, which reaches this shell.
  trap "kill -TERM $child 2>/dev/null" TERM INT HUP
  # wait returns early when the trap runs, so wait again while the child lives.
  wait "$child"
  rc=$?
  while kill -0 "$child" 2>/dev/null; do
    wait "$child"
    rc=$?
  done
  kill "$bridge" 2>/dev/null
  # Nothing Claude Code started may outlive it.
  /usr/libexec/oc-agent/oc-agent-kill oc-claude || rc=1
  exit "$rc"' oc-agent-netns "$sock" "$@" &
ns=$!
trap 'kill -TERM "$ns" 2>/dev/null' TERM INT HUP
rc=0
wait "$ns" || rc=$?
while kill -0 "$ns" 2>/dev/null; do
  rc=0
  wait "$ns" || rc=$?
done
exit "$rc"
