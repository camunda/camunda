#!/usr/bin/env bash
# Runs `playwright test` on a copy of the suite as the unprivileged `agent` user
# (see oc-agent-sandbox-setup.sh), for every job step that runs test code an
# agent wrote or may have changed: unskip-run-tests and the nightly fix verify.
# Installed root-owned as /usr/libexec/oc-agent/oc-agent-playwright. The agent itself
# is never offered it: it would choose the arguments.
#
# The agent user holds no credential, cannot read the runner user's home or
# processes, and reaches nothing but loopback, where the verify environment
# listens. Each run copies the suite (/etc/oc-agent/suite) to /home/agent/run,
# so the reports land there, and ends by killing every process of the agent user.
# It starts from a fresh HOME and a private, empty /tmp, /var/tmp and /dev/shm
# (oc-agent-exec --private-tmp), so nothing an earlier run or agent-ro call left
# (an ~/.npmrc that preloads code, say) reaches this one, and nothing the tests
# write to those directories outlives the run.
#
# Usage: oc-agent-playwright [--env NAME=VALUE]... [--report <file>] [--results <dir>] [--stdout <file>]
#                            [--timeout <seconds>] -- <playwright test args>...
#   --env     passes one variable to the run; only the names below are accepted
#   --report  copies json-report/results.json, read as the agent user, to <file>
#             once no process of the agent user is left; <file> is removed first
#   --results copies test-results/ (traces, screenshots) to <dir>, which must
#             not exist yet, on the same terms: regular files only, under a size cap
#             (oc-agent-untar-regular); <dir> is left out when that fails
#   --stdout  writes the run's standard output to <file> on the same terms
#             (for `--list --reporter=json`, which prints its report)
#   --timeout stops the run after <seconds>, at most 3600 (default 1800)
# Exits with Playwright's status, or 1 when the run could not be set up or
# cleaned up (then no report is written).
set -uo pipefail

usage() {
  echo "usage: oc-agent-playwright [--env NAME=VALUE]... [--report <file>] [--results <dir>] [--stdout <file>] [--timeout <seconds>] -- <playwright test args>..." >&2
  exit 2
}

passed_env=()
report=""
results=""
stdout_file=""
run_timeout=1800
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
    --results)
      [ "$#" -ge 2 ] || usage
      results="$2"
      shift 2
      ;;
    --stdout)
      [ "$#" -ge 2 ] || usage
      stdout_file="$2"
      shift 2
      ;;
    --timeout)
      [ "$#" -ge 2 ] || usage
      [[ "$2" =~ ^[1-9][0-9]{0,3}$ ]] && [ "$2" -le 3600 ] || usage
      run_timeout="$2"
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
[ -z "$stdout_file" ] || rm -f -- "$stdout_file"
if [ -n "$results" ] && { [ -e "$results" ] || [ -L "$results" ]; }; then
  echo "oc-agent-playwright: $results already exists; --results takes a new directory" >&2
  exit 2
fi
out=$(mktemp) || exit 1
trap 'rm -f -- "$out"' EXIT

suite=$(cat /etc/oc-agent/suite)
node_path=$(cat /etc/oc-agent/path)
run=/home/agent/run
home=/home/agent/home

as_agent() {
  sudo -n /usr/libexec/oc-agent/oc-agent-exec --private-tmp -- env -i \
    HOME="$home" \
    npm_config_userconfig=/dev/null \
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
flock -w $((run_timeout + 100)) 9 || { echo "oc-agent-playwright: another sandbox call is still running" >&2; exit 1; }

/usr/libexec/oc-agent/oc-agent-kill || exit 1
sudo -n find /tmp /var/tmp /dev/shm -xdev -mindepth 1 -user agent -delete || exit 1
as_agent rm -rf "$run" "$home" || exit 1
as_agent mkdir -p "$run" "$home" || exit 1
tar -C "$suite" --exclude=./node_modules --exclude=./html-report --exclude=./json-report \
    --exclude=./test-results -cf - . | as_agent tar -C "$run" -xf - || exit 1
as_agent ln -s "$suite/node_modules" "$run/node_modules" || exit 1

cd "$run" || exit 1
status=0
if [ -n "$stdout_file" ]; then
  as_agent timeout --kill-after=30 "$run_timeout" npx --no-install playwright test "$@" > "$out" || status=$?
else
  as_agent timeout --kill-after=30 "$run_timeout" npx --no-install playwright test "$@" || status=$?
fi

# Nothing the tests started may outlive the run, so no process of the agent
# user is left to change what the runner reads next.
/usr/libexec/oc-agent/oc-agent-kill || exit 1
# A rename replaces the path itself: it never writes through a symlink or into
# a directory the tests left there, and a sticky /tmp refuses one they own.
if [ -n "$stdout_file" ]; then
  dest=$(mktemp -- "$(dirname -- "$stdout_file")/.oc-agent-stdout.XXXXXX") || exit 1
  cp -- "$out" "$dest" && mv -fT -- "$dest" "$stdout_file" || { rm -f -- "$dest"; exit 1; }
fi
if [ -n "$report" ]; then
  # Read as the agent user, so a symlink the tests left cannot reach a runner
  # file, and only a regular file under the cap: a FIFO or /dev/zero cannot
  # hang the job or fill the disk.
  # shellcheck disable=SC2024 # only the read needs the agent user
  if ! timeout 60 sudo -n /usr/libexec/oc-agent/oc-agent-exec --no-network -- \
      /usr/bin/python3 -I /usr/libexec/oc-agent/oc-agent-copy-regular \
      --max-bytes 67108864 "$run/json-report/results.json" - > "$report" 2>/dev/null \
      || ! [ -s "$report" ]; then
    rm -f -- "$report"
  fi
fi
if [ -n "$results" ] && [ -d "$run/test-results" ]; then
  # Packed as the agent user, unpacked here into a directory created for it.
  # shellcheck disable=SC2024 # only the read needs the agent user
  if ! timeout 300 sudo -n /usr/libexec/oc-agent/oc-agent-exec --no-network -- \
      tar -C "$run/test-results" -cf - . 2>/dev/null \
      | timeout 300 /usr/bin/python3 -I /usr/libexec/oc-agent/oc-agent-untar-regular "$results"; then
    rm -rf -- "$results"
    echo "oc-agent-playwright: could not copy test-results out of the sandbox; left out" >&2
  fi
fi
exit "$status"
