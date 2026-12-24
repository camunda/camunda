#!/usr/bin/env bash
# Runs a command as the unprivileged `agent` user (see oc-agent-sandbox-setup.sh).
# Every wrapper hands off to the agent user through it. Installed root-owned as
# /usr/libexec/oc-agent/oc-agent-exec and run through sudo.
#
# iptables refuses DNS for the agent user, but the local resolver also answers
# over its varlink socket and D-Bus, which iptables never sees. So the command
# runs in a mount namespace of its own where those sockets are hidden, and
# with them snapd's, which any user may ask to reach the network, and
# Docker's. With --no-network it also gets a network namespace with no
# interface up. Without it the command runs in the host's network namespace,
# also when called from Claude Code's own (oc-agent-netns): test runs need the
# environment they test, which listens on the host's loopback, and iptables
# holds the agent user there.
#
# /usr, /opt and /etc are read-only in that namespace. Hosted images leave
# directories there writable by everyone, some behind symlinks (the cached JDK
# links into /usr/lib/jvm, mvn into /usr/share), and the runner later executes
# them.
#
# With --private-tmp, /tmp, /var/tmp and /dev/shm are empty tmpfs mounts that
# end with the command, so nothing a test run writes there outlives it. They are
# capped in size (3.25 GiB together) and in files, which cost memory even when
# empty, to leave memory for the services under test;
# Chromium needs /dev/shm, Playwright its artifacts in /tmp. A symlinked one
# fails the call rather than stay shared. agent-ro goes without: the agent's
# inputs are in the host's /tmp.
#
# Usage: sudo -n oc-agent-exec [--no-network] [--private-tmp] -- <command> [args]...
set -euo pipefail

usage() { echo "usage: oc-agent-exec [--no-network] [--private-tmp] -- <command> [args]..." >&2; exit 2; }
unshare_args=(--mount --propagation private)
enter=(nsenter --net=/proc/1/ns/net)
private_tmp=0
while [ "$#" -gt 0 ]; do
  case "$1" in
    --no-network) unshare_args+=(--net); enter=() ;;
    --private-tmp) private_tmp=1 ;;
    --) shift; break ;;
    *) break ;;
  esac
  shift
done
[ "$#" -gt 0 ] || usage
[ "$(id -u)" = 0 ] || { echo "oc-agent-exec: must run as root, through sudo" >&2; exit 1; }
# A launch from Claude Code holds this lock while it runs as root, until it is
# the agent user's, so the job can wait for it, close launches, then kill what
# it started before reading anything the agent user wrote.
if [ "${SUDO_USER:-}" = oc-claude ]; then
  { exec 8>>/run/oc-agent/exec.lock && flock -s 8; } || { echo "oc-agent-exec: cannot take the exec lock" >&2; exit 1; }
  if [ -e /run/oc-agent/exec.closed ]; then
    echo "oc-agent-exec: the job is reading the agent's outputs; refusing to start" >&2
    exit 1
  fi
fi

# shellcheck disable=SC2016 # expanded by the inner shell
exec "${enter[@]}" unshare "${unshare_args[@]}" -- /bin/bash -c '
  if [ "$0" = 1 ]; then
    for spec in /tmp:2g:100k /var/tmp:256m:10k /dev/shm:1g:10k; do
      IFS=: read -r dir size inodes <<< "$spec"
      [ -d "$dir" ] && [ ! -L "$dir" ] || { echo "oc-agent-exec: $dir is not a plain directory" >&2; exit 1; }
      mount -t tmpfs -o "mode=1777,nosuid,nodev,size=${size},nr_inodes=${inodes}" oc-agent-tmp "$dir" || exit 1
    done
  fi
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
  # The exec lock is let go only once the process runs as the agent user.
  exec setpriv --reuid=agent --regid=agent --init-groups -- /bin/sh -c "exec 8>&- \"\$@\"" oc-agent-exec "$@"' "$private_tmp" "$@"
