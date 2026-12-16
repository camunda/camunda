#!/usr/bin/env bash
# Prepares the runner for an OC agent job (nightly fix, unskip verify,
# flakiness, review response) before Claude Code starts, and the nightly fix
# verify job before it runs the agent's tests.
#
# Claude Code runs as the runner user, which holds the model key and has
# passwordless sudo, so no tool the agent may call can be allowed to run code it
# chose. Commands that read files or run test code instead go through the
# wrappers installed here, which run them as the unprivileged `agent` user:
#   agent-ro <cmd> ...      read-only commands (git log, jq, unzip -p, ...)
#   agent-lint <tool> ...   tsc, prettier and eslint with fixed flags (runner user)
#   unskip-run-tests        the unskip cell's scoped Playwright run
#   oc-agent-playwright     any Playwright run of the jobs (never the agent's)
# The agent user has no credential, cannot read the runner user's home or
# processes, cannot write to the workspace, and can reach nothing but loopback.
#
# Claude Code starts with --settings /etc/oc-agent/claude-settings.json, whose
# hook (oc-agent-tool-hook) refuses shell syntax the runner's shell would act
# on, and from /etc/oc-agent/cwd, a directory the agent cannot write.
#
# Usage: oc-agent-sandbox-setup.sh <suite dir>
#   The workspace holding the suite must sit outside the runner user's home.
set -euo pipefail

suite="$1"
scripts="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

case "$suite" in
  "$HOME"/*)
    echo "::error::the workspace must sit outside ${HOME}, which the agent user cannot read"
    exit 1
    ;;
esac

if ! id agent >/dev/null 2>&1; then
  sudo useradd --create-home --shell /usr/sbin/nologin agent
fi
sudo chmod 755 /home/agent
# The runner's home holds the job's step files, git config and tool state.
sudo chmod 750 "$HOME"

node_path=/usr/local/bin:/usr/bin:/bin
if command -v node >/dev/null 2>&1; then
  node_path="$(dirname "$(command -v node)"):${node_path}"
fi
sudo install -d -m 755 /etc/oc-agent
# The wrappers take one lock for a whole call, since each ends by killing every
# process of the agent user and unskip-run-tests reuses one run directory.
# Owned by this user and closed to the agent user, which cannot hold it.
sudo install -d -o "$(id -u)" -g "$(id -g)" -m 700 /run/oc-agent
printf '%s\n' "$suite" | sudo tee /etc/oc-agent/suite >/dev/null
printf '%s\n' "$node_path" | sudo tee /etc/oc-agent/path >/dev/null

sudo install -m 755 "$scripts/oc-agent-ro.sh" /usr/local/bin/agent-ro
sudo install -m 755 "$scripts/oc-agent-lint.sh" /usr/local/bin/agent-lint
sudo install -m 755 "$scripts/oc-agent-eslint.sh" /usr/local/bin/oc-agent-eslint
sudo install -m 755 "$scripts/unskip-run-tests.sh" /usr/local/bin/unskip-run-tests
sudo install -m 755 "$scripts/oc-agent-playwright.sh" /usr/local/bin/oc-agent-playwright
sudo install -m 755 "$scripts/oc-agent-kill.sh" /usr/local/bin/oc-agent-kill
sudo install -m 755 "$scripts/oc-agent-git.sh" /usr/local/bin/agent-git
sudo install -m 755 "$scripts/oc-agent-tool-hook.py" /usr/local/bin/oc-agent-tool-hook
sudo install -m 755 "$scripts/oc-agent-copy-regular.py" /usr/local/bin/oc-agent-copy-regular
sudo install -d -m 755 /etc/oc-agent/cwd
jq -n '{hooks: {PreToolUse: [{matcher: "Bash|Edit|Write|MultiEdit|NotebookEdit",
                              hooks: [{type: "command", command: "/usr/local/bin/oc-agent-tool-hook"}]}]}}' \
  | sudo tee /etc/oc-agent/claude-settings.json >/dev/null

# agent-git and the jobs that run git after the agent check the workspace's
# git config against this copy, taken before the agent starts.
repo=$(git -C "$suite" rev-parse --show-toplevel)
printf '%s\n' "$repo" | sudo tee /etc/oc-agent/repo >/dev/null
sha256sum "${repo}/.git/config" | sudo tee /etc/oc-agent/git-config.sha256 >/dev/null

# DNS is refused even on loopback: the local resolver would forward a query,
# and with it whatever the query name carries.
for ipt in iptables ip6tables; do
  if ! sudo "$ipt" -L AGENT_OUT >/dev/null 2>&1; then
    sudo "$ipt" -N AGENT_OUT
    sudo "$ipt" -A AGENT_OUT -p udp --dport 53 -j REJECT
    sudo "$ipt" -A AGENT_OUT -p tcp --dport 53 -j REJECT
    sudo "$ipt" -A AGENT_OUT -o lo -j ACCEPT
    sudo "$ipt" -A AGENT_OUT -j REJECT
    sudo "$ipt" -I OUTPUT 1 -m owner --uid-owner agent -j AGENT_OUT
  fi
done

if sudo -n -u agent -- env -i PATH=/usr/bin:/bin curl -sS -m 10 -o /dev/null https://github.com 2>/dev/null; then
  echo "::error::the agent user can still reach the network"
  exit 1
fi
if sudo -n -u agent -- test -r "$HOME"; then
  echo "::error::the agent user can still read ${HOME}"
  exit 1
fi
echo "The agent sandbox is ready for ${suite}."
