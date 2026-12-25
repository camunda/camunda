#!/usr/bin/env python3
"""Decides which manual markers of one unskip cell the pushed change resolved.

Usage: unskip-confirm-markers.py <plan-json> <meta-json> <patch> <baseline-results>
                                 <after-results> <pushed> <after-verdict>

Prints a JSON list with one {path, line, outcome, resolved, note} per marker of
the plan. The agent's word on a marker is not evidence: a marker it reports as
unskipped is resolved only when the change was pushed, the run on it is green,
the change touches the marker's file and a test newly run on the change is the
marker's own test. That test is either
  - the nearest one declared above the marker, as moved by the patch, when the
    baseline already listed it and the patch removes the marker's own line, a
    live (not commented-out) skip or fixme call, or
  - one declared in a hunk that changes the marker's line, whose exact title
    a test declaration the hunk removed carried (a commented-out test brought
    back).
Each newly run test resolves at most one marker, and a new test resolves none.
"""

import json
import re
import sys

CLAIMS = ("unskipped-green", "unskipped-fixed")
HUNK = re.compile(r"^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@")
LIVE_SKIP = re.compile(r"^\s*(?!//|/\*|\*)\S.*\.\s*(?:skip|fixme)\s*\(")
# A test declaration, commented out or not, with its title as the first argument.
DECLARED = re.compile(r"^\s*(?://+|/\*+|\*+)?\s*test(?:\.\w+)?\s*\(\s*(['\"`])((?:\\.|(?!\1).)*)\1")


def same(a, b):
    return bool(a) and bool(b) and (a.endswith(b) or b.endswith(a))


def load(path):
    try:
        with open(path, encoding="utf-8") as handle:
            return json.load(handle)
    except (OSError, ValueError):
        return {}


def specs(results):
    """Every spec of a Playwright JSON report: file, line, title path, and
    whether any of its tests ran (was not skipped)."""
    found = []

    def walk(suite, titles):
        for spec in suite.get("specs") or []:
            tests = spec.get("tests") or []
            found.append({
                "file": spec.get("file") or "",
                "line": spec.get("line") if isinstance(spec.get("line"), int) else -1,
                "title": spec.get("title") or "",
                "key": (spec.get("file") or "", tuple(titles + [spec.get("title") or ""])),
                "ran": any(t.get("status") != "skipped" for t in tests if isinstance(t, dict)),
            })
        for child in suite.get("suites") or []:
            walk(child, titles + [child.get("title") or ""])

    for suite in (results.get("suites") or []) if isinstance(results, dict) else []:
        walk(suite, [])
    return found


def hunks(patch_text):
    """Per file of the patch, its hunks: old start and length, new start and
    length, the lines it removes, by their old line number, and where each
    old line of the hunk sits on the new side."""
    files, path, current = {}, None, None
    for line in patch_text.split("\n"):
        if line.startswith("diff --git "):
            path, current = None, None
        elif line.startswith("+++ b/") and current is None:
            path = line[6:]
            files.setdefault(path, [])
        elif path is not None:
            m = HUNK.match(line)
            if m:
                a, b, c, d = (int(g) if g is not None else 1 for g in m.groups())
                current = {"old": (a, b), "new": (c, d), "removed": [], "removed_at": {},
                           "new_at": {}}
                files[path].append(current)
                old_line, new_line = a, c
            elif current is not None and line.startswith("-"):
                current["removed"].append(line[1:])
                current["removed_at"][old_line] = line[1:]
                current["new_at"][old_line] = new_line
                old_line += 1
            elif current is not None and line.startswith("+"):
                new_line += 1
            elif current is not None and line.startswith(" "):
                current["new_at"][old_line] = new_line
                old_line += 1
                new_line += 1
    return files


def locate(marker_line, file_hunks):
    """The marker's line in the changed file, and the new ranges of the hunks
    whose old side holds it, with the lines they removed."""
    offset, touching = 0, []
    for h in file_hunks:
        (a, b), (c, d) = h["old"], h["new"]
        if a + b <= marker_line:
            offset += d - b
        elif a <= marker_line:
            touching.append(h)
            return h["new_at"].get(marker_line, c + min(marker_line - a, max(d - 1, 0))), touching
    return marker_line + offset, touching


def main():
    plan = json.loads(sys.argv[1] or "{}")
    meta = json.loads(sys.argv[2] or "{}")
    try:
        with open(sys.argv[3], encoding="utf-8") as handle:
            patch_text = handle.read()
    except OSError:
        patch_text = ""
    baseline, after = specs(load(sys.argv[4])), specs(load(sys.argv[5]))
    pushed, green = sys.argv[6] == "true", sys.argv[7] == "green"

    listed_before = {s["key"] for s in baseline}
    ran_before = {s["key"] for s in baseline if s["ran"]}
    newly = [s for s in after if s["ran"] and s["key"] not in ran_before]
    patch_files = hunks(patch_text)
    used = set()

    reported = [r for r in (meta.get("manual_markers") or []) if isinstance(r, dict)]
    out = []
    for m in (plan.get("manual_markers") or []):
        if not isinstance(m, dict):
            continue
        path = str(m.get("path") or "")
        try:
            line = int(m.get("line"))
        except (TypeError, ValueError):
            line = 0
        report = next((r for r in reported
                       if r.get("path") == m.get("path") and str(r.get("line")) == str(m.get("line"))), {})
        claimed = str(report.get("outcome") or "not-reported")
        file_hunks = next((h for p, h in patch_files.items() if same(p, path)), None)
        confirmed = False
        if claimed in CLAIMS and pushed and green and file_hunks is not None:
            moved, touching = locate(line, file_hunks)
            in_file = [s for s in after if same(s["file"], path)]
            before = [s for s in in_file if 0 <= s["line"] <= moved]
            owner = max(before, key=lambda s: s["line"]) if before else None
            candidates = []
            # Only a removed skip on the marker's own line ties it to the test above:
            # a marker past that test's body belongs to some other declaration.
            skip_removed = any(LIVE_SKIP.match(h["removed_at"].get(line, "")) for h in touching)
            if owner and owner["key"] in listed_before and skip_removed:
                candidates.append(owner)
            for h in touching:
                c, d = h["new"]
                declared = {m.group(2) for m in map(DECLARED.match, h["removed"]) if m}
                candidates += [s for s in in_file if c <= s["line"] < c + d and s["title"]
                               and s["title"] in declared]
            for s in candidates:
                if s in newly and s["key"] not in used:
                    used.add(s["key"])
                    confirmed = True
                    break
        out.append({
            "path": path,
            "line": line,
            "outcome": claimed if confirmed or claimed not in CLAIMS else "unconfirmed",
            "resolved": confirmed,
            "note": str(report.get("note") or ""),
        })
    print(json.dumps(out))


if __name__ == "__main__":
    main()
