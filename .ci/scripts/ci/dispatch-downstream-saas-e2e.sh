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
  if ! dispatch; then
    echo "::warning::repository_dispatch POST failed on attempt $attempt; retrying."
    sleep $(( attempt * 5 ))
    continue
  fi

  deadline=$(( $(date +%s) + CONFIRM_WINDOW ))
  while (( $(date +%s) < deadline )); do
    sleep "$POLL_INTERVAL"
    run_id="$(find_run 2>/dev/null || true)"
    if [[ -n "${run_id:-}" ]]; then
      echo "Downstream run started: https://github.com/$TARGET_REPO/actions/runs/$run_id"
      exit 0
    fi
    echo "No downstream run yet for correlation id; still watching..."
  done
  echo "::warning::No downstream run appeared within ${CONFIRM_WINDOW}s of dispatch attempt $attempt."
done

echo "::error::Downstream SaaS workflow never started after $MAX_ATTEMPTS dispatch attempts."
exit 1
