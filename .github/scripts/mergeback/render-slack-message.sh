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
# Layout: one line per commit, in sections ordered by what the reader must do — a change only on
# the release first (it can be lost at merge-back), then backports whose original is already on
# target, then target-only changes, build changes, and conflicts with no attributed commit. Full
# paths stay in the run log; a commit line shows its file count and owners.
#
# Safety: every piece of untrusted Git metadata (path, owner, commit subject/author) goes through
# `slack_safe`, which neutralises the `< > &` that open Slack's link/mention syntax (<!here>, <@U…>).
# Backticks are cosmetic, not a safety mechanism.
#
# Limits: Slack rejects >50 blocks or a section >3000 chars — which would drop the alert for exactly
# the biggest conflicts. So each section lists at most max_items lines, lines are packed into blocks
# of at most 2900 chars, and a global block budget (max_blocks) applies across sections. When
# anything is cut, a truncation notice points to the run log, which holds the full triage.
set -euo pipefail

triage_json_file="${1:-}"
run_url="${RUN_URL:-}"
repo_url="${REPO_URL:-}"
footer="Triggered by GitHub Actions${run_url:+ • <${run_url}|view workflow run>}"

doc="$(if [ -n "$triage_json_file" ]; then cat "$triage_json_file"; else cat; fi)"

# Blocks that are always present regardless of conflict volume: header + intro section + disclosure
# note + truncation notice + footer. Reserved out of the 50-block budget so the sections can never
# push the message over Slack's limit.
reserved_blocks=5

