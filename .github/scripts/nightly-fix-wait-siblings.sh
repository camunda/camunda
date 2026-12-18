#!/usr/bin/env bash
# Waits until no older nightly fix run of the same version is still running.
# The serialize job runs it to queue a run; publish runs it again with --once,
# because "Re-run failed jobs" does not repeat a serialize job that succeeded,
# and a re-run's later jobs could otherwise overlap a newer same-version run.
#
# Usage: nightly-fix-wait-siblings.sh [--once]
#   --once  fail instead of waiting when an older run is still going
# Env: GH_TOKEN, GH_REPO, VERSION, SELF_RUN_ID
set -euo pipefail

once=false
[ "${1:-}" != "--once" ] || once=true
failed_reads=0

# Wait only on runs AHEAD of us, ordered by when the current attempt
# started (`startedAt` is run_started_at, which GitHub resets on every
# re-run), with the run id breaking same-second ties.
#
# Ordering on the run id alone would be wrong for a re-run: a re-run
# keeps its original, LOWER run id, so it would see no predecessor and
# start immediately beside a newer agent already past this gate.
# Ordering on the attempt's start puts a re-run at the back of the
# queue, where it belongs. Still a total order, so the queue can
# neither deadlock (no two runs ever wait on each other) nor starve
# (every run has finitely many predecessors). A run never counts
# itself: its own startedAt equals self_started and its id is not
# less than its own.
#
# Match the run title, because `gh run list` exposes displayTitle but
# not the dispatch inputs. run-name renders
# "fix orchestration <version> — <triage_run_url>", so the version is
# the third token. The trailing space in the prefix matters: a bare
# contains("8.10") would also match a hypothetical "8.10.1".
prefix="fix orchestration ${VERSION} "

# Status is filtered in jq, NOT with --status: that flag takes a
# single value, so `--status in_progress --status queued` silently
# keeps only the last one and the gate sees no in-progress sibling at
# all. `!= "completed"` is also the safer test — it counts a run that
# is queued, waiting or pending approval, each of which will become
# in_progress and would otherwise race us. A cancelled run reports
# completed, so it correctly stops blocking.
#
# The listing is filtered by a separate jq invocation rather than
# `gh --jq`, so that the title prefix can be passed with --arg.
# `version` is a free-form dispatch input: interpolated into jq
# source, a value containing a quote would break every poll (holding
# the gate open for the whole budget) and a crafted fragment could
# change what the gate counts.
# shellcheck disable=SC2016
filter='[.[] | select(.status != "completed")
             | select(.startedAt < $self_started
                      or (.startedAt == $self_started
                          and .databaseId < $self))
             | select(.displayTitle | startswith($prefix))]
        | length'

# No release on a deadline: a run ahead may still be publishing, and
# its agent and verify jobs alone take up to 200 minutes. The job's
# timeout-minutes caps the wait, and hitting it fails the gate, so
# `prepare` and everything after it are skipped.
self_started=""

while true; do
  # Read once: this attempt's own start, which the queue is ordered on.
  # While it is unreadable `ahead` stays empty, which the retry branch
  # below already treats as a reason to wait rather than proceed.
  if [ -z "$self_started" ]; then
    self_started=$(gh run view "${SELF_RUN_ID}" \
                     --json startedAt --jq '.startedAt' \
                     2>/dev/null || echo "")
  fi

  runs=""
  if [ -n "$self_started" ]; then
    runs=$(gh run list \
             --workflow c8-orchestration-cluster-e2e-nightly-fix.yml \
             --limit 100 --json databaseId,displayTitle,status,startedAt \
             2>/dev/null || echo "")
  fi
  ahead=""
  if [ -n "$runs" ]; then
    ahead=$(printf '%s' "$runs" \
              | jq --arg prefix "$prefix" \
                   --arg self_started "$self_started" \
                   --argjson self "$SELF_RUN_ID" \
                   "$filter" 2>/dev/null || echo "")
  fi

  # An empty result means the API call failed, not that the queue is
  # clear. Treating that as 0 would let every agent through during a
  # GitHub wobble — exactly when they all start at once — so retry.
  if [ -z "$ahead" ]; then
    echo "::warning::could not read the run queue, retrying"
    failed_reads=$((failed_reads + 1))
    if [ "$once" = true ] && [ "$failed_reads" -ge 5 ]; then
      echo "::error::could not read the run queue; re-run this job"
      exit 1
    fi
  elif [ "$ahead" -eq 0 ]; then
    echo "queue clear for ${VERSION}"
    exit 0
  elif [ "$once" = true ]; then
    echo "::error::${ahead} older ${VERSION} agent run(s) still running; re-run this job once they finish"
    exit 1
  else
    echo "waiting: ${ahead} older ${VERSION} agent(s) still running"
  fi
  sleep 60
done
