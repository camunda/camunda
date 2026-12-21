#!/bin/bash
# Scaffolds the folder of a load test namespace through `loadtestctl scaffold`; see `--help`.
#
# Sourced (`. ./newLoadTest.sh <namespace>`), it also changes into the new folder: a Python process
# cannot change its parent shell's directory, which is why this wrapper stays.

_new_load_test_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
_new_load_test_ctl="${_new_load_test_dir}/../loadtestctl/loadtestctl"

if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
  exec "$_new_load_test_ctl" scaffold --setup-dir "$_new_load_test_dir" "$@"
fi

# Sourced: return the scaffold's status, so `. ./newLoadTest.sh <ns> && make install` stops on failure.
# `&& ... ||` keeps a caller's `set -e` from exiting before the cleanup below.
_new_load_test_status=0
if _new_load_test_result="$(mktemp)"; then
  "$_new_load_test_ctl" scaffold --setup-dir "$_new_load_test_dir" --result-file "$_new_load_test_result" "$@" \
    && _new_load_test_status=0 || _new_load_test_status=$?
else
  _new_load_test_status=1
fi
if [[ $_new_load_test_status -eq 0 ]]; then
  _new_load_test_target="$(sed -n 's/^directory=//p' "$_new_load_test_result")"
  if [[ -n "$_new_load_test_target" ]]; then
    cd "$_new_load_test_target" && _new_load_test_status=0 || _new_load_test_status=$?
  fi
fi
[[ -n "$_new_load_test_result" ]] && rm -f "$_new_load_test_result"
# The status is expanded before eval runs, so it survives the unset.
eval "unset _new_load_test_dir _new_load_test_ctl _new_load_test_result _new_load_test_target _new_load_test_status; return $_new_load_test_status"
