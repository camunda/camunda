"""Every job that wraps secrets with vault-wrapped-secrets refuses to run with
step debug logging on, before it wraps: the wrap token is an unmasked job
output, and debug logging would print it in a public log while still
redeemable."""

import re
from pathlib import Path

WORKFLOWS = Path(__file__).resolve().parents[1] / "workflows"
WRAP = "vault-wrapped-secrets/wrap@"
JOB = re.compile(r"^  [A-Za-z0-9_-]+:\s*$")
GUARD_IF = re.compile(r"^\s+if:\s*\$?\{?\{?\s*runner\.debug == '1'\s*\}?\}?\s*$")


def wrap_jobs():
    """(workflow, job name, job lines) of every job whose steps use the wrap action."""
    for path in sorted(WORKFLOWS.glob("*.yml")):
        lines = path.read_text(encoding="utf-8").split("\n")
        if not any(WRAP in line for line in lines):
            continue
        in_jobs, name, body = False, None, []
        for line in lines + ["end:"]:
            if not line.startswith(" ") and line.strip():
                if name and any(WRAP in b for b in body):
                    yield path.name, name, body
                in_jobs, name, body = line.startswith("jobs:"), None, []
            elif in_jobs and JOB.match(line):
                if name and any(WRAP in b for b in body):
                    yield path.name, name, body
                name, body = line.strip().rstrip(":"), []
            elif name:
                body.append(line)


def guarded_before_wrap(body):
    wrap_at = next(i for i, line in enumerate(body) if WRAP in line)
    for i, line in enumerate(body[:wrap_at]):
        if GUARD_IF.match(line):
            step = body[i:wrap_at]
            end = next((j for j, s in enumerate(step[1:], 1) if s.lstrip().startswith("- ")), len(step))
            if any(s.strip() == "exit 1" for s in step[:end]):
                return True
    return False


def test_there_are_wrap_jobs_to_check():
    assert len(list(wrap_jobs())) >= 5


def test_every_wrap_job_refuses_debug_logging_before_it_wraps():
    unguarded = [f"{wf}: {job}" for wf, job, body in wrap_jobs() if not guarded_before_wrap(body)]
    assert unguarded == []


def test_a_guard_after_the_wrap_does_not_count():
    body = ["    steps:", "      - name: Wrap", f"        uses: x/{WRAP}abc",
            "      - name: Refuse", "        if: runner.debug == '1'", "        run: |",
            "          exit 1"]
    assert not guarded_before_wrap(body)
    guarded = body[:1] + body[3:] + body[1:3]
    assert guarded_before_wrap(guarded)
