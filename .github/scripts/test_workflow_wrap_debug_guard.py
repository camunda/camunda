"""Every job that wraps secrets with vault-wrapped-secrets refuses to run with
step debug logging on, before it wraps: the wrap token is an unmasked job
output, and debug logging would print it in a public log while still
redeemable."""

import re
from pathlib import Path

WORKFLOWS = Path(__file__).resolve().parents[1] / "workflows"
WRAP = "vault-wrapped-secrets/wrap@"
JOB = re.compile(r"^  ([A-Za-z0-9_-]+):\s*(#.*)?$")
STEP = re.compile(r"^(\s*)- ")
GUARD_IF = re.compile(r"^\s+if:\s*(\$\{\{\s*)?runner\.debug == '1'(\s*\}\})?\s*(#.*)?$")
# A step condition with one of these runs after an earlier step failed.
RUNS_AFTER_FAILURE = re.compile(r"\b(always|failure|cancelled)\(\)")


def jobs(text):
    """(job name, job lines) of every job in a workflow's text."""
    in_jobs, name, body = False, None, []
    for line in text.split("\n") + ["end:"]:
        if not line.strip() or line.lstrip().startswith("#"):
            if name:
                body.append(line)
            continue
        if not line.startswith(" "):
            if name:
                yield name, body
            in_jobs, name, body = line.startswith("jobs:"), None, []
        elif in_jobs and JOB.match(line):
            if name:
                yield name, body
            name, body = JOB.match(line).group(1), []
        elif name:
            body.append(line)


def steps(body):
    """The job's steps, each as its list of lines, comments dropped."""
    found, current, indent, in_steps = [], None, None, False
    for line in body:
        if line.lstrip().startswith("#"):
            continue
        if re.match(r"^    steps:\s*(#.*)?$", line):
            in_steps = True
            continue
        if not in_steps:
            continue
        if line.strip() and len(line) - len(line.lstrip()) <= 4:
            break
        m = STEP.match(line)
        if m and (indent is None or len(m.group(1)) == indent):
            indent = len(m.group(1))
            current = [line]
            found.append(current)
        elif current is not None and line.strip():
            if len(line) - len(line.lstrip()) <= (indent or 0):
                current = None
            else:
                current.append(line)
    return found


def key(step, name):
    for line in step:
        stripped = line.strip().removeprefix("- ")
        if stripped.startswith(name + ":"):
            return stripped[len(name) + 1:].strip()
    return None


def guarded_before_wrap(body):
    """The job fails before its wrap step when debug logging is on: a step
    gated on runner.debug exits 1 without continue-on-error, and the wrap
    step does not run after a failed step."""
    all_steps = steps(body)
    wrap_at = next((i for i, s in enumerate(all_steps) if any(WRAP in line for line in s)), None)
    if wrap_at is None:
        return True
    if RUNS_AFTER_FAILURE.search(key(all_steps[wrap_at], "if") or ""):
        return False
    for step in all_steps[:wrap_at]:
        if (any(GUARD_IF.match(line) for line in step)
                and any(line.strip() == "exit 1" for line in step)
                and (key(step, "continue-on-error") or "false") == "false"):
            return True
    return False


def wrap_jobs():
    for path in sorted([*WORKFLOWS.glob("*.yml"), *WORKFLOWS.glob("*.yaml")]):
        text = path.read_text(encoding="utf-8")
        for name, body in jobs(text):
            if any(WRAP in line for line in body):
                yield path.name, name, body


GUARD = ["      - name: Refuse", "        if: runner.debug == '1'", "        run: |",
         "          exit 1"]
WRAP_STEP = ["      - name: Wrap", "        id: wrap", f"        uses: x/{WRAP}abc"]


def job(*lines):
    return ["    runs-on: x", "    steps:", *lines]


def test_there_are_wrap_jobs_to_check():
    assert len(list(wrap_jobs())) >= 5


def test_every_wrap_job_refuses_debug_logging_before_it_wraps():
    unguarded = [f"{wf}: {name}" for wf, name, body in wrap_jobs() if not guarded_before_wrap(body)]
    assert unguarded == []


def test_a_guard_before_the_wrap_counts():
    assert guarded_before_wrap(job(*GUARD, *WRAP_STEP))


def test_a_guard_after_the_wrap_does_not_count():
    assert not guarded_before_wrap(job(*WRAP_STEP, *GUARD))


def test_a_guard_that_may_fail_without_stopping_the_job_does_not_count():
    assert not guarded_before_wrap(job(*GUARD, "        continue-on-error: true", *WRAP_STEP))


def test_a_wrap_that_runs_after_a_failed_step_does_not_count():
    for condition in ("always()", "${{ !cancelled() }}", "failure() || success()"):
        assert not guarded_before_wrap(job(*GUARD, *WRAP_STEP, f"        if: {condition}"))


def test_jobs_are_found_past_comments_and_trailing_comments():
    text = "\n".join(["on: push", "# a comment at column zero", "jobs:", "# another",
                      "  first: # trailing comment", *job(*WRAP_STEP),
                      "  second:", *job(*GUARD, *WRAP_STEP)])
    found = dict(jobs(text))
    assert set(found) == {"first", "second"}
    assert not guarded_before_wrap(found["first"])
    assert guarded_before_wrap(found["second"])