jq -c --arg footer "$footer" --arg run_url "$run_url" --arg repo_url "$repo_url" \
  --argjson max_items 15 --argjson max_chars 2900 --argjson max_blocks 50 \
  --argjson reserved_blocks "$reserved_blocks" '
  def slack_safe: gsub("&";"&amp;") | gsub("<";"&lt;") | gsub(">";"&gt;");
  def clip(n): if (. | length) > n then (.[:n] + "…") else . end;
  def plural($n; $word): ($n | tostring) + " " + $word + (if $n == 1 then "" else "s" end);
  def commit_ref($sha):
    if $repo_url == "" then "`" + ($sha[:11] | slack_safe) + "`"
    else "<" + $repo_url + "/commit/" + ($sha | slack_safe) + "|" + ($sha[:11] | slack_safe) + ">" end;
  def basename: split("/") | last;

  # [{path, owner, commits, build}] -> one {commit, paths, owners, build_only} per commit, most files
  # first. A commit is grouped across the source and build buckets, so a change to App.java and its
  # pom.xml is one line; it counts as a build change only if every path it conflicts on is a build file.
  def by_commit:
    [ .[] | . as $p | (.commits // [])[] | {commit: ., path: $p.path, owner: ($p.owner // ""), build: ($p.build // false)} ]
    | group_by(.commit.sha)
    | map({ commit: .[0].commit,
            paths: map(.path),
            owners: ([.[].owner | split(" ")[] | select(. != "")] | unique),
            build_only: all(.[]; .build) })
    | sort_by(-(.paths | length));

  def owners_text: if length > 0 then " (" + (map(slack_safe) | join(", ")) + ")" else "" end;

  # "• sha subject · author · N files (owners)" plus where a backport original stands, unless the
  # section heading already says it.
  def commit_line($target; $say_on_target):
    .commit as $c
    | "• " + commit_ref($c.sha) + " " + ($c.subject | clip(100) | slack_safe)
      + " · " + ($c.author | slack_safe)
      + " · " + (if (.paths | length) == 1 then (.paths[0] | basename | slack_safe) else plural(.paths | length; "file") end)
      + (.owners | owners_text)
      + ( if ($c.backport_of // "") == "" then ""
          else " ← " + commit_ref($c.backport_of)
            + ( if $c.backport_status == "reverted_on_target" then " :warning: reverted on `" + $target + "`"
                elif $c.backport_status == "not_on_target" then " (not on `" + $target + "`)"
                elif $say_on_target then " (already on `" + $target + "`)"
                else "" end )
          end );

  # Pack a heading and its lines into section blocks of at most $max_chars each.
  def section_blocks($heading; $lines):
    ( [$heading] + $lines )
    | reduce .[] as $l ([]; if length == 0 or ((.[-1] + "\n" + $l) | length) > $max_chars
                            then . + [$l | clip($max_chars)] else .[:-1] + [.[-1] + "\n" + $l] end)
    | map({ type: "section", text: { type: "mrkdwn", text: . } });

  def capped($lines):
    if ($lines | length) > $max_items
    then $lines[:$max_items] + ["…and " + (($lines | length) - $max_items | tostring) + " more in the run log"]
    else $lines end;

  (.target_ref // "" | slack_safe) as $target
  | ([ (.source_missing[] | .build = false), (.version_build_gap[] | .build = true) ] | by_commit) as $commits
  | [ $commits[] | select(.build_only | not) ] as $src
  | [ $src[] | select(.commit.missing_on != "release" and .commit.backport_status != "on_target") ] as $gap
  | [ $src[] | select(.commit.missing_on != "release" and .commit.backport_status == "on_target") ] as $backport
  | [ $src[] | select(.commit.missing_on == "release") ] as $ahead
  | [ $commits[] | select(.build_only) ] as $build
  | [ (.source_missing[], .version_build_gap[], (.needs_review // [])[])
      | select((.commits // []) | length == 0) ] as $unexplained
  | ( $unexplained | group_by(.owner // "")
      | map( "• " + (map(.path | basename | slack_safe) | unique | join(" · "))
             + ((.[0].owner // "") | split(" ") | map(select(. != "")) | owners_text) ) ) as $unexplained_lines

  | ([ { n: ($gap | length), label: "to check",
        heading: (":blob_detective: *On release, not on `" + $target + "`*: check nothing is lost"),
        lines: ($gap | map(commit_line($target; true))) },
      { n: ($backport | length), label: (if ($backport | length) == 1 then "backport" else "backports" end),
        heading: (":blob_detective: *Backports, original already on `" + $target + "`*: usually keep `" + $target + "`'"'"'s side"),
        lines: ($backport | map(commit_line($target; false))) },
      { n: ($ahead | length), label: ("on `" + $target + "` only"),
        heading: (":blob_detective: *On `" + $target + "`, not on release*"),
        lines: ($ahead | map(commit_line($target; true))) },
      { n: ($build | length), label: (if ($build | length) == 1 then "build change" else "build changes" end),
        heading: (":package: *Build changes on release, not on `" + $target + "`*"),
        lines: ($build | map(commit_line($target; true))) },
      { n: ($unexplained | length), label: "unexplained",
        heading: (":mag: *Unexplained*: resolve at merge-back"),
        lines: $unexplained_lines } ]
    | map(select(.n > 0))) as $sections

  | ([ $sections[] | (.lines | length > $max_items), (.lines[] | length > $max_chars) ] | any) as $content_truncated
  | [ $sections[] | section_blocks(.heading; capped(.lines))[] ] as $actionable
  | ($max_blocks - $reserved_blocks) as $actionable_budget
  | ($content_truncated or ($actionable | length > $actionable_budget)) as $truncated
  | (((.version_build // []) | length) + ((.source_drift // []) | length)) as $unlisted

  | { text: (.verdict | slack_safe),
      blocks: (
        [ { type: "header",
            text: { type: "plain_text", text: ":human-robot-heart: Merge-back needs a human", emoji: true } },
          { type: "section",
            text: { type: "mrkdwn",
                    text: ("*`" + (.release_ref | slack_safe) + "`* → *`" + $target + "`*\n:cta: "
                           + plural(.action_count; "path") + " need a human"
                           + (if ($sections | length) > 0
                              then ": " + ($sections | map((.n | tostring) + " " + .label) | join(", "))
                              else "" end)) } } ]
        + $actionable[:$actionable_budget]
        + [ { type: "context", elements: [ { type: "mrkdwn",
              text: (":information_source: "
                     + (if $unlisted > 0 then "Not shown: " + plural($unlisted; "version-bump or text-drift path") + ". " else "" end)
                     + "More conflicts can appear before merge-back.") } ] } ]
        + (if $truncated
           then [ { type: "context", elements: [ { type: "mrkdwn",
                  text: (":warning: Partial list. Full detail in the "
                         + (if $run_url != "" then "<" + $run_url + "|run log>" else "run log" end) + ".") } ] } ]
           else [] end)
        + [ { type: "context", elements: [ { type: "mrkdwn", text: $footer } ] } ]
      ) }' <<< "$doc"
