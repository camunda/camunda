#!/usr/bin/env bash
# Runs a read-only command for an OC fix agent as the unprivileged `agent` user
# (see oc-agent-sandbox-setup.sh), so an option that runs or writes something,
# such as `git grep -O<cmd>` or `git log --output=<file>`, gets nothing: the
# agent user holds no credential, cannot write the workspace and has no network.
# Installed as /usr/libexec/oc-agent/agent-ro.
#
# Usage: agent-ro <command> [args...]
#   Runs from the workspace's repository root, so relative paths start there.
set -uo pipefail

cmd="${1:-}"
shift || true
case "$cmd" in
  git)
    case "${1:-}" in
      log | show | diff | status | blame | grep | rev-parse | ls-files | ls-tree) ;;
      *)
        echo "agent-ro: git ${1:-} is not offered" >&2
        exit 2
        ;;
    esac
    ;;
  jq | head | tail | ls | wc | unzip | cat | find | sort | uniq | cut | grep) ;;
  *)
    echo "agent-ro: '${cmd}' is not offered (git, jq, head, tail, ls, wc, unzip, cat, find, sort, uniq, cut, grep)" >&2
    exit 2
    ;;
esac

# One sandbox call at a time (see oc-agent-sandbox-setup.sh). The lock's fd is
# closed for the agent user's processes, so none of them can keep holding it.
exec 9>/run/oc-agent/sandbox.lock || exit 1
flock -w 1900 9 || { echo "agent-ro: another sandbox call is still running" >&2; exit 1; }

cd "$(cat /etc/oc-agent/repo)" || exit 1
status=0
sudo -n /usr/libexec/oc-agent/oc-agent-exec --no-network -- env -i \
  HOME=/home/agent \
  PATH="$(cat /etc/oc-agent/path)" \
  LANG=C.UTF-8 \
  GIT_CONFIG_NOSYSTEM=1 \
  GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=safe.directory GIT_CONFIG_VALUE_0='*' \
  GIT_OPTIONAL_LOCKS=0 GIT_PAGER=cat PAGER=cat \
  timeout --kill-after=10 120 "$cmd" "$@" 9>&- || status=$?
/usr/libexec/oc-agent/oc-agent-kill || exit 1
exit "$status"
