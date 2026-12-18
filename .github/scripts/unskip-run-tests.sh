#!/usr/bin/env bash
# Runs the unskip-verify cell's scoped Playwright command as the unprivileged
# `agent` user, for the baseline, for the agent's own re-runs and for the final
# run. Installed root-owned as /usr/libexec/oc-agent/unskip-run-tests by
# oc-agent-sandbox-setup.sh; it takes no arguments, so the agent can run exactly
# this command and nothing else that executes test code.
#
# The run itself is oc-agent-playwright's: a copy of the suite in
# /home/agent/run, so the reports land there (/home/agent/run/json-report/
# results.json and friends), and no process of the agent user left afterwards.
#
# Reads /etc/unskip-run/{args,tasklist_v2}. Exits with Playwright's status.
set -uo pipefail

if [ "$#" -gt 0 ]; then
  echo "unskip-run-tests: takes no arguments" >&2
  exit 2
fi
tasklist_v2=$(cat /etc/unskip-run/tasklist_v2)
read -ra args < /etc/unskip-run/args

exec /usr/libexec/oc-agent/oc-agent-playwright --env "CAMUNDA_TASKLIST_V2_MODE_ENABLED=${tasklist_v2}" -- "${args[@]}"
