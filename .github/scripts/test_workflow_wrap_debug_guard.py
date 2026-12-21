"""Every job that wraps secrets with vault-wrapped-secrets refuses to run with
step debug logging on, before it wraps: the wrap token is an unmasked job
output, and debug logging would print it in a public log while still
redeemable."""

import re
from pathlib import Path

import yaml

WORKFLOWS = Path(__file__).resolve().parents[1] / "workflows"
WRAP = "vault-wrapped-secrets/wrap@"
GUARD_IF = re.compile(r"^\s*(\$\{\{\s*)?runner\.debug == '1'(\s*\}\})?\s*$")
# A step condition with one of these runs after an earlier step failed.
RUNS_AFTER_FAILURE = re.compile(r"\b(always|failure|cancelled)\(\)")


def is_wrap(step):
    return isinstance(step, dict) and WRAP in str(step.get("uses") or "")


def is_guard(step):
    """A step gated on runner.debug that exits 1 and stops the job."""
    return (isinstance(step, dict)
            and GUARD_IF.match(str(step.get("if") or "")) is not None
            and any(line.strip() == "exit 1" for line in str(step.get("run") or "").split("\n"))
            and step.get("continue-on-error", False) is False)


def guarded_before_wrap(job):
    """The job fails before any wrap step when debug logging is on: a guard
    comes before the first wrap, and no wrap step runs after a failed step.
    A job that names the wrap action anywhere but in a parsable step fails."""
    steps = job.get("steps") if isinstance(job, dict) else None
    steps = steps if isinstance(steps, list) else []
    wraps = [i for i, s in enumerate(steps) if is_wrap(s)]
    if not wraps:
        return WRAP not in yaml.safe_dump(job)
    if any(RUNS_AFTER_FAILURE.search(str(steps[i].get("if") or "")) for i in wraps):
        return False
    return any(is_guard(s) for s in steps[:wraps[0]])


def jobs(text):
    """(job name, job) of every job in a workflow's text."""
    workflow = yaml.safe_load(text) or {}
    found = workflow.get("jobs") if isinstance(workflow, dict) else None
    return list(found.items()) if isinstance(found, dict) else []


def wrap_jobs():
    for path in sorted([*WORKFLOWS.glob("*.yml"), *WORKFLOWS.glob("*.yaml")]):
        text = path.read_text(encoding="utf-8")
        if WRAP not in text:
            continue
        for name, job in jobs(text):
            if WRAP in yaml.safe_dump(job):
                yield path.name, name, job


GUARD = """
      - name: Refuse
        if: runner.debug == '1'
        run: |
          exit 1
"""
WRAP_STEP = f"""
      - name: Wrap
        id: wrap
        uses: x/{WRAP}abc
"""


def job(*steps, extra=""):
    return jobs("jobs:\n  a:\n    runs-on: x\n    steps:" + "".join(steps) + extra)[0][1]


def test_there_are_wrap_jobs_to_check():
    assert len(list(wrap_jobs())) >= 5


def test_every_wrap_job_refuses_debug_logging_before_it_wraps():
    unguarded = [f"{wf}: {name}" for wf, name, j in wrap_jobs() if not guarded_before_wrap(j)]
    assert unguarded == []


def test_a_guard_before_the_wrap_counts():
    assert guarded_before_wrap(job(GUARD, WRAP_STEP))


def test_a_guard_after_the_wrap_does_not_count():
    assert not guarded_before_wrap(job(WRAP_STEP, GUARD))


def test_a_guard_that_may_fail_without_stopping_the_job_does_not_count():
    for value in ("true", "${{ true }}"):
        assert not guarded_before_wrap(job(GUARD + f"        continue-on-error: {value}\n", WRAP_STEP))


def test_a_wrap_that_runs_after_a_failed_step_does_not_count():
    for condition in ("always()", "${{ !cancelled() }}", "failure() || success()"):
        assert not guarded_before_wrap(job(GUARD, WRAP_STEP + f"        if: {condition}\n"))


def test_a_folded_wrap_condition_is_read_whole():
    folded = WRAP_STEP + "        if: >-\n          ${{ !cancelled() }}\n"
    assert not guarded_before_wrap(job(GUARD, folded))


def test_every_wrap_step_is_checked():
    later = WRAP_STEP.replace("id: wrap", "id: wrap2") + "        if: always()\n"
    assert not guarded_before_wrap(job(GUARD, WRAP_STEP, later))
    assert guarded_before_wrap(job(GUARD, WRAP_STEP, WRAP_STEP.replace("id: wrap", "id: wrap2")))


def test_indentless_step_lists_are_read():
    # The step items sit at the same indent as "steps:", which YAML allows.
    def indentless(block):
        return "\n".join(line[2:] for line in block.split("\n"))
    assert guarded_before_wrap(job(indentless(GUARD), indentless(WRAP_STEP)))
    assert not guarded_before_wrap(job(indentless(WRAP_STEP)))


def test_a_job_that_names_the_wrap_outside_a_step_does_not_count():
    assert not guarded_before_wrap({"runs-on": "x", "steps": "uses: x/" + WRAP + "abc"})


def test_jobs_are_found_past_comments_and_trailing_comments():
    text = ("on: push\n# a comment at column zero\njobs:\n# another\n"
            "  first: # trailing comment\n    runs-on: x\n    steps:" + WRAP_STEP
            + "  second:\n    runs-on: x\n    steps:" + GUARD + WRAP_STEP)
    found = dict(jobs(text))
    assert set(found) == {"first", "second"}
    assert not guarded_before_wrap(found["first"])
    assert guarded_before_wrap(found["second"])
