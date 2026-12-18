#!/usr/bin/python3 -I
"""Claude Code PreToolUse hook for the OC agents (see oc-agent-sandbox-setup.sh).

Installed root-owned as /usr/libexec/oc-agent/oc-agent-tool-hook and named by
/etc/oc-agent/claude-settings.json, which every OC agent job passes to Claude
with --settings.

Bash: the command runs in the runner user's shell, so a redirection, a glob, a
substitution or a second command acts as the runner before any wrapper runs.
A command passes only as one of the wrappers followed by plain words: unquoted
characters from a safe set, single-quoted text (the shell reads nothing in it),
or double-quoted text without $, `, \\ or !. The allowlist each job passes to
Claude then picks which of these commands it may run.

Edit, Write: nothing under a .claude or .git directory and no CLAUDE.md, which
would change what Claude or git loads and runs as the runner user.

Exit 2 blocks the call and feeds stderr back to the model. Any other failure
lets the call through, so every error here exits 2 as well.
"""

import json
import os
import re
import sys

WRAPPERS = {"agent-ro", "agent-git", "agent-lint"}
EXACT = {
    "unskip-run-tests",
    "date",
    "date -u",
    "date +%s",
    "date -u +%s",
    "date -u +%H:%M",
}
UNQUOTED = re.compile(r"[A-Za-z0-9_./:=,+%@-]+")
SINGLE = re.compile(r"'[ -&(-~]*'")
DOUBLE = re.compile(r'"[ #%-\[\]-_a-~]*"')
PRINTABLE = re.compile(r"[ -~]*")
EDIT_TOOLS = {"Edit", "Write", "MultiEdit", "NotebookEdit"}
CLAUDE_FILES = {"claude.md", "claude.local.md"}


def words(command):
    """Splits a command into its words, or returns None if the shell would
    read anything in it other than literal text."""
    if not PRINTABLE.fullmatch(command):
        return None
    result, i = [], 0
    while i < len(command):
        if command[i] == " ":
            i += 1
            continue
        word = ""
        while i < len(command) and command[i] != " ":
            for pattern in (UNQUOTED, SINGLE, DOUBLE):
                m = pattern.match(command, i)
                if m:
                    text = m.group(0)
                    word += text if pattern is UNQUOTED else text[1:-1]
                    i = m.end()
                    break
            else:
                return None
        result.append(word)
    return result


def check_bash(command):
    if command.strip() in EXACT and PRINTABLE.fullmatch(command):
        return None
    parsed = words(command)
    if parsed is None:
        return (
            "refused: the command may hold only plain words, single-quoted text, or "
            'double-quoted text without $ ` \\ ! -- no redirection, pipe, ";", "&", '
            "glob, substitution, newline or second command"
        )
    if not parsed or parsed[0] not in WRAPPERS or not re.match(r"[a-z-]+( |$)", command.strip()):
        return (
            "refused: run one of agent-ro, agent-git, agent-lint, unskip-run-tests "
            "or date, as the manual describes"
        )
    return None


def check_path(path, cwd):
    if not isinstance(path, str) or not path:
        return "refused: no file path"
    full = os.path.join(cwd or "/", path)
    for candidate in {os.path.normpath(full), os.path.realpath(full)}:
        parts = [p.lower() for p in candidate.split(os.sep)]
        if ".claude" in parts or ".git" in parts or parts[-1] in CLAUDE_FILES:
            return (
                "refused: files under .claude/ or .git/ and CLAUDE.md change what "
                "Claude or git loads, and are not edited"
            )
    return None


def main():
    event = json.load(sys.stdin)
    tool = event.get("tool_name")
    tool_input = event.get("tool_input") or {}
    if tool == "Bash":
        command = tool_input.get("command")
        reason = check_bash(command) if isinstance(command, str) else "refused: no command"
    elif tool in EDIT_TOOLS:
        path = tool_input.get("file_path", tool_input.get("notebook_path"))
        reason = check_path(path, event.get("cwd"))
    else:
        reason = None
    if reason:
        print(reason, file=sys.stderr)
        sys.exit(2)


if __name__ == "__main__":
    try:
        main()
    except SystemExit:
        raise
    except BaseException as e:  # noqa: BLE001 -- fail closed on anything
        print(f"refused: the tool hook failed ({type(e).__name__})", file=sys.stderr)
        sys.exit(2)
