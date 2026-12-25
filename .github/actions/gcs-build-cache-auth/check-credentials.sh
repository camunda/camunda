#!/usr/bin/env bash
# Checks that a google-github-actions/auth attempt succeeded and left a non-empty credentials file.
#
# Inputs (env):
#   ATTEMPT          attempt number, for log messages
#   AUTH_OUTCOME     the auth step's outcome (success/failure/skipped)
#   CREDS_FILE       the auth step's credentials_file_path output
#   FAIL_ON_MISSING  "true" to fail the step instead of reporting ok=false
#
# Output: ok=true|false in $GITHUB_OUTPUT
set -euo pipefail

if [[ "${AUTH_OUTCOME}" == "success" && -n "${CREDS_FILE}" && -s "${CREDS_FILE}" ]]; then
  echo "ok=true" >> "${GITHUB_OUTPUT}"
  exit 0
fi

msg="GCS auth attempt ${ATTEMPT} did not produce usable credentials (outcome: ${AUTH_OUTCOME:-none}, credentials file: '${CREDS_FILE}')"
if [[ "${FAIL_ON_MISSING:-false}" == "true" ]]; then
  echo "::error::${msg}"
  exit 1
fi
echo "::warning::${msg}, retrying"
echo "ok=false" >> "${GITHUB_OUTPUT}"
