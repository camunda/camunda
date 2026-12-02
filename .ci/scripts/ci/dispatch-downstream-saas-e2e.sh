#!/usr/bin/env bash
# Dispatches the SaaS E2E run to c8-cross-component-e2e-tests and confirms it
# actually started before handing off to wait-for-downstream-saas-e2e.sh.
#
# repository_dispatch is best-effort: GitHub answers the POST with 204 even when
# it drops the event and never creates a run. A bare dispatch therefore leaves
# the waiter polling a correlation id that will never appear until its 65min
# deadline fires -- the whole SaaS leg red with nothing to re-pick-up. So after
# each dispatch we watch, for a bounded window, for a run whose display_title
# carries this correlation id, and re-dispatch if none shows. A genuinely
# unavailable downstream still ends red, but in minutes rather than 65.
#
# Inputs (env): GH_TOKEN, CORRELATION_ID, DISPATCH_PAYLOAD (the full
# repository_dispatch body, event_type + client_payload).
set -euo pipefail

TARGET_REPO="camunda/c8-cross-component-e2e-tests"
WORKFLOW_FILE="playwright_saas_pr_trigger_monorepo.yml"
: "${CORRELATION_ID:?CORRELATION_ID is required}"
: "${DISPATCH_PAYLOAD:?DISPATCH_PAYLOAD is required}"

MAX_ATTEMPTS=3
# Watch this long for the run to register after each dispatch. Deliberately
# generous: a run that registers just after the window would be re-dispatched
# into a second INT cluster, so err toward waiting over duplicating.
CONFIRM_WINDOW=180
POLL_INTERVAL=15

dispatch() {
  gh api --method POST "/repos/$TARGET_REPO/dispatches" --input - <<<"$DISPATCH_PAYLOAD"
}

# Same correlation match the waiter uses: the downstream run-name folds the
# correlation id into its display_title, so contains() finds it.
find_run() {
  gh api "/repos/$TARGET_REPO/actions/workflows/$WORKFLOW_FILE/runs?event=repository_dispatch&per_page=50" \
    --jq '[.workflow_runs[]
           | select(.display_title != null and (.display_title | contains(env.CORRELATION_ID)))]
          | sort_by(.created_at) | last | .id // empty'
}

for attempt in $(seq 1 "$MAX_ATTEMPTS"); do
  echo "Dispatch attempt $attempt/$MAX_ATTEMPTS for correlation id: $CORRELATION_ID"
  # A failed POST may still have been accepted by GitHub, so we do not retry
  # blind: run the confirmation window either way and re-dispatch only once it
  # proves no run carries this correlation id.
  if ! dispatch; then
    echo "::warning::repository_dispatch POST failed on attempt $attempt; confirming before any retry."
  fi

  deadline=$(( $(date +%s) + CONFIRM_WINDOW ))
  lookup_ok=false
  while (( $(date +%s) < deadline )); do
    sleep "$POLL_INTERVAL"
    # A failed lookup is not "no run": treating it as one would re-dispatch into
    # a second cluster during an API outage. Keep retrying the read; a window
    # that never gets a clean read fails below instead of re-dispatching.
    if ! run_id="$(find_run)"; then
      echo "::warning::Downstream run lookup failed; retrying the read without re-dispatching."
      continue
    fi
    lookup_ok=true
    if [[ -n "$run_id" ]]; then
      echo "Downstream run started: https://github.com/$TARGET_REPO/actions/runs/$run_id"
      exit 0
    fi
    echo "No downstream run yet for correlation id; still watching..."
  done

  if [[ "$lookup_ok" == false ]]; then
    echo "::error::Could not confirm the downstream run: every lookup failed within ${CONFIRM_WINDOW}s of dispatch attempt $attempt. Not re-dispatching, to avoid a duplicate run."
    exit 1
  fi
  echo "::warning::No downstream run appeared within ${CONFIRM_WINDOW}s of dispatch attempt $attempt."
done

echo "::error::Downstream SaaS workflow never started after $MAX_ATTEMPTS dispatch attempts."
exit 1
