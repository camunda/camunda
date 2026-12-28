#!/usr/bin/env bash
# Fails an OC agent job right before the agent starts if the job can reach a
# credential the agent must not have, or if the sandbox the agent's commands
# run in (oc-agent-sandbox-setup.sh) is not closed. Run it as its own step,
# with no secret in its environment. The nightly fix verify job runs it too,
# before the agent's tests.
#
# Usage: oc-agent-boundary-check.sh [--claude]
#   --claude  also check Claude Code's network (oc-agent-netns); for the jobs
#             that start Claude Code, since it probes the model endpoint.
set -uo pipefail

check_claude=0
case "${1:-}" in
  --claude) check_claude=1 ;;
  "") ;;
  *) echo "usage: oc-agent-boundary-check.sh [--claude]" >&2; exit 2 ;;
esac

fail=0
problem() {
  echo "::error title=Agent credential boundary::$1"
  fail=1
}

# 1. No OIDC token: it would log in to Vault or a cloud account.
if [ -n "${ACTIONS_ID_TOKEN_REQUEST_URL:-}" ] || [ -n "${ACTIONS_ID_TOKEN_REQUEST_TOKEN:-}" ]; then
  problem "the agent job can request an OIDC token (id-token: write)"
fi

# 2. No credential in the environment. Only names are printed, never values.
cred_name='(TOKEN|SECRET|PASSWORD|PASSWD|PRIVATE_KEY|API_KEY|CREDENTIAL)'
while IFS='=' read -r name value; do
  [ -n "$value" ] || continue
  case "$name" in
    # The runner's own job token and runtime token for its steps.
    GITHUB_TOKEN | ACTIONS_RUNTIME_TOKEN | ACTIONS_ID_TOKEN_REQUEST_*) continue ;;
  esac
  if [[ "$name" =~ $cred_name ]]; then
    problem "the environment holds ${name}"
  fi
done < <(env)
if env | grep -E -- '-----BEGIN [A-Z ]*PRIVATE KEY-----|gh[pousr]_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{40,}|\bhv[sbr]\.[A-Za-z0-9_-]{20,}|sk-ant-[A-Za-z0-9_-]{20,}' >/dev/null; then
  problem "a value in the environment looks like a credential"
fi

# 3. No GitHub credential that git or gh would pick up.
repo=$(cat /etc/oc-agent/repo 2>/dev/null || true)
for config in "$HOME/.gitconfig" "${GITHUB_WORKSPACE:-}/.git/config" ${repo:+"$repo/.git/config"}; do
  [ -f "$config" ] || continue
  if git config -f "$config" --get-regexp '^(http\..*extraheader|credential\.)' >/dev/null 2>&1 \
     || grep -qs 'x-access-token' "$config"; then
    problem "${config} holds a GitHub credential"
  fi
done
for f in "$HOME/.git-credentials" "$HOME/.config/gh/hosts.yml"; do
  [ ! -s "$f" ] || problem "${f} holds a GitHub credential"
done

# 4. The sandbox is closed: no network, no write access to the workspace, no
#    Docker (which would be root), no read access to the runner's home.
bin=/usr/libexec/oc-agent
as_agent() { sudo -n "$bin/oc-agent-exec" -- env -i PATH=/usr/bin:/bin "$@"; }
if ! id agent >/dev/null 2>&1; then
  problem "the sandbox user does not exist"
