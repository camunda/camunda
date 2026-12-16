#!/usr/bin/env bash
# Runs the suite's eslint on files an OC agent wrote, from the suite root,
# without letting those files make eslint load code. Used by agent-lint and by
# the jobs that lint an agent's patch before pushing it.
#
# Usage: oc-agent-eslint.sh [--fix] <file>...
#
# --config pins the suite-root eslint.config.js, but two lookups remain:
# - a /* eslint ... */ comment configures rules inline, and the prettier/prettier
#   rule passes its options to prettier, which loads the plugins they name. The
#   suite has no such comment, so a file with one is refused; eslint-disable
#   comments are not affected.
# - prettier/prettier resolves a .prettierrc next to each file, which may be
#   JavaScript. The rule is turned off: the callers run prettier itself with the
#   suite-root .prettierrc.
set -euo pipefail

fix=()
if [ "${1:-}" = "--fix" ]; then
  fix=(--fix)
  shift
fi
[ "$#" -gt 0 ] || { echo "usage: oc-agent-eslint.sh [--fix] <file>..." >&2; exit 2; }

for f in "$@"; do
  # Any non-alphanumeric bytes may sit between /* and eslint: ESLint trims
  # Unicode whitespace (U+FEFF, U+00A0, ...) there, which a \s match misses.
  if perl -0777 -ne 'exit(m{/\*[^A-Za-z0-9]*eslint(?![-\w])}s ? 0 : 1)' -- "$f"; then
    echo "oc-agent-eslint: refused ${f}: it configures eslint rules inline (/* eslint ... */)" >&2
    exit 1
  fi
done

exec npx --no-install eslint --config eslint.config.js --rule 'prettier/prettier: off' "${fix[@]}" -- "$@"
