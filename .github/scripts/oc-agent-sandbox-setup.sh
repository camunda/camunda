#!/usr/bin/env bash
# Prepares the runner for an OC agent job (nightly fix, unskip verify,
# flakiness, review response) before Claude Code starts, and the nightly fix
# verify job before it runs the agent's tests.
#
# Claude Code runs as its own user, oc-claude, which holds the model key while
# it runs. It may write the workspace but not .git, cannot read the runner
# user's home, and may run through sudo only what the wrappers below need
# (oc-agent-claude.sudoers). Still, no tool the agent may call can be allowed to
# run code it chose. Commands that read files or run test code instead go
# through the wrappers installed here, which run them as the unprivileged
# `agent` user:
#   agent-ro <cmd> ...      read-only commands (git log, jq, unzip -p, ...)
#   agent-lint <tool> ...   tsc, prettier and eslint with fixed flags (caller)
#   agent-git <sub> ...     the git commands of the nightly fix (runner user)
#   unskip-run-tests        the unskip cell's scoped Playwright run
#   oc-agent-playwright     any Playwright run of the jobs (never the agent's)
# The agent user has no credential, cannot read the runner user's home or
# processes, cannot write to the workspace, and can reach nothing but loopback.
#
# Claude Code itself starts through oc-agent-netns, in a network namespace
# whose only way out is the model broker started here: it holds the job's key,
# sends Claude Code's model calls on with it, and refuses every other request.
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
if ! id oc-claude >/dev/null 2>&1; then
  sudo useradd --create-home --shell /usr/sbin/nologin oc-claude
fi
sudo chmod 700 /home/oc-claude
command -v setfacl >/dev/null 2>&1 \
  || { sudo apt-get update -q && sudo apt-get install -y -q acl; } >/dev/null
# The runner's home holds the job's step files, git config and tool state.
sudo chmod 750 "$HOME"

node_path=/usr/local/bin:/usr/bin:/bin
if command -v node >/dev/null 2>&1; then
  node_path="$(dirname "$(command -v node)"):${node_path}"
fi
sudo install -d -m 755 /etc/oc-agent
# The wrappers take one lock for a whole call, since each ends by killing every
# process of the agent user and unskip-run-tests reuses one run directory.
# Owned by this user, open to Claude Code's, and closed to the agent user,
# which cannot hold it.
sudo install -d -o "$(id -u)" -g "$(id -g)" -m 700 /run/oc-agent
[ -f /run/oc-agent/sandbox.lock ] || install -m 600 /dev/null /run/oc-agent/sandbox.lock
[ -f /run/oc-agent/git.lock ] || install -m 600 /dev/null /run/oc-agent/git.lock
[ -f /run/oc-agent/exec.lock ] || install -m 600 /dev/null /run/oc-agent/exec.lock
sudo setfacl -m u:oc-claude:x /run/oc-agent
sudo setfacl -m u:oc-claude:rw /run/oc-agent/sandbox.lock
printf '%s\n' "$suite" | sudo tee /etc/oc-agent/suite >/dev/null
printf '%s\n' "$node_path" | sudo tee /etc/oc-agent/path >/dev/null

# The wrappers and the tool hook live in a directory only root can change:
# hosted images leave /usr/local/bin open to every user, and a hook or wrapper
# the agent user swapped would run as this user, with the model key.
bin=/usr/libexec/oc-agent
sudo install -d -o root -g root -m 755 "$bin"
sudo install -o root -g root -m 755 "$scripts/oc-agent-exec.sh" "$bin/oc-agent-exec"
sudo install -o root -g root -m 755 "$scripts/oc-agent-ro.sh" "$bin/agent-ro"
sudo install -o root -g root -m 755 "$scripts/oc-agent-lint.sh" "$bin/agent-lint"
sudo install -o root -g root -m 755 "$scripts/oc-agent-eslint.sh" "$bin/oc-agent-eslint"
sudo install -o root -g root -m 755 "$scripts/unskip-run-tests.sh" "$bin/unskip-run-tests"
sudo install -o root -g root -m 755 "$scripts/oc-agent-playwright.sh" "$bin/oc-agent-playwright"
sudo install -o root -g root -m 755 "$scripts/oc-agent-kill.sh" "$bin/oc-agent-kill"
sudo install -o root -g root -m 755 "$scripts/oc-agent-git.sh" "$bin/agent-git"
sudo install -o root -g root -m 755 "$scripts/oc-agent-tool-hook.py" "$bin/oc-agent-tool-hook"
sudo install -o root -g root -m 755 "$scripts/oc-agent-copy-regular.py" "$bin/oc-agent-copy-regular"
sudo install -o root -g root -m 755 "$scripts/oc-agent-untar-regular.py" "$bin/oc-agent-untar-regular"
sudo install -o root -g root -m 755 "$scripts/oc-agent-netns.sh" "$bin/oc-agent-netns"
sudo install -o root -g root -m 755 "$scripts/oc-agent-model-broker.py" "$bin/oc-agent-model-broker"
sudo install -o root -g root -m 755 "$scripts/oc-agent-egress-bridge.py" "$bin/oc-agent-egress-bridge"
# Later steps, Claude Code's included, find the wrappers here before anything else.
[ -z "${GITHUB_PATH:-}" ] || echo "$bin" >> "$GITHUB_PATH"
printf '%s\n' "$(id -un)" | sudo tee /etc/oc-agent/runner >/dev/null