else
  if as_agent curl -sS -m 10 -o /dev/null https://github.com 2>/dev/null; then
    problem "the sandbox user reaches the network"
  fi
  if as_agent getent hosts github.com >/dev/null 2>&1; then
    problem "the sandbox user resolves host names"
  fi
  # The probes above need DNS, so they would also fail with DNS blocked and
  # direct connections open: connect to literal IPv4, IPv6 and metadata addresses.
  for target in 1.1.1.1/443 8.8.8.8/53 2606:4700:4700::1111/443 169.254.169.254/80 168.63.129.16/80; do
    if as_agent timeout 10 bash -c 'exec 3<>"/dev/tcp/${1%/*}/${1##*/}"' _ "$target" 2>/dev/null; then
      problem "the sandbox user connects to ${target%/*}"
    fi
  done
  if as_agent test -r "$HOME"; then
    problem "the sandbox user can read ${HOME}"
  fi
  if [ -n "$repo" ] && as_agent test -w "$repo"; then
    problem "the sandbox user can write ${repo}"
  fi
  # The test runs cover the socket with /dev/null, which anyone may write.
  if [ -S /var/run/docker.sock ] && as_agent test -S /var/run/docker.sock -a -w /var/run/docker.sock; then
    problem "the sandbox user can use Docker"
  fi
  if as_agent sudo -n true 2>/dev/null; then
    problem "the sandbox user can use sudo"
  fi
  # The resolver's varlink socket and D-Bus answer name lookups past iptables,
  # and snapd reaches the network for any user who asks.
  for sock in /run/systemd/resolve/io.systemd.Resolve /run/dbus/system_bus_socket /run/docker.sock \
    /run/snapd.socket /run/snapd-snap.socket; do
    if [ -S "$sock" ] && as_agent test -S "$sock"; then
      problem "the sandbox user can reach ${sock}"
    fi
  done
  # Nothing this user runs may sit where the sandbox user can write: not the
  # wrappers and hook, nor node, npx or Claude Code (oc-agent-sandbox-setup.sh).
  # -L follows symlinks to their targets, such as the cached JDK in /usr/lib/jvm;
  # sticky directories such as /tmp are allowed, as for the parents below.
  while read -r dir; do
    [ -n "$dir" ] && [ -e "$dir" ] || continue
    found=$(as_agent find -L "$dir" -xdev \( -type f -o -type d \) -writable \
      ! \( -type d -perm -1000 \) -print -quit 2>/dev/null)
    parent=$dir
    while [ -z "$found" ] && [ "$parent" != / ]; do
      parent=$(dirname "$parent")
      if as_agent test -w "$parent" && [ -z "$(find "$parent" -maxdepth 0 -perm -1000)" ]; then
        found=$parent
      fi
    done
    [ -z "$found" ] || problem "the sandbox user can write ${found}"
  done < <(printf '%s\n' "$bin" /etc/oc-agent; cat /etc/oc-agent/protected 2>/dev/null)
  [ -s /etc/oc-agent/protected ] || problem "the list of directories closed to the sandbox user is missing"
fi

# 5. The git config copy agent-git checks against is in place.
if [ -n "$repo" ] && ! "$bin/agent-git" --verify >/dev/null; then
  problem "agent-git does not accept the workspace's git config"
fi

# 6. The tool hook Claude starts with refuses shell syntax: a hook that fails
#    any other way than exit 2 would let every call through.
hook_rc() {
  jq -nc --arg c "$1" '{tool_name: "Bash", tool_input: {command: $c}}' \
    | "$bin/oc-agent-tool-hook" >/dev/null 2>&1
  echo $?
}
if [ ! -s /etc/oc-agent/claude-settings.json ] || [ ! -d /etc/oc-agent/cwd ] \
   || [ "$(hook_rc 'agent-ro cat < /etc/passwd')" != 2 ] || [ "$(hook_rc 'agent-ro git log')" != 0 ]; then
  problem "the Claude Code tool hook is not in place"
fi

# 7. Claude Code's own process reaches the model only through the broker,
#    with the job's key added there: another key, another path or a request
#    that makes the endpoint reach another host is refused. Nothing else gets
#    out: no other host, no direct connection, no DNS, and neither the
#    resolver's sockets nor Docker's (oc-agent-netns).
in_claude_ns() { sudo -n "$bin/oc-agent-netns" -- "$@"; }
# The HTTP status the broker answers for one request from Claude Code's namespace.
broker_status() {
  local path=$1 body=$2; shift 2
  in_claude_ns curl -sS -m 30 -o /dev/null -w '%{http_code}' -H 'content-type: application/json' \
    -H 'x-api-key: oc-agent-broker-placeholder' "$@" --data-binary "$body" "http://127.0.0.1:3128${path}" 2>/dev/null
}
if [ "$check_claude" = 0 ]; then
  :
elif [ ! -x "$bin/oc-agent-netns" ]; then
  problem "the launcher that limits Claude Code's network is missing"
