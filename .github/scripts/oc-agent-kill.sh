#!/usr/bin/env bash
# Kills every process of the sandbox user (see oc-agent-sandbox-setup.sh), or
# of Claude Code's user oc-claude, and fails if any is left. The wrappers run it
# after each call, and the jobs run it for both before they read anything
# either user wrote.
# Installed root-owned as /usr/libexec/oc-agent/oc-agent-kill.
#
# kill(-1) sent as the sandbox user reaches all of its processes in one pass,
# which a process that respawns itself cannot outrun the way it outruns pkill
# walking /proc. A zombie runs nothing and is not counted.
#
# Usage: oc-agent-kill [agent|oc-claude]
set -uo pipefail

user=${1:-agent}
case "$user" in agent | oc-claude) ;; *) echo "usage: oc-agent-kill [agent|oc-claude]" >&2; exit 2 ;; esac
for _ in $(seq 1 50); do
  sudo -n -u "$user" -- kill -KILL -1 2>/dev/null
  # -U and -u: by real or effective uid, so a setuid program it started counts.
  if ! grep -qv '^Z' < <(ps -o stat= -U "$user" -u "$user"); then
    exit 0
  fi
  sleep 0.1
done
echo "oc-agent-kill: processes of ${user} are still running:" >&2
ps -o pid=,stat=,comm= -U "$user" -u "$user" >&2 || true
exit 1
