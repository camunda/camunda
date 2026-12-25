#!/usr/bin/env bash
# Runs the suite's type check, formatter or linter for an OC fix agent with
# fixed flags (see oc-agent-sandbox-setup.sh). It runs as the caller, Claude
# Code's user, because prettier and eslint rewrite the files, so the agent
# picks only the files: it cannot pass -c, --plugin or any other flag that
# loads code it wrote, and eslint goes through oc-agent-eslint for the lookups
# flags cannot close.
# None of the three tools runs the code it checks. The model key is not passed on.
# Installed as /usr/libexec/oc-agent/agent-lint.
#
# Usage: agent-lint tsc
#        agent-lint prettier <file>...
#        agent-lint eslint <file>...
#   <file> is suite-relative, e.g. tests/operate/dashboard.spec.ts
set -uo pipefail

usage() {
  echo "usage: agent-lint tsc | agent-lint prettier <file>... | agent-lint eslint <file>..." >&2
  exit 2
}

tool="${1:-}"
shift || true
source_path='^((tests|pages|utils|resources|v2-stateless-tests)/[A-Za-z0-9_./@-]+|fixtures\.ts|test-setup\.ts)$'
for f in "$@"; do
  if [[ "$f" == *..* ]] || ! [[ "$f" =~ $source_path ]] || ! [[ "$f" =~ \.(ts|json)$ ]]; then
    echo "agent-lint: refused '${f}': pass suite-relative .ts or .json paths" >&2
    exit 2
  fi
done

suite=$(cat /etc/oc-agent/suite)
cd "$suite" || exit 1
run() {
  env -i HOME="$HOME" PATH="$(cat /etc/oc-agent/path)" LANG=C.UTF-8 CI=true "$@"
}
case "$tool" in
  tsc)
    [ "$#" -eq 0 ] || usage
    run npx --no-install tsc --noEmit -p tsconfig.json
    ;;
  prettier)
    [ "$#" -gt 0 ] || usage
    run /usr/libexec/oc-agent/oc-agent-eslint --prettier "$@"
    ;;
  eslint)
    [ "$#" -gt 0 ] || usage
    run /usr/libexec/oc-agent/oc-agent-eslint --fix "$@"
    ;;
  *)
    usage
    ;;
esac
