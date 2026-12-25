#!/bin/bash
#
# Composes the release-notes follow-up lines (Slack mrkdwn) for the release
# workflow's two notification jobs, so both say the same thing about a missing
# changelog or missing version:<tag> labels (#57714).
#
# MODE=success: writes `needed=true|false` and `text=<lines>` to $GITHUB_OUTPUT;
#   the text replaces the manual-follow-up block of the success message.
# MODE=failure: writes `line=<lines>`, each line prefixed with a literal \n,
#   appended to the failure message; empty when there is nothing to add.
#
# For releases that do not use the generator (GENERATOR_MODE != true) only the
# legacy body-update line exists, and only in success mode, as before.
#
# Required env: MODE, RELEASE_VERSION, GITHUB_OUTPUT, GITHUB_SERVER_URL,
#               GITHUB_REPOSITORY, GITHUB_RUN_ID
# Optional env: GENERATOR_MODE    release-notes-mode output ("true" on 8.10 patches)
#               GENERATED         release-notes output ("true" once the notes were uploaded)
#               PENDING_REASON    github output: generator | download | empty
#               BODY_UPDATE_OUTCOME  github output releaseBodyUpdateOutcome
#               LABELS_FAILED     release-labels output labelsFailed ("false" only on success)
#               LABELS_NOT_APPLIED  release-labels output: count of items not labelled
#               RELEASE_RESULT, RELEASE_NOTES_RESULT, GITHUB_RESULT  needs.<job>.result
#
# Lines are added only when the release job succeeded (otherwise the release is
# redone), and only a successful github job counts as "the release exists".
set -euo pipefail

v="${RELEASE_VERSION}"
bt=$(printf '\140') # a backtick, for Slack code spans
newline='\n'        # a JSON escape, kept literal: the text is spliced into the Slack payload
changelog="${bt}CHANGELOG-${v}.md${bt}"
labels_workflow="<${GITHUB_SERVER_URL}/${GITHUB_REPOSITORY}/actions/workflows/release-notes-labels.yml|Release notes labels workflow>"
notes_artifact="${bt}release-notes-${v}${bt}"

lines=()
add_label_line=false
reason=""
if [ "${GENERATOR_MODE:-}" = "true" ] && [ "${RELEASE_RESULT:-}" = "success" ]; then
  # Only a finished github job created the release; otherwise nothing here may claim it exists.
  created=false
  [ "${GITHUB_RESULT:-}" = "success" ] && created=true
  reason="${PENDING_REASON:-}"
  if [ -z "${reason}" ]; then
    if [ "${GENERATED:-}" != "true" ] && [ -n "${RELEASE_NOTES_RESULT:-}" ] && [ "${RELEASE_NOTES_RESULT}" != "skipped" ]; then
      # release-notes ran and produced no notes.
      reason=generator
    fi
  fi
  # Labels are expected once the notes exist (release-labels runs on them alone);
  # anything but a reported success (failed, crashed, timed out) means some are missing.
  if [ "${GENERATED:-}" = "true" ] && [ "${LABELS_FAILED:-}" != "false" ]; then
    add_label_line=true
  fi

  if [ "${created}" = "true" ]; then
    published="This is non-blocking; release artifacts were published."
    # Slack payload text is a JSON string, so no double quotes here.
    rerun=" If an unrelated job failed (e.g. FOSSA or snyk), re-run only that job with *Re-run job*; *Re-run all jobs* would re-run the Release Notes and Github Release jobs and fail on the existing release."
    pending=", so the GitHub release has a pending body and no ${changelog} asset"
    when="Please"
  else
    # github failed or never ran: the release may or may not exist.
    published="The Github Release job did not complete, so the GitHub release may not exist yet."
    rerun=""
    pending=""
    when="Once the GitHub release exists,"
  fi
  case "${reason}" in
    generator)
      if [ "${GENERATED:-}" = "true" ]; then
        # Notes were uploaded but unusable; release-labels ran on them and the label line below reports it.
        lines+=(":warning: The release-notes generator produced no usable changelog (${changelog} or ${bt}release-body.md${bt} missing or empty)${pending}. ${published} ${when} add the changelog asset and the release body manually (generate them locally, see GENERATOR.md, Running it locally).${rerun}")
      else
        # The labels do not need the release: the tag exists once the release job succeeded.
        lines+=(":warning: The release-notes generator produced no changelog${pending}, and the ${bt}version:${v}${bt} labels were not applied. ${published} Please run the ${labels_workflow} for ${v} to apply the labels. ${when/Please/Then} add the changelog asset and the release body manually (generate them locally, see GENERATOR.md, Running it locally).${rerun}")
      fi
      ;;
    download)
      lines+=(":warning: The release notes were generated, but the Github Release job could not download them${pending}. ${published} ${when} attach ${bt}release-body.md${bt} as the body and ${changelog} as the asset manually, from this run's ${notes_artifact} artifact.${rerun}")
      ;;
    *)
      if [ "${MODE}" = "success" ] && [ "${BODY_UPDATE_OUTCOME:-}" = "failure" ]; then
        # CHANGELOG-<v>.md is the full asset, with internal sections; the body is release-body.md.
        lines+=(":warning: GitHub release body update failed due to size/API constraints. This is non-blocking; release artifacts were published. Please set the release body manually from ${bt}release-body.md${bt} in this run's ${notes_artifact} artifact.")
      fi
      ;;
  esac
elif [ "${GENERATOR_MODE:-}" != "true" ]; then
  if [ "${MODE}" = "success" ] && [ "${BODY_UPDATE_OUTCOME:-}" = "failure" ]; then
    lines+=(":warning: GitHub release body update failed due to size/API constraints. This is non-blocking; release artifacts were published. Please update release notes manually using ${changelog} from release assets.")
  fi
fi
# A failed release run (release job not successful) gets no release-notes line: it will be redone.

# A generator line without notes already says the labels are missing.
if [ "${add_label_line}" = "true" ] && { [ "${reason}" != "generator" ] || [ "${GENERATED:-}" = "true" ]; }; then
  count=""
  [ -n "${LABELS_NOT_APPLIED:-}" ] && count=" (${LABELS_NOT_APPLIED} items not labelled)"
  lines+=(":warning: ${bt}version:${v}${bt} labels were not (fully) applied${count}, see the Release Notes labels job in <${GITHUB_SERVER_URL}/${GITHUB_REPOSITORY}/actions/runs/${GITHUB_RUN_ID}|this run>. Run the ${labels_workflow} for ${v}; it labels only what is still missing.")
fi

if [ "${MODE}" = "failure" ]; then
  line=""
  # The +-guard keeps an empty array legal under set -u on older bash.
  for entry in ${lines[@]+"${lines[@]}"}; do line="${line}${newline}${entry}"; done
  echo "line=${line}" >> "$GITHUB_OUTPUT"
  exit 0
fi

if [ "${#lines[@]}" -eq 0 ]; then
  echo "needed=false" >> "$GITHUB_OUTPUT"
  exit 0
fi
text="${lines[0]}"
for entry in "${lines[@]:1}"; do text="${text}${newline}${entry}"; done
echo "needed=true" >> "$GITHUB_OUTPUT"
echo "text=${text}" >> "$GITHUB_OUTPUT"
