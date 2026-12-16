"""Find workflows that fail on a manual run because of what they pass to a reusable workflow.

The problem
-----------
Two workflows are involved:

- `publish.yml` is a reusable workflow. It declares typed inputs:

      on:
        workflow_call:
          inputs:
            retries: {type: number}
            dry-run: {type: boolean}

- `release.yml` is the workflow that people start. It has both a
  `workflow_dispatch` and a `workflow_call` trigger, and passes its own inputs
  to `publish.yml`:

      on:
        workflow_dispatch:
          inputs:
            retries: {type: number}
        workflow_call:
          inputs:
            retries: {type: number}
            dry-run: {type: boolean}

      jobs:
        publish:
          uses: ./.github/workflows/publish.yml
          with:
            retries: ${{ inputs.retries }}
            dry-run: ${{ inputs.dry-run }}

When another workflow calls `release.yml`, its inputs keep their types and
the run works.

When someone starts `release.yml` manually (workflow_dispatch), the run of
`release.yml` fails before any of its jobs starts. GitHub checks the `with:`
values of the `publish` job against the input types of `publish.yml`, and
reports "Unexpected value" errors. `publish.yml` does not run. The two values
are wrong for these reasons:

1. `inputs.retries` is a string. In the `inputs` context of a workflow_dispatch
   run, only boolean inputs are booleans; all other types, including number,
   are strings. The number input `retries` of `publish.yml` rejects a string.
2. `inputs.dry-run` is empty. It is declared for workflow_call only, so a
   workflow_dispatch run does not set it. The boolean input `dry-run` of
   `publish.yml` rejects an empty string.

The script reports these values in `release.yml`, where the fix goes.

actionlint does not report this: it types a workflow_dispatch number input as a
number. See https://github.com/orgs/community/discussions/67182.

What the script checks
----------------------
For each workflow with a workflow_dispatch trigger, for each job that calls a
reusable workflow found in the same checkout, for each `with:` value:

- The callee input must be a number or a boolean. String inputs accept anything.
- The value must be a bare `${{ inputs.<name> }}`. Any other expression, such as
  `${{ fromJSON(inputs.retries) }}` or `${{ inputs.dry-run || false }}`, is accepted:
  the script assumes it converts the value.

The value is then reported if one of these is true:

- `<name>` is not a workflow_dispatch input (it is empty on a manual run).
- The callee input is a number (a workflow_dispatch input is never a number).
- The callee input is a boolean and `<name>` is not a boolean workflow_dispatch
  input.

Limits
------
- Callees in another repository, or on another ref of this repository, are
  read from this checkout when the path exists here. The script does not fetch
  them.
- The check is on the workflow files only. It does not run anything on GitHub.

Usage
-----
From the repository root:

    uv run --project .github/actions/check-dispatch-call-types check-dispatch-call-types [workflow files]
"""

from __future__ import annotations

import argparse
import re
import sys
from collections.abc import Iterator
from pathlib import Path
from typing import Any

import yaml
from pydantic import BaseModel, Field, field_validator, model_validator

# Callee input types that reject a string value.
TYPED_INPUTS = ("number", "boolean")

# A `with:` value that is only a reference to an input of the caller,
# for example `${{ inputs.retries }}`. Captures the input name.
BARE_INPUT = re.compile(r"^\s*\$\{\{\s*inputs\.(?P<name>[\w-]+)\s*\}\}\s*$")

# The `uses:` value of a job that calls a reusable workflow, either local
# (`./.github/workflows/x.yml`) or remote (`owner/repo/.github/workflows/x.yml@ref`).
# Captures the path of the workflow file inside its repository.
WORKFLOW_USES = re.compile(
    r"^(?:\./|[\w.-]+/[\w.-]+/)(?P<path>\.github/workflows/[\w.-]+\.ya?ml)(?:@.*)?$"
)


# Models of the parts of a workflow file that the check reads.
# Pydantic ignores all other keys of the file.


class Input(BaseModel):
    """One input of a trigger, for example `on.workflow_dispatch.inputs.retries`."""

    # GitHub uses string when an input has no `type:`.
    type: str = "string"


class Event(BaseModel):
    """One trigger under `on:`, for example `on.workflow_dispatch`."""

    inputs: dict[str, Input] = Field(default_factory=dict)