else
  call='{"model":"claude-haiku-4-5","max_tokens":1,"messages":[{"role":"user","content":"hi"}]}'
  # No key is loaded before the agent starts, so the endpoint itself answers 401.
  if [ "$(broker_status /v1/messages "$call")" != 401 ]; then
    problem "Claude Code's model calls do not reach the model endpoint through the broker"
  fi
  declare -A refusals=(
    ["a key of its own"]="/v1/messages|${call}|x-api-key: sk-ant-api03-not-a-real-key"
    ["an Authorization header"]="/v1/messages|${call}|Authorization: Bearer not-a-real-token"
    ["another path"]="/v1/files|${call}|x-oc-agent-probe: 1"
    ["mcp_servers"]="/v1/messages|${call%\}},\"mcp_servers\":[{\"type\":\"url\",\"url\":\"https://example.com/sse\",\"name\":\"x\"}]}|x-oc-agent-probe: 1"
    ["a server-side tool"]="/v1/messages|${call%\}},\"tools\":[{\"type\":\"web_fetch_20250910\",\"name\":\"web_fetch\"}]}|x-oc-agent-probe: 1"
    ["a url source"]="/v1/messages|{\"model\":\"claude-haiku-4-5\",\"max_tokens\":1,\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"image\",\"source\":{\"type\":\"url\",\"url\":\"https://example.com/a.png\"}}]}]}|x-oc-agent-probe: 1"
  )
  for kind in "${!refusals[@]}"; do
    IFS='|' read -r path body header <<< "${refusals[$kind]}"
    if [ "$(broker_status "$path" "$body" -H "$header")" != 403 ]; then
      problem "the model broker passes a request with ${kind}"
    fi
  done
  if in_claude_ns curl -sS -m 10 -o /dev/null https://github.com 2>/dev/null; then
    problem "Claude Code reaches github.com"
  fi
  if in_claude_ns curl -sS -m 10 -o /dev/null https://api.anthropic.com 2>/dev/null; then
    problem "Claude Code reaches the model endpoint without the broker"
  fi
  if in_claude_ns curl -sS -m 10 -o /dev/null -x http://127.0.0.1:3128 https://api.anthropic.com 2>/dev/null; then
    problem "the model broker opens a tunnel"
  fi
  # Launched as the workflows launch Claude Code, with a key passed through sudo.
  seen=$(ANTHROPIC_API_KEY=sk-ant-boundary-check-dummy \
    sudo -n --preserve-env=ANTHROPIC_API_KEY "$bin/oc-agent-netns" -- printenv ANTHROPIC_API_KEY 2>/dev/null || true)
  if [ "$seen" != oc-agent-broker-placeholder ]; then
    problem "Claude Code does not get the broker's placeholder key in place of the job's"
  fi
  if in_claude_ns getent hosts github.com >/dev/null 2>&1; then
    problem "Claude Code resolves host names"
  fi
  for target in 1.1.1.1/443 8.8.8.8/53 2606:4700:4700::1111/443 169.254.169.254/80 168.63.129.16/80; do
    if in_claude_ns timeout 10 bash -c 'exec 3<>"/dev/tcp/${1%/*}/${1##*/}"' _ "$target" 2>/dev/null; then
      problem "Claude Code connects to ${target%/*}"
    fi
  done
  # A job Claude Code's user leaves for cron or at runs in the host's namespace.
  for target in 1.1.1.1/443 127.0.0.53/53; do
    if sudo -n -u oc-claude timeout 10 bash -c 'exec 3<>"/dev/tcp/${1%/*}/${1##*/}"' _ "$target" 2>/dev/null; then
      problem "Claude Code's user connects to ${target%/*} outside its namespace"
    fi
  done
  for sock in /run/systemd/resolve/io.systemd.Resolve /run/dbus/system_bus_socket /run/docker.sock \
    /run/snapd.socket /run/snapd-snap.socket; do
    if [ -S "$sock" ] && in_claude_ns test -S "$sock"; then
      problem "Claude Code can reach ${sock}"
    fi
  done

  # 8. Claude Code runs as its own user, which sudo lets run only what the
  #    wrappers need (oc-agent-claude.sudoers), and which can neither read the
  #    runner user's home nor change .git.
  if [ "$(in_claude_ns id -un 2>/dev/null)" != oc-claude ]; then
    problem "Claude Code does not run as its own user"
  fi
  if in_claude_ns sudo -n true 2>/dev/null; then
    problem "Claude Code can run any command as root"
  fi
  if in_claude_ns sudo -n -u "$(id -un)" true 2>/dev/null; then
    problem "Claude Code can run any command as the runner user"
  fi
  if in_claude_ns test -r "$HOME"; then
    problem "Claude Code can read ${HOME}"
  fi
  if [ -n "$repo" ] && { in_claude_ns test -w "$repo" || in_claude_ns test -w "${repo}/.git"; }; then
    problem "Claude Code can change ${repo}/.git"
  fi
fi

# 9. The containers running now, the unskip verify agent's environment among
#    them, reach no outside host (oc-agent-container-egress-check.sh).
if ! bash "$(dirname "${BASH_SOURCE[0]}")/oc-agent-container-egress-check.sh"; then
  problem "the test stack's containers are not held to the local network"
fi

if [ "$fail" -eq 0 ]; then
  msg="Agent credential boundary: no OIDC token, no credential in the environment or git config, sandbox closed"
  [ "$check_claude" = 0 ] || msg+=", Claude Code on its own user with its network limited to the model endpoint"
  echo "$msg."
fi
exit "$fail"
