#!/usr/bin/env python3
"""Defangs agent-written text before it goes into a commit message, a PR body
or a review reply, so publishing or merging it cannot notify anyone or act on
an issue. A zero-width space goes after an @ that starts a mention, after a #
or GH- before a digit (no issue reference), and inside a closing keyword
followed by a link, also one in angle brackets or a quote line (Fixes <url>,
Fixes then "> url" on the next line). The text is handled as one string, so a keyword at the end
of one line and its link at the start of the next is caught too.

Used by nightly-fix-publish.sh, unskip-publish.sh and the flakiness agent, the
flakiness fix and the review round workflows.

Usage: agent-text-defang.py [--wrap COLUMNS] [--max-bytes N] < text
       agent-text-defang.py --json < document
  --wrap       wraps each line at spaces only, never inside a word
  --max-bytes  cuts the result to at most N bytes of whole UTF-8 characters
  --json       defangs every string value of a JSON document, for jq to use
"""

import argparse
import json
import re
import sys
import textwrap

ZWSP = "\u200b"
RULES = (
    (re.compile(r"@(?=[A-Za-z0-9_-])"), "@" + ZWSP),
    (re.compile(r"#(?=[0-9])"), "#" + ZWSP),
    (re.compile(r"\b(gh-)(?=[0-9])", re.IGNORECASE), r"\1" + ZWSP),
    (re.compile(r"\b(close|fix|resolve)([sd]?|e[sd])(:?[\s<>(\[*_`]*[\s<>(\[]https?:)", re.IGNORECASE), r"\1" + ZWSP + r"\2\3"),
)


def defang(text):
    text = text.replace("\0", "")
    for pattern, replacement in RULES:
        text = pattern.sub(replacement, text)
    return text


def wrap(text, width):
    lines = []
    for line in text.split("\n"):
        if line.strip():
            lines.extend(textwrap.wrap(line, width=width, break_long_words=False,
                                       break_on_hyphens=False, replace_whitespace=False,
                                       drop_whitespace=True))
        else:
            lines.append("")
    return "\n".join(lines)


def defang_json(value):
    if isinstance(value, str):
        return defang(value)
    if isinstance(value, list):
        return [defang_json(v) for v in value]
    if isinstance(value, dict):
        return {k: defang_json(v) for k, v in value.items()}
    return value


def cut(text, max_bytes):
    return text.encode("utf-8")[:max_bytes].decode("utf-8", errors="ignore")


def main(argv):
    parser = argparse.ArgumentParser(add_help=False)
    parser.add_argument("--wrap", type=int)
    parser.add_argument("--max-bytes", type=int)
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args(argv)
    if args.json:
        json.dump(defang_json(json.load(sys.stdin)), sys.stdout, ensure_ascii=False)
        return 0
    text = defang(sys.stdin.buffer.read().decode("utf-8", errors="replace"))
    if args.wrap:
        text = wrap(text, args.wrap)
    if args.max_bytes is not None:
        text = cut(text, args.max_bytes)
    sys.stdout.write(text)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