class Triggers(BaseModel):
    """The `on:` section. Only the two triggers that declare inputs are kept.

    A trigger is None when the workflow does not have it.
    """

    workflow_dispatch: Event | None = None
    workflow_call: Event | None = None

    @field_validator("workflow_dispatch", "workflow_call", mode="before")
    @classmethod
    def bare_event(cls, value: Any) -> Any:
        """Read a trigger written with no value (`workflow_dispatch:`) as present, with no inputs."""
        return {} if value is None else value


class Job(BaseModel):
    """One job under `jobs:`. Only jobs with `uses:` call a reusable workflow."""

    uses: str = ""
    # `with` is a Python keyword, so the field has another name.
    with_: dict[str, Any] = Field(default_factory=dict, alias="with")


class Workflow(BaseModel):
    """A workflow file."""

    on: Triggers = Field(default_factory=Triggers)
    jobs: dict[str, Job] = Field(default_factory=dict)

    @model_validator(mode="before")
    @classmethod
    def normalize_on(cls, data: Any) -> Any:
        """Bring the `on:` section to its mapping form before validation.

        - PyYAML parses the bare key `on` as the boolean True: rename it to "on".
        - `on: push` and `on: [push, workflow_dispatch]` become
          `{"push": {}, "workflow_dispatch": {}}`.
        """
        if not isinstance(data, dict):
            return data
        if True in data:
            data = {**data, "on": data.pop(True)}
        on = data.get("on")
        if isinstance(on, str):
            data = {**data, "on": {on: {}}}
        elif isinstance(on, list):
            data = {**data, "on": {name: {} for name in on}}
        return data

    @classmethod
    def load(cls, path: Path) -> Workflow:
        """Read and validate a workflow file."""
        return cls.model_validate(yaml.safe_load(path.read_text()) or {})

    @property
    def dispatch_inputs(self) -> dict[str, Input]:
        """The inputs set on a manual run (workflow_dispatch)."""
        return self.on.workflow_dispatch.inputs if self.on.workflow_dispatch else {}

    @property
    def call_inputs(self) -> dict[str, Input]:
        """The inputs accepted when another workflow calls this one (workflow_call)."""
        return self.on.workflow_call.inputs if self.on.workflow_call else {}


class Problem(BaseModel, frozen=True):
    """One `with:` value that fails on a manual run."""

    file: Path
    # Line of the `with:` entry in `file`, counted from 1.
    line: int
    job: str
    callee_input: str
    callee_type: str
    message: str

    def __str__(self) -> str:
        return (
            f"{self.file}:{self.line}: job `{self.job}`, input `{self.callee_input}` "
            f"({self.callee_type}): {self.message}"
        )

    def github_annotation(self) -> str:
        """Return the problem as a GitHub Actions `::error` workflow command.

        GitHub shows it as an annotation on the line of the `with:` entry.
        See https://docs.github.com/en/actions/reference/workflows-and-actions/workflow-commands#setting-an-error-message
        """
        title = f"Input `{self.callee_input}` ({self.callee_type}) fails on workflow_dispatch"
        message = f"Job `{self.job}`: {self.message}"
        return (
            f"::error file={_escape_property(str(self.file))},line={self.line},"
            f"title={_escape_property(title)}::{_escape_data(message)}"
        )


def _escape_data(value: str) -> str:
    """Escape the message of a workflow command."""
    return value.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")


def _escape_property(value: str) -> str:
    """Escape a property value (file, title) of a workflow command."""
    return _escape_data(value).replace(":", "%3A").replace(",", "%2C")


def with_entry_lines(path: Path) -> dict[tuple[str, str], int]:
    """Return the line of each `jobs.<job>.with.<input>` entry of a workflow file.

    The keys are (job, input) pairs, the lines are counted from 1.
    `yaml.safe_load` drops the positions, so the file is read again as a node tree.
    """
    lines: dict[tuple[str, str], int] = {}
    root = yaml.compose(path.read_text())
    jobs = _mapping_value(root, "jobs")
    if not isinstance(jobs, yaml.MappingNode):
        return lines
    for job_key, job in jobs.value:
        with_ = _mapping_value(job, "with")
        if not isinstance(with_, yaml.MappingNode):
            continue
        for input_key, _ in with_.value:
            lines[(job_key.value, input_key.value)] = input_key.start_mark.line + 1
    return lines


