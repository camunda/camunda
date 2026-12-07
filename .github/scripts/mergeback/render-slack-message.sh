#!/usr/bin/env bash
# Render ONE triage JSON document (from triage-mergeback.sh) into a Slack Block Kit message body.
#
# Pure presentation, read-only: reads the triage JSON from stdin or a file, prints the Slack POST
# body to stdout. Unit-tested in mergeback.bats and reused for dry-run rendering into the run
# summary.
#
#   render-slack-message.sh [triage_json_file]   # reads stdin if no file given
#   RUN_URL   (optional) link to the workflow run; used in the footer + truncation notice.
#   REPO_URL  (optional) repository URL (e.g. https://github.com/camunda/camunda); links commit SHAs.
#
# Safety: every piece of untrusted Git metadata (path, owner, commit subject/author) goes through
# `slack_safe`, which neutralises the `< > &` that open Slack's link/mention syntax (<!here>, <@U…>).
# Backticks are cosmetic, not a safety mechanism.
#
# Limits: Slack rejects >50 blocks or a section >3000 chars — which would drop the alert for exactly
# the biggest conflicts. So we cap entries per bucket (max_items) and paths per commit
# (max_paths_per_commit), clip each section, and apply a global block budget (max_blocks) across all
# buckets. When anything
# is cut, a truncation notice points to the run log, which holds the full untruncated triage.
set -euo pipefail

triage_json_file="${1:-}"
run_url="${RUN_URL:-}"
repo_url="${REPO_URL:-}"
footer="Triggered by GitHub Actions${run_url:+ • <${run_url}|view workflow run>}"

doc="$(if [ -n "$triage_json_file" ]; then cat "$triage_json_file"; else cat; fi)"

# Blocks that are always present regardless of conflict volume: header + intro section + disclosure
# note + truncation notice + footer. Reserved out of the 50-block budget so the actionable sections
# can never push the message over Slack's limit.
reserved_blocks=5

