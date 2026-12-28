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
# Any status function in a step condition replaces the implicit success()
# check, so the step can run after an earlier step failed: !success() does.
# Actions matches function names in any case.
STATUS_FUNCTION = re.compile(r"\b(always|failure|cancelled|success)\s*\(", re.IGNORECASE)
# A guard's script: messages, then an exit no branch can skip.
GUARD_LINE = re.compile(r"""^echo "[^"$`\\]*"$""")
REQUIRED = ("each wrap job needs, before its first wrap step, a step with "
            "if: runner.debug == '1' whose run is only echo lines and a final exit 1, "
            "without continue-on-error or another shell, and no wrap step whose if "
            "uses always(), failure(), cancelled() or success()")


def is_wrap(step):
    return isinstance(step, dict) and WRAP in str(step.get("uses") or "")


def default_shell(scope):
    """The shell a defaults.run block sets, or None."""
    defaults = scope.get("defaults") if isinstance(scope, dict) else None
    run = defaults.get("run") if isinstance(defaults, dict) else None
    return run.get("shell") if isinstance(run, dict) else None


def is_guard(step, shell="bash"):
    """A step gated on runner.debug that always exits 1 and stops the job.
    shell is the one the step inherits when it names none."""
    if not isinstance(step, dict) or GUARD_IF.match(str(step.get("if") or "")) is None:
        return False
    lines = [line.strip() for line in str(step.get("run") or "").split("\n") if line.strip()]
    return (bool(lines) and lines[-1] == "exit 1"
            and all(GUARD_LINE.match(line) for line in lines[:-1])
            and step.get("shell", shell) == "bash"
            and step.get("continue-on-error", False) is False)


def guarded_before_wrap(job, workflow_shell=None):
    """The job fails before any wrap step when debug logging is on: a guard
    comes before the first wrap, and no wrap step runs after a failed step.
    A job that names the wrap action anywhere but in a parsable step fails.
    workflow_shell is the workflow's defaults.run.shell, which the job's own
    defaults override."""
    steps = job.get("steps") if isinstance(job, dict) else None
    steps = steps if isinstance(steps, list) else []
    wraps = [i for i, s in enumerate(steps) if is_wrap(s)]
    if not wraps:
        return WRAP not in yaml.safe_dump(job)
    if any(STATUS_FUNCTION.search(str(steps[i].get("if") or "")) for i in wraps):
        return False
    shell = default_shell(job) or workflow_shell or "bash"
    return any(is_guard(s, shell) for s in steps[:wraps[0]])


def jobs(text):
    """(job name, job, the workflow's default shell) of every job in a workflow's text."""
    workflow = yaml.safe_load(text) or {}
    found = workflow.get("jobs") if isinstance(workflow, dict) else None
    shell = default_shell(workflow)
    return [(name, j, shell) for name, j in found.items()] if isinstance(found, dict) else []


def wrap_jobs():
    for path in sorted([*WORKFLOWS.glob("*.yml"), *WORKFLOWS.glob("*.yaml")]):
        text = path.read_text(encoding="utf-8")
        if WRAP not in text:
            continue
        for name, job, shell in jobs(text):
            if WRAP in yaml.safe_dump(job):
                yield path.name, name, job, shell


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


def guarded_workflow(text):
    (_, j, shell), = jobs(text)
    return guarded_before_wrap(j, shell)


def test_there_are_wrap_jobs_to_check():
    assert len(list(wrap_jobs())) >= 5


def test_every_wrap_job_refuses_debug_logging_before_it_wraps():
    unguarded = [f"{wf}: {name}" for wf, name, j, shell in wrap_jobs()
                 if not guarded_before_wrap(j, shell)]
    assert unguarded == [], REQUIRED


def test_a_guard_before_the_wrap_counts():
    assert guarded_before_wrap(job(GUARD, WRAP_STEP))


def test_a_guard_after_the_wrap_does_not_count():
    assert not guarded_before_wrap(job(WRAP_STEP, GUARD))


def test_a_guard_that_may_fail_without_stopping_the_job_does_not_count():
    for value in ("true", "${{ true }}"):
        assert not guarded_before_wrap(job(GUARD + f"        continue-on-error: {value}\n", WRAP_STEP))


def test_a_wrap_that_runs_after_a_failed_step_does_not_count():
    for condition in ("always()", "${{ !cancelled() }}", "failure() || success()", "${{ !success() }}",
                      "Always()", "${{ !Success() }}", "FAILURE()"):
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
    found = {name: j for name, j, _ in jobs(text)}
    assert set(found) == {"first", "second"}
    assert not guarded_before_wrap(found["first"])
    assert guarded_before_wrap(found["second"])


def test_a_guard_whose_exit_a_branch_can_skip_does_not_count():
    for script in ("if false; then\n            exit 1\n          fi", "true || exit 1",
                   "echo x; exit 0\n          exit 1", 'echo "$(id)"\n          exit 1'):
        guard = GUARD.replace("exit 1", script)
        assert not guarded_before_wrap(job(guard, WRAP_STEP)), script


def test_a_guard_in_another_shell_does_not_count():
    assert not guarded_before_wrap(job(GUARD + "        shell: python\n", WRAP_STEP))


def test_a_guard_that_inherits_another_shell_does_not_count():
    masking = 'bash -c "bash {0} || true"'
    steps = "    steps:" + GUARD + WRAP_STEP
    workflow_default = f"defaults:\n  run:\n    shell: {masking}\njobs:\n  a:\n    runs-on: x\n" + steps
    job_default = f"jobs:\n  a:\n    runs-on: x\n    defaults:\n      run:\n        shell: {masking}\n" + steps
    assert not guarded_workflow(workflow_default)
    assert not guarded_workflow(job_default)
    # The job's own default wins over the workflow's, and the step's over both.
    assert guarded_workflow(job_default.replace("jobs:", "defaults:\n  run:\n    shell: bash\njobs:")
                            .replace(f"shell: {masking}", "shell: bash"))
    assert guarded_workflow(workflow_default.replace("    runs-on: x\n",
                            "    runs-on: x\n    defaults:\n      run:\n        shell: bash\n"))
    assert guarded_workflow(workflow_default.replace("exit 1\n", "exit 1\n        shell: bash\n", 1))


def test_the_workflow_guards_have_the_accepted_form():
    guards = [s for _, _, j, shell in wrap_jobs() for s in j["steps"]
              if is_guard(s, default_shell(j) or shell or "bash")]
    assert len(guards) >= 5