def _mapping_value(node: yaml.Node | None, key: str) -> yaml.Node | None:
    """Return the value of `key` in a mapping node, or None."""
    if not isinstance(node, yaml.MappingNode):
        return None
    pairs: list[tuple[yaml.Node, yaml.Node]] = node.value
    for key_node, value_node in pairs:
        if key_node.value == key:
            return value_node
    return None


def resolve_callee(uses: str, root: Path) -> Path | None:
    """Return the file of the reusable workflow that `uses:` calls, inside `root`.

    Returns None when `uses:` is not a reusable workflow call (for example an
    empty value, or a job with steps), or when the file is not in `root`.
    """
    match = WORKFLOW_USES.match(uses)
    if not match:
        return None
    path = root / match["path"]
    return path if path.is_file() else None


def check_call(input_name: str, value: Any, callee: Workflow, caller: Workflow) -> str | None:
    """Check one `with:` value of a call. Return why it fails on a manual run, or None.

    `input_name` and `value` are one entry of the job's `with:` mapping.
    """
    callee_input = callee.call_inputs.get(input_name)
    if callee_input is None or callee_input.type not in TYPED_INPUTS:
        return None

    match = BARE_INPUT.match(str(value))
    if not match:
        return None

    caller_input_name = match["name"]
    caller_input = caller.dispatch_inputs.get(caller_input_name)

    if caller_input is None:
        if caller_input_name in caller.call_inputs:
            return (
                f"`inputs.{caller_input_name}` is declared under workflow_call only, "
                "so it is empty on workflow_dispatch"
            )
        return f"`inputs.{caller_input_name}` is not declared"

    if callee_input.type == "number":
        return (
            f"`inputs.{caller_input_name}` is a string on workflow_dispatch "
            f"(declared as {caller_input.type}); wrap it in fromJSON()"
        )

    if caller_input.type != "boolean":
        return (
            f"`inputs.{caller_input_name}` is declared as {caller_input.type} on workflow_dispatch"
        )

    return None


def check_workflow(path: Path) -> Iterator[Problem]:
    """Check every reusable workflow call of the workflow file at `path`.

    Only workflows with a workflow_dispatch trigger are checked: the problem
    happens on a manual run only.
    """
    caller = Workflow.load(path)
    if caller.on.workflow_dispatch is None:
        return

    # The repository root: `path` is <root>/.github/workflows/<file>.
    root = path.resolve().parents[2]
    lines = with_entry_lines(path)

    for job_name, job in caller.jobs.items():
        callee_path = resolve_callee(job.uses, root)
        if callee_path is None:
            continue
        callee = Workflow.load(callee_path)

        for input_name, value in job.with_.items():
            message = check_call(input_name, value, callee, caller)
            if message:
                yield Problem(
                    file=path,
                    line=lines.get((job_name, input_name), 1),
                    job=job_name,
                    callee_input=input_name,
                    callee_type=callee.call_inputs[input_name].type,
                    message=message,
                )


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description=(
            "Report workflows that fail to start on a manual run (workflow_dispatch) "
            "because a `with:` value passed to a reusable workflow does not match the "
            "input type of that workflow. Only reusable workflows found in the same "
            "checkout are read."
        ),
    )
    parser.add_argument(
        "workflows",
        nargs="*",
        type=Path,
        help=(
            "workflow files to check; files that are not .yml or .yaml are skipped "
            "(default: every workflow under .github/workflows)"
        ),
    )
    parser.add_argument(
        "--format",
        choices=("text", "github"),
        default="text",
        help=(
            "output format: one line per problem (text), or GitHub Actions error "
            "annotations on the lines of the `with:` entries (github)"
        ),
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    """Print one line per problem. Return 1 when there is a problem, 0 otherwise."""
    args = parse_args(argv)
    candidates = args.workflows or sorted(Path(".github/workflows").iterdir())
    files = [path for path in candidates if path.suffix in (".yml", ".yaml")]

    problems = [problem for path in files for problem in check_workflow(path)]
    for problem in problems:
        print(problem.github_annotation() if args.format == "github" else problem)
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
