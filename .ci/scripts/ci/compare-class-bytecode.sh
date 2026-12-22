#!/bin/bash
# Compares compiled classes of two builds and reports which ones differ.
#
# Usage: compare-class-bytecode.sh <label> <reference-dir> <candidate-dir>
#
# Both directories hold the extracted target/classes and target/test-classes trees of a build
# (paths relative to the repository root). A class is
#   identical:  byte-for-byte equal
#   equivalent: equal in `javap -v -p -constants` once the constant pool table and the pool
#               indices are removed. Every instruction, operand, offset, constant, attribute and
#               bootstrap method is still compared, so only a reordered pool can hide here.
#   differing:  anything else, for example a different method owner or primitive type
# Exits 1 when a class differs, exists on one side only, or javap fails; exits 1 as well when
# there is no class to compare. Writes a summary to $GITHUB_STEP_SUMMARY.
set -euo pipefail

label="$1"
ref="$(cd "$2" && pwd)"
cand="$(cd "$3" && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "${work}"' EXIT

# Prints the normalized javap output of one class file, and fails when javap does.
normalize() {
  local out
  out="$(javap -v -p -constants "$1")" || return 1
  # Drop the path and checksum header and the constant pool table. In the remaining lines the
  # pool indices (#12) in front of the first "//" are noise, the resolved text after it is not.
  printf '%s\n' "${out}" \
    | sed -E '/^(Classfile|  Last modified|  SHA-256 checksum)/d; /^Constant pool:/,/^\{/{/^\{/!d}' \
    | perl -pe 's{^([^/]*?)(//.*)?$}{ my ($l, $c) = ($1, $2 // ""); $l =~ s/#\d+//g; $l . $c }e'
}

compare_one() {
  local rel="$1" ref="$2" cand="$3" a b
  if [ ! -f "${cand}/${rel}" ]; then echo "MISSING_IN_CANDIDATE ${rel}"; return; fi
  if cmp -s "${ref}/${rel}" "${cand}/${rel}"; then echo "IDENTICAL ${rel}"; return; fi
  if ! a="$(normalize "${ref}/${rel}")" || ! b="$(normalize "${cand}/${rel}")"; then
    echo "JAVAP_FAILED ${rel}"; return
  fi
  if [ "${a}" = "${b}" ]; then echo "EQUIVALENT ${rel}"; else echo "DIFFERING ${rel}"; fi
}
export -f normalize compare_one

(cd "${ref}" && find . -name '*.class' | sort) >"${work}/ref.list"
(cd "${cand}" && find . -name '*.class' | sort) >"${work}/cand.list"
if [ ! -s "${work}/ref.list" ] || [ ! -s "${work}/cand.list" ]; then
  echo "No classes found in ${ref} or ${cand}" >&2
  exit 1
fi
comm -13 "${work}/ref.list" "${work}/cand.list" | sed 's/^/MISSING_IN_REFERENCE /' >"${work}/results"
# shellcheck disable=SC2016 # the single-quoted script is expanded by the child bash, not here
xargs -a "${work}/ref.list" -P "$(nproc)" -I{} bash -c 'compare_one "$1" "$2" "$3"' _ {} "${ref}" "${cand}" >>"${work}/results"

count() { grep -c "^$1 " "${work}/results" || true; }
identical="$(count IDENTICAL)"
equivalent="$(count EQUIVALENT)"
differing="$(count DIFFERING)"
failed="$(count JAVAP_FAILED)"
missing="$(( $(count MISSING_IN_CANDIDATE) + $(count MISSING_IN_REFERENCE) ))"

{
  echo "### ${label}"
  echo
  echo "| identical | equivalent (pool order only) | differing | missing on one side | javap failed |"
  echo "|---|---|---|---|---|"
  echo "| ${identical} | ${equivalent} | ${differing} | ${missing} | ${failed} |"
  if [ "${differing}" -gt 0 ]; then
    echo
    echo "<details><summary>Differing classes (first 200, first 12 changed lines each)</summary>"
    echo
    echo '```'
    grep '^DIFFERING ' "${work}/results" | cut -d' ' -f2 | sed -n '1,200p' | while read -r rel; do
      echo "== ${rel}"
      diff <(normalize "${ref}/${rel}") <(normalize "${cand}/${rel}") | grep '^[<>]' | sed -n '1,12p' || true
    done
    echo '```'
    echo "</details>"
  fi
  if [ "${missing}" -gt 0 ] || [ "${failed}" -gt 0 ]; then
    echo
    echo "<details><summary>Classes missing on one side or javap failures (first 200)</summary>"
    echo
    echo '```'
    grep -E '^(MISSING_|JAVAP_FAILED)' "${work}/results" | sed -n '1,200p'
    echo '```'
    echo "</details>"
  fi
} | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"

[ "${differing}" -eq 0 ] && [ "${missing}" -eq 0 ] && [ "${failed}" -eq 0 ]
