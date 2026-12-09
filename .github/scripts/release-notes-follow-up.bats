#!/usr/bin/env bats
# shellcheck disable=SC2016 # backticks in the expected texts are literal Slack code spans

# Tests for release-notes-follow-up.sh, the Slack follow-up lines of the
# release workflow's two notification jobs. No network: each case sets the
# job results and outputs the script reads and inspects what it writes to
# $GITHUB_OUTPUT.
#
# The cases that matter are the ones where a wrong line misleads the release
# manager: a failed release must add nothing, a non-generator release must
# keep its exact pre-cutover text, and nothing may claim the release exists
# when the Github Release job did not finish.

SCRIPT="${BATS_TEST_DIRNAME}/release-notes-follow-up.sh"

setup() {
  export GITHUB_OUTPUT="${BATS_TEST_TMPDIR}/output"
  : > "${GITHUB_OUTPUT}"
  export GITHUB_SERVER_URL=https://github.com
  export GITHUB_REPOSITORY=camunda/camunda
  export GITHUB_RUN_ID=123
  # An 8.10 patch release where everything went well; each case changes what it needs.
  export MODE=success
  export RELEASE_VERSION=8.10.14
  export GENERATOR_MODE=true
  export RELEASE_RESULT=success
  export RELEASE_NOTES_RESULT=success
  export GITHUB_RESULT=success
  export GENERATED=true
  export PENDING_REASON=
  export BODY_UPDATE_OUTCOME=success
  export LABELS_FAILED=false
  export LABELS_NOT_APPLIED=0
}

# The value of one output written by the script.
output_value() {
  sed -n "s/^$1=//p" "${GITHUB_OUTPUT}"
}

@test "a failed release adds no line" {
  # given the Maven release failed, so nothing after it ran
  MODE=failure RELEASE_RESULT=failure RELEASE_NOTES_RESULT=skipped GITHUB_RESULT=skipped GENERATED='' LABELS_FAILED=''

  # when
  run "${SCRIPT}"

  # then
  [ "${status}" -eq 0 ]
  [ "$(output_value line)" = "" ]
}

@test "a non-generator release keeps its pre-cutover body-update text byte for byte" {
  # given an 8.9 release on zcl whose body update failed
  RELEASE_VERSION=8.9.32 GENERATOR_MODE=false RELEASE_NOTES_RESULT=skipped GENERATED='' BODY_UPDATE_OUTCOME=failure LABELS_FAILED=''

  # when
  run "${SCRIPT}"

  # then
  [ "$(output_value needed)" = "true" ]
  [ "$(output_value text)" = ':warning: GitHub release body update failed due to size/API constraints. This is non-blocking; release artifacts were published. Please update release notes manually using `CHANGELOG-8.9.32.md` from release assets.' ]
}

@test "a non-generator release adds nothing to the failure message" {
  # given an 8.9 release where an unrelated job failed
  MODE=failure RELEASE_VERSION=8.9.32 GENERATOR_MODE=false RELEASE_NOTES_RESULT=skipped GENERATED='' LABELS_FAILED=''

  # when
  run "${SCRIPT}"

  # then
  [ "$(output_value line)" = "" ]
}

@test "a failed generator gets the generator line and no separate label line" {
  # given release-notes ran and produced nothing, so release-labels was skipped
  RELEASE_NOTES_RESULT=failure GENERATED='' PENDING_REASON=generator BODY_UPDATE_OUTCOME=failure LABELS_FAILED='' LABELS_NOT_APPLIED=''

  # when
  run "${SCRIPT}"

  # then
  text="$(output_value text)"
  [[ "${text}" == *"The release-notes generator produced no changelog"* ]]
  [[ "${text}" == *'`version:8.10.14` labels were not applied'* ]]
  [[ "${text}" != *"labels were not (fully) applied"* ]]
}

@test "failed labels get the label line with the count" {
  # given the notes are fine but three items could not be labelled
  LABELS_FAILED=true LABELS_NOT_APPLIED=3

  # when
  run "${SCRIPT}"

  # then
  [ "$(output_value needed)" = "true" ]
  [[ "$(output_value text)" == *'`version:8.10.14` labels were not (fully) applied (3 items not labelled)'* ]]
}

@test "a crashed label job gets the label line without a count" {
  # given release-labels never reported an outcome
  LABELS_FAILED='' LABELS_NOT_APPLIED=''

  # when
  run "${SCRIPT}"

  # then
  text="$(output_value text)"
  [[ "${text}" == *'labels were not (fully) applied, see the Release Notes labels job'* ]]
  [[ "${text}" != *"items not labelled"* ]]
}

@test "a Github Release job that did not finish never gets the re-run claim" {
  # given the generator failed and the Github Release job failed too
  MODE=failure RELEASE_NOTES_RESULT=failure GITHUB_RESULT=failure GENERATED='' PENDING_REASON='' LABELS_FAILED=''

  # when
  run "${SCRIPT}"

  # then
  line="$(output_value line)"
  [[ "${line}" == *"may not exist yet"* ]]
  [[ "${line}" != *"Re-run"* ]]
  [[ "${line}" != *"release already exists"* ]]
}
