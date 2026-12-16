#!/usr/bin/env bash
# Runs `playwright test` on a copy of the suite as the unprivileged `agent` user
# (see oc-agent-sandbox-setup.sh), for every job step that runs test code an
# agent wrote or may have changed: unskip-run-tests and the nightly fix verify.
# Installed root-owned as /usr/local/bin/oc-agent-playwright. The agent itself
# is never offered it: it would choose the arguments.
#
# The agent user holds no credential, cannot read the runner user's home or
# processes, and reaches nothing but loopback, where the verify environment
# listens. Each run copies the suite (/etc/oc-agent/suite) to /home/agent/run,
# so the reports land there, and ends by killing every process of the agent user.
#
# Usage: oc-agent-playwright [--env NAME=VALUE]... [--report <file>] -- <playwright test args>...
#   --env     passes one variable to the run; only the names below are accepted
#   --report  copies json-report/results.json, read as the agent user, to <file>
#             once no process of the agent user is left; <file> is removed first
# Exits with Playwright's status, or 1 when the run could not be set up or
# cleaned up (then no report is written).
set -uo pipefail

usage() {
  echo "usage: oc-agent-playwright [--env NAME=VALUE]... [--report <file>] -- <playwright test args>..." >&2
  exit 2
}

passed_env=()
report=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --env)
      [ "$#" -ge 2 ] || usage
      case "${2%%=*}" in
        LOCAL_TEST | CAMUNDA_AUTH_STRATEGY | CAMUNDA_BASIC_AUTH_USERNAME | CAMUNDA_BASIC_AUTH_PASSWORD \
          | INCLUDE_SLACK_REPORTER | V2_STATELESS_TESTS | VERSION | CAMUNDA_TASKLIST_V2_MODE_ENABLED) ;;
        *)
          echo "oc-agent-playwright: --env ${2%%=*} is not accepted" >&2
          exit 2
          ;;
      esac
      [[ "$2" == *=* ]] || usage
      passed_env+=("$2")
      shift 2
      ;;
    --report)
      [ "$#" -ge 2 ] || usage
      report="$2"
      shift 2
      ;;
    --)
      shift
      break
      ;;
    *) usage ;;
  esac
done
[ -z "$report" ] || rm -f -- "$report"

suite=$(cat /etc/oc-agent/suite)
node_path=$(cat /etc/oc-agent/path)
run=/home/agent/run

as_agent() {
  sudo -n -u agent -- env -i \
    HOME=/home/agent \
    PATH="$node_path" \
    LANG=C.UTF-8 \
    CI=true \
    PLAYWRIGHT_BROWSERS_PATH=/opt/ms-playwright \
    "${passed_env[@]}" \
    "$@" 9>&-
}

# One sandbox call at a time. The lock's fd is closed for the agent user's
# processes, so none of them can keep holding it.
exec 9>/run/oc-agent/sandbox.lock || exit 1
flock -w 1900 9 || { echo "oc-agent-playwright: another sandbox call is still running" >&2; exit 1; }

/usr/local/bin/oc-agent-kill || exit 1
as_agent rm -rf "$run" || exit 1
as_agent mkdir -p "$run" || exit 1
tar -C "$suite" --exclude=./node_modules --exclude=./html-report --exclude=./json-report \
    --exclude=./test-results -cf - . | as_agent tar -C "$run" -xf - || exit 1
as_agent ln -s "$suite/node_modules" "$run/node_modules" || exit 1

cd "$run" || exit 1
status=0
as_agent timeout --kill-after=30 1800 npx --no-install playwright test "$@" || status=$?

# Nothing the tests started may outlive the run, so no process of the agent
# user is left to change what the runner reads next.
/usr/local/bin/oc-agent-kill || exit 1
if [ -n "$report" ]; then
  # Read as the agent user, so a symlink the tests left cannot reach a runner
  # file, and only a regular file under the cap: a FIFO or /dev/zero cannot
  # hang the job or fill the disk.
  # shellcheck disable=SC2024 # only the read needs the agent user
  if ! timeout 60 sudo -n -u agent -- /usr/bin/python3 -I /usr/local/bin/oc-agent-copy-regular \
      --max-bytes 67108864 "$run/json-report/results.json" - > "$report" 2>/dev/null \
      || ! [ -s "$report" ]; then
    rm -f -- "$report"
  fi
fi
exit "$status"
