#!/usr/bin/env bash
# Runs the suite's eslint (or prettier) on files an OC agent wrote, from the
# suite root, without letting those files make the tool load code. Used by
# agent-lint and by the jobs that lint an agent's patch before pushing it.
#
# Usage: oc-agent-eslint.sh [--fix] <file>...
#        oc-agent-eslint.sh --prettier <file>...
#
# Each file is read once, refusing a symlink or anything but a regular file,
# and that copy is both checked and handed to the tool on stdin, so an agent
# edit made while the tool runs (Claude can run tool calls in parallel) is
# never what the tool reads. A fixed or formatted result is written back
# without following a symlink.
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

mode=check
case "${1:-}" in
  --fix) mode=fix; shift ;;
  --prettier) mode=prettier; shift ;;
esac
[ "$#" -gt 0 ] || { echo "usage: oc-agent-eslint.sh [--fix|--prettier] <file>..." >&2; exit 2; }

exec python3 -I -c '
import json, os, re, stat, subprocess, sys

mode, files = sys.argv[1], sys.argv[2:]
# Any non-alphanumeric bytes may sit between /* and eslint: ESLint trims
# Unicode whitespace (U+FEFF, U+00A0, ...) there, which a \s match misses.
INLINE = re.compile(rb"/\*[^A-Za-z0-9]*eslint(?![-\w])", re.S)
ESLINT = ["npx", "--no-install", "eslint", "--config", "eslint.config.js",
          "--rule", "prettier/prettier: off"]


def read(path):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    try:
        if not stat.S_ISREG(os.fstat(fd).st_mode):
            sys.exit(f"oc-agent-eslint: refused {path}: not a regular file")
        with os.fdopen(fd, "rb", closefd=False) as f:
            return f.read()
    finally:
        os.close(fd)


def write(path, data):
    fd = os.open(path, os.O_WRONLY | os.O_NOFOLLOW)
    try:
        if not stat.S_ISREG(os.fstat(fd).st_mode):
            sys.exit(f"oc-agent-eslint: refused to write {path}: not a regular file")
        os.ftruncate(fd, 0)
        os.write(fd, data)
    finally:
        os.close(fd)


failed = False
for path in files:
    try:
        data = read(path)
    except OSError as e:
        sys.exit(f"oc-agent-eslint: refused {path}: {e.strerror}")
    if mode == "prettier":
        out = subprocess.run(
            ["npx", "--no-install", "prettier", "--config", ".prettierrc",
             "--no-editorconfig", "--stdin-filepath", path],
            input=data, stdout=subprocess.PIPE)
        if out.returncode != 0:
            failed = True
        elif out.stdout != data:
            write(path, out.stdout)
        continue
    if INLINE.search(data):
        sys.exit(f"oc-agent-eslint: refused {path}: it configures eslint rules inline (/* eslint ... */)")
    if mode == "check":
        rc = subprocess.run(ESLINT + ["--stdin", "--stdin-filename", path], input=data).returncode
        failed |= rc != 0
        continue
    out = subprocess.run(
        ESLINT + ["--fix-dry-run", "--format", "json", "--stdin", "--stdin-filename", path],
        input=data, stdout=subprocess.PIPE)
    try:
        result = json.loads(out.stdout)[0]
    except (ValueError, IndexError):
        sys.stdout.buffer.write(out.stdout)
        failed = True
        continue
    if "output" in result:
        write(path, result["output"].encode())
    for m in result.get("messages", []):
        level = "error" if m.get("severity") == 2 or m.get("fatal") else "warning"
        line, col, text, rule = (m.get(k) for k in ("line", "column", "message", "ruleId"))
        print(f"{path}:{line}:{col}: {level} {text} ({rule})")
    failed |= result.get("errorCount", 0) > 0 or out.returncode == 2
sys.exit(1 if failed else 0)
' "$mode" "$@"