# A broken sudoers file would lock this job out of sudo, so it is checked first.
sudoers=$(mktemp)
sed "s/@RUNNER@/$(id -un)/" "$scripts/oc-agent-claude.sudoers" > "$sudoers"
sudo visudo -cqf "$sudoers" || { echo "::error::the sudoers rules for Claude Code's user do not parse"; exit 1; }
sudo install -o root -g root -m 440 "$sudoers" /etc/sudoers.d/oc-agent-claude
rm -f "$sudoers"

# Everything else this user runs must be out of the agent user's reach too:
# hosted images make /usr/local/bin, /usr/local/lib/node_modules and /opt
# writable by everyone, and node, npx and Claude Code itself live there. Take
# other users' write access away under each directory on PATH, the global npm
# prefix, /usr/local and /opt, and from any parent of them that would let the
# directory be swapped (a sticky one, such as /tmp, would not).
protected=(/usr/local /opt "$(npm prefix -g 2>/dev/null || true)")
IFS=: read -ra path_dirs <<< "$PATH"
protected+=("${path_dirs[@]}")
for dir in "${protected[@]}"; do
  [ -n "$dir" ] && [ -e "$dir" ] || continue
  case "$dir" in "$HOME" | "$HOME"/*) continue ;; esac
  sudo find "$dir" -xdev ! -type l -perm -o+w -exec chmod o-w {} +
  parent=$dir
  while [ "$parent" != / ]; do
    parent=$(dirname "$parent")
    if [ -n "$(find "$parent" -maxdepth 0 -perm -o+w ! -perm -1000)" ]; then
      sudo chmod o-w "$parent"
    fi
  done
  printf '%s\n' "$dir"
done | sudo tee /etc/oc-agent/protected >/dev/null

sudo install -d -m 755 /etc/oc-agent/cwd
# Without telemetry, error reports and update checks, the model endpoint is the
# only host Claude Code needs, and the model calls are all the broker passes.
jq -n '{env: {CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC: "1", DISABLE_AUTOUPDATER: "1"},
        hooks: {PreToolUse: [{matcher: "Bash|Edit|Write|MultiEdit|NotebookEdit",
                              hooks: [{type: "command", command: "/usr/libexec/oc-agent/oc-agent-tool-hook"}]}]}}' \
  | sudo tee /etc/oc-agent/claude-settings.json >/dev/null

# agent-git and the jobs that run git after the agent check the workspace's
# git config against this copy, taken before the agent starts.
repo=$(git -C "$suite" rev-parse --show-toplevel)
printf '%s\n' "$repo" | sudo tee /etc/oc-agent/repo >/dev/null
# actions/checkout leaves its sparse settings in config.worktree after unsetting
# extensions.worktreeConfig. Git then ignores the file, but agent-git refuses any.
if [ "$(git -C "$repo" config --local --type=bool --get extensions.worktreeConfig || true)" != true ]; then
  rm -f "${repo}/.git/config.worktree"
fi
sha256sum "${repo}/.git/config" | sudo tee /etc/oc-agent/git-config.sha256 >/dev/null

# Claude Code's user may write the workspace, outside .git and node_modules,
# but not the top directory, where it could swap .git for one of its own.
# Symlinks are skipped, since setfacl would change what they point to. Default
# entries let each writer keep access to what the other creates: agent-git
# switch recreates files as the runner. The top directory gets them alone.
runner=$(id -un)
sudo find "$repo" -xdev -mindepth 1 \( -path "${repo}/.git" -o -name node_modules \) -prune \
  -o -type d -exec setfacl -m "u:oc-claude:rwX,d:u:oc-claude:rwX,d:u:${runner}:rwX" {} + \
  -o -type f -exec setfacl -m u:oc-claude:rwX {} +
sudo setfacl -m "d:u:oc-claude:rwX,d:u:${runner}:rwX" "$repo"
# The jobs check after the agent that no node_modules was swapped for another.
find "$repo" -xdev -path "${repo}/.git" -prune -o -name node_modules -prune -printf '%i %y %C@ %p\n' \
  | LC_ALL=C sort | sudo tee /etc/oc-agent/node-modules >/dev/null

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

# The test stack's containers run as Docker's own processes, outside the limits
# on both users, and the agent's tests can steer them. They may reach each
# other and the host, nothing beyond. Docker runs DOCKER-USER first in FORWARD
# and keeps it when it restarts; image pulls go out from the host and pass.
for ipt in iptables ip6tables; do
  sudo "$ipt" -L DOCKER-USER >/dev/null 2>&1 || sudo "$ipt" -N DOCKER-USER
  if ! sudo "$ipt" -L OC_CONTAINER_OUT >/dev/null 2>&1; then
    sudo "$ipt" -N OC_CONTAINER_OUT
    sudo "$ipt" -A OC_CONTAINER_OUT -o docker0 -j RETURN
    sudo "$ipt" -A OC_CONTAINER_OUT -o br-+ -j RETURN
    sudo "$ipt" -A OC_CONTAINER_OUT -j REJECT
  fi
  for bridge in docker0 'br-+'; do
    if ! sudo "$ipt" -C DOCKER-USER -i "$bridge" -j OC_CONTAINER_OUT 2>/dev/null; then
      sudo "$ipt" -I DOCKER-USER 1 -i "$bridge" -j OC_CONTAINER_OUT
    fi
  done
done
# Docker's resolver sends the containers' outside lookups from the host's own
# network, past the rule above, so it gets an upstream that refuses them. Its
# own lookups, for image pulls, keep the host's resolver. 192.0.2.53 is in a
# range reserved for documentation.
dns_sink=192.0.2.53
if ! sudo iptables -C OUTPUT -d "$dns_sink" -j REJECT 2>/dev/null; then
  sudo iptables -I OUTPUT 1 -d "$dns_sink" -j REJECT
fi
daemon=/etc/docker/daemon.json
if [ "$(sudo jq -c '.dns' "$daemon" 2>/dev/null)" != "[\"${dns_sink}\"]" ]; then
  running=$(docker ps -q) || { echo "::error::cannot list the running containers"; exit 1; }
  if [ -n "$running" ]; then
    echo "::error::containers already run; Docker cannot restart to refuse their lookups"
    exit 1
  fi
  current=$(sudo cat "$daemon" 2>/dev/null) || true
  [ -n "$current" ] || current='{}'
  jq --arg sink "$dns_sink" '.dns = [$sink]' <<< "$current" | sudo tee "$daemon.oc-agent" >/dev/null
  sudo mv "$daemon.oc-agent" "$daemon"
  sudo systemctl restart docker
  for _ in $(seq 60); do
    docker info >/dev/null 2>&1 && break
    sleep 1
  done
  docker info >/dev/null 2>&1 || { echo "::error::Docker did not come back after the restart"; exit 1; }
fi

# Claude Code's user has no use for the host's network: its own namespace has
# only the broker. Anything it starts outside that namespace, through cron, at
# or another service that runs a user's jobs, is refused here.
for ipt in iptables ip6tables; do
  if ! sudo "$ipt" -C OUTPUT -m owner --uid-owner oc-claude -j REJECT 2>/dev/null; then
    sudo "$ipt" -I OUTPUT 1 -m owner --uid-owner oc-claude -j REJECT
  fi
done
# A job either user leaves for cron or at would also start outside the mount
# namespace that hides the resolver's socket.
for deny in /etc/cron.deny /etc/at.deny; do
  for user in oc-claude agent; do
    sudo grep -qx "$user" "$deny" 2>/dev/null || echo "$user" | sudo tee -a "$deny" >/dev/null
  done
done

# Only root can reach the broker's socket and its key file, which
# oc-agent-netns writes. Its log, which names refused paths, stays on the runner.
egress=/run/oc-agent-egress
sudo install -d -o root -g root -m 700 "$egress"
if ! sudo test -S "$egress/broker.sock"; then
  sudo setsid -f /bin/sh -c 'exec /usr/bin/python3 -I "$1" "$2/broker.sock" "$2/model-key" >>"$2/broker.log" 2>&1' \
    _ "$bin/oc-agent-model-broker" "$egress" </dev/null
  for _ in $(seq 50); do
    sudo test -S "$egress/broker.sock" && break
    sleep 0.1
  done
  sudo test -S "$egress/broker.sock" || { echo "::error::the model broker did not start"; exit 1; }
fi

if sudo -n "$bin/oc-agent-exec" -- env -i PATH=/usr/bin:/bin curl -sS -m 10 -o /dev/null https://github.com 2>/dev/null; then
  echo "::error::the agent user can still reach the network"
  exit 1
fi
if sudo -n "$bin/oc-agent-exec" -- test -r "$HOME"; then
  echo "::error::the agent user can still read ${HOME}"
  exit 1
fi
if sudo -n -u oc-claude -- test -r "$HOME"; then
  echo "::error::Claude Code's user can still read ${HOME}"
  exit 1
fi
echo "The agent sandbox is ready for ${suite}."