jq -c --arg footer "$footer" --arg run_url "$run_url" --arg repo_url "$repo_url" \
  --argjson max_items 20 --argjson max_paths_per_commit 10 --argjson max_blocks 50 \
  --argjson reserved_blocks "$reserved_blocks" '
  def slack_safe: gsub("&";"&amp;") | gsub("<";"&lt;") | gsub(">";"&gt;");
  def clip(n): if (. | length) > n then (.[:n] + "…") else . end;
  def commit_ref($sha):
    if $repo_url == "" then "`" + ($sha[:11] | slack_safe) + "`"
    else "<" + $repo_url + "/commit/" + ($sha | slack_safe) + "|" + ($sha[:11] | slack_safe) + ">" end;

  def backport_note($target):
    if (.backport_of // "") == "" then ""
    else "  — backport of " + commit_ref(.backport_of) + ", "
      + ( if .backport_status == "on_target" then "original already on `" + $target + "`"
          elif .backport_status == "reverted_on_target" then ":warning: original reverted on `" + $target + "`"
          else "original not on `" + $target + "`" end )
    end;

  def path_line:
    "- `" + (.path | slack_safe) + "`"
    + (if (.owner // "") != "" then "  — owner `" + (.owner | slack_safe) + "`" else "" end);

  # One entry per commit, listing every conflicting path it touches: one fix usually spans several
  # files, and the commit is what a human investigates. Paths with no attributed commit (needs_review,
  # the pathless-conflict entry) stay one entry per path.
  def entries:
    ( [ .[] | . as $p | (.commits // [])[] | {commit: ., path: $p.path, owner: $p.owner} ]
      | group_by(.commit.sha)
      | map({commit: .[0].commit, paths: map({path, owner})})
      | sort_by(-(.paths | length)) )
    + [ .[] | select((.commits // []) | length == 0) | {commit: null, paths: [{path, owner}]} ];

  # Full (pre-clip) mrkdwn body for one entry. Its own function so the SAME text drives both
  # rendering and the truncation check below.
  def entry_body($target):
    if .commit == null then (.paths[0] | path_line)
    else
      .commit as $c
      | "- *Ref:* " + commit_ref($c.sha) + " *Author:* `" + ($c.author | slack_safe)
        + "` *Message:* " + ($c.subject | slack_safe)
        + (if ($c.missing_on // "") != "" then "  _(missing on " + ($c.missing_on | slack_safe) + ")_" else "" end)
        + ($c | backport_note($target))
        + "\n" + (.paths[:$max_paths_per_commit] | map("   " + path_line) | join("\n"))
        + (if (.paths | length) > $max_paths_per_commit
           then "\n   - …(" + ((.paths | length) - $max_paths_per_commit | tostring) + " more path(s))"
           else "" end)
    end;

  def actionable_list(emoji; title; arr; $target):
    (arr | entries) as $entries
    | if ($entries | length) > 0 then
      [ { type: "section",
          text: { type: "mrkdwn",
                  text: (emoji + " *" + title + "*  (" + (arr | length | tostring) + " path(s)"
                         + ([$entries[] | select(.commit != null)] | length
                            | if . > 0 then ", " + tostring + " commit(s)" else "" end)
                         + ")"
                         + (if ($entries | length) > $max_items
                            then "  — showing first " + ($max_items | tostring) else "" end)) } } ]
      + ( $entries[:$max_items] | map(
          entry_body($target)
          | clip(2900)
          | { type: "section", text: { type: "mrkdwn", text: . } } ) )
    else [] end;

  # Fire the truncation notice whenever anything is cut — too many entries, too many paths under one
  # commit, or a body clipped by clip(2900). Checked on the same entry_body text that renders.
  (.target_ref // "" | slack_safe) as $target
  | [ .source_missing, .version_build_gap, (.needs_review // []) | entries ] as $all
  | ( any($all[]; length > $max_items)
    or any($all[][]; (.paths | length) > $max_paths_per_commit)
    or any($all[][]; entry_body($target) | length > 2900)
  ) as $content_truncated

  # One global block budget: the per-bucket cap cannot see the cross-bucket total, so concatenate all
  # actionable sections and clip to what the fixed chrome ($reserved_blocks) leaves, keeping the
  # whole message within max_blocks.
  | ( actionable_list(":blob_detective:"; "Source changes maybe missing on target or release"; .source_missing; $target)
      + actionable_list(":package:"; "Dependency/build changes maybe missing on target"; .version_build_gap; $target)
      + actionable_list(":mag:"; "Conflicts needing manual review — cause not identified; resolve at merge-back"; (.needs_review // []); $target) ) as $actionable
  | (((.version_build // []) | length) + ((.source_drift // []) | length)) as $unlisted
  # The list is never the full merge-back picture: quiet buckets are hidden, attribution is
  # best-effort, and the branches keep moving after this run. Say so, so the release manager
  # expects more conflicts at merge-back instead of trusting the count.
  | ( ":information_source: This list may be incomplete."
      + (if $unlisted > 0
         then " " + ($unlisted | tostring) + " more conflicting path(s) (version bumps, text drift) are not shown."
         else "" end)
      + " Late backports and the release version bump can add conflicts after this run."
      + " Conflicts without a clear action are left to the release manager to resolve at merge-back." ) as $disclosure
  | ($max_blocks - $reserved_blocks) as $actionable_budget
  | ($actionable | length > $actionable_budget) as $block_overflow
  # $truncated also fires on a global block clip, so the notice ships whenever ANYTHING is cut.
  | ($content_truncated or $block_overflow) as $truncated
  | { text: (.verdict | slack_safe),
      blocks: (
        [ { type: "header",
            text: { type: "plain_text", text: ":human-robot-heart: Merge-back needs a human", emoji: true } },
          { type: "section",
            text: { type: "mrkdwn", text: ("*`" + (.release_ref | slack_safe) + "`* → *`" + (.target_ref | slack_safe) + "`*\n:cta: " + (.verdict | slack_safe)
              + "\nReview both branches: act now on a missing required change; otherwise record the later merge resolution or escalate to the owner.") } } ]
        + $actionable[:$actionable_budget]
        + [ { type: "context", elements: [ { type: "mrkdwn", text: $disclosure } ] } ]
        + (if $truncated
           then [ { type: "context", elements: [ { type: "mrkdwn",
                  text: (":warning: Too many changes to fit one Slack message — this is a partial list. The complete, untruncated detail is in the "
                         + (if $run_url != "" then "<" + $run_url + "|GitHub Actions run>" else "GitHub Actions run" end)
                         + " log.") } ] } ]
           else [] end)
        + [ { type: "context", elements: [ { type: "mrkdwn", text: $footer } ] } ]
      ) }' <<< "$doc"
