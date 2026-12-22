#!/usr/bin/env python3
"""Check that a commit only replaces explicit local types with `var`.

Newlines/wrapping are collapsed to single spaces before comparing, so re-wrapped
lines caused by Google Java Format are ignored. Unused-import removals are also
ignored (and counted).

Usage: python3 .github/scripts/gradle/check_var_only_diff.py [commit]
"""

import re
import subprocess
import sys

DEFAULT_COMMIT = "HEAD"

# `[final] Type name =` -> `[final] var name =`
DECL = re.compile(
    r"(final\s+)?([A-Za-z_$][A-Za-z0-9_$.]*(?:<[^;=]*>)?(?:\[\])*)"
    r"\s+([A-Za-z_$][A-Za-z0-9_$]*)\s*="
)


def squash(text: str) -> str:
    # Collapse newlines/wrapping to single spaces; never glue tokens together.
    return re.sub(r"\s+", " ", text).strip()


def parse_diff(diff_text: str):
    files = {}
    path = None
    for line in diff_text.splitlines(keepends=True):
        if line.startswith("+++ "):
            raw = line[4:].rstrip("\n")
            path = raw[2:] if raw.startswith("b/") else raw
            files.setdefault(path, ([], []))
        elif line.startswith("--- ") or path is None:
            continue
        elif line.startswith("-"):
            files[path][0].append(line[1:])
        elif line.startswith("+"):
            files[path][1].append(line[1:])
    return files


def main() -> int:
    commit = sys.argv[1] if len(sys.argv) > 1 else DEFAULT_COMMIT
    diff = subprocess.run(
        ["git", "show", commit, "--format=", "--no-color", "--unified=0"],
        check=True,
        capture_output=True,
        text=True,
    ).stdout

    violations = []
    import_removals = 0

    for path, (removed, added) in parse_diff(diff).items():
        # Drop import lines: removing an import that became unused is expected.
        kept_removed = []
        for line in removed:
            if line.lstrip().startswith("import "):
                import_removals += 1
            else:
                kept_removed.append(line)
        kept_added = [l for l in added if not l.lstrip().startswith("import ")]

        old = squash("".join(kept_removed))
        new = squash("".join(kept_added))
        old_normalized = DECL.sub(
            lambda m: (m.group(1) or "") + "var " + m.group(3) + " =", old
        )

        if old_normalized != new:
            violations.append(
                f"{path}: disallowed change\n"
                f"  old: {old}\n"
                f"  new: {new}"
            )

    if violations:
        print("\n".join(violations))
        print(f"\n{len(violations)} disallowed change(s) found.", file=sys.stderr)
        return 1

    print(
        f"OK: all changes in {commit} are explicit type -> var "
        f"({import_removals} unused import(s) removed)."
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
