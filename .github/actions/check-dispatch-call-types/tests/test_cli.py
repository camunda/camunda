from pathlib import Path

import pytest

from check_dispatch_call_types import cli

CALLEE = """
on:
  workflow_call:
    inputs:
      ttl: {type: number}
      enabled: {type: boolean}
      name: {type: string}
jobs:
  noop:
    runs-on: ubuntu-latest
    steps:
      - run: "true"
"""


def _messages(tmp_path: Path, caller: str) -> list[str]:
    workflows = tmp_path / ".github" / "workflows"
    workflows.mkdir(parents=True)
    (workflows / "callee.yml").write_text(CALLEE)
    caller_path = workflows / "caller.yml"
    caller_path.write_text(caller)
    return [problem.message for problem in cli.check_workflow(caller_path)]


def test_should_report_number_dispatch_input_passed_to_number_input(tmp_path: Path) -> None:
    # given
    caller = """
on:
  workflow_dispatch:
    inputs:
      ttl: {type: number}
jobs:
  call:
    uses: ./.github/workflows/callee.yml
    with:
      ttl: ${{ inputs.ttl }}
"""

    # when
    messages = _messages(tmp_path, caller)

    # then
    assert messages == [
        "`inputs.ttl` is a string on workflow_dispatch (declared as number); wrap it in fromJSON()"
    ]


def test_should_report_workflow_call_only_input_passed_to_boolean_input(tmp_path: Path) -> None:
    # given
    caller = """
on:
  workflow_dispatch:
  workflow_call:
    inputs:
      enabled: {type: boolean}
jobs:
  call:
    uses: ./.github/workflows/callee.yml
    with:
      enabled: ${{ inputs.enabled }}
"""

    # when
    messages = _messages(tmp_path, caller)

    # then
    assert messages == [
        "`inputs.enabled` is declared under workflow_call only, so it is empty on workflow_dispatch"
    ]


def test_should_report_choice_dispatch_input_passed_to_boolean_input(tmp_path: Path) -> None:
    # given
    caller = """
on:
  workflow_dispatch:
    inputs:
      enabled: {type: choice, options: ["true", "false"]}
jobs:
  call:
    uses: ./.github/workflows/callee.yml
    with:
      enabled: ${{ inputs.enabled }}
"""

    # when
    messages = _messages(tmp_path, caller)

    # then
    assert messages == ["`inputs.enabled` is declared as choice on workflow_dispatch"]


def test_should_accept_boolean_dispatch_input_passed_to_boolean_input(tmp_path: Path) -> None:
    # given
    caller = """
on:
  workflow_dispatch:
    inputs:
      enabled: {type: boolean}
jobs:
  call:
    uses: ./.github/workflows/callee.yml
    with:
      enabled: ${{ inputs.enabled }}
"""

    # when
    messages = _messages(tmp_path, caller)

    # then
    assert messages == []


def test_should_accept_converted_values(tmp_path: Path) -> None:
    # given
    caller = """
on:
  workflow_dispatch:
    inputs:
      ttl: {type: number}
  workflow_call:
    inputs:
      ttl: {type: number}
      enabled: {type: boolean}
jobs:
  call:
    uses: ./.github/workflows/callee.yml
    with:
      ttl: ${{ fromJSON(format('{0}', inputs.ttl)) }}
      enabled: ${{ inputs.enabled || false }}
"""

    # when
    messages = _messages(tmp_path, caller)

    # then
    assert messages == []


def test_should_accept_any_value_for_string_input(tmp_path: Path) -> None:
    # given
    caller = """
on:
  workflow_dispatch:
    inputs:
      ttl: {type: number}
jobs:
  call:
    uses: ./.github/workflows/callee.yml
    with:
      name: ${{ inputs.ttl }}
"""

    # when
    messages = _messages(tmp_path, caller)

    # then
    assert messages == []


def test_should_skip_workflow_without_dispatch_trigger(tmp_path: Path) -> None:
    # given
    caller = """
on:
  workflow_call:
    inputs:
      ttl: {type: number}
jobs:
  call:
    uses: ./.github/workflows/callee.yml
    with:
      ttl: ${{ inputs.ttl }}
"""

    # when
    messages = _messages(tmp_path, caller)

    # then
    assert messages == []


def test_should_read_dispatch_trigger_from_list_form(tmp_path: Path) -> None:
    # given
    caller = """
on: [push, workflow_dispatch]
jobs:
  call:
    uses: ./.github/workflows/callee.yml
    with:
      enabled: ${{ inputs.enabled }}
"""

    # when
    messages = _messages(tmp_path, caller)

    # then
    assert messages == ["`inputs.enabled` is not declared"]


def test_should_resolve_remote_call_of_same_repository_from_checkout(tmp_path: Path) -> None:
    # given
    caller = """
on:
  workflow_dispatch:
    inputs:
      ttl: {type: number}
jobs:
  call:
    uses: camunda/camunda/.github/workflows/callee.yml@main
    with:
      ttl: ${{ inputs.ttl }}
"""

    # when
    messages = _messages(tmp_path, caller)

    # then
    assert len(messages) == 1


def test_should_print_github_annotation_on_line_of_with_entry(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    # given
    workflows = tmp_path / ".github" / "workflows"
    workflows.mkdir(parents=True)
    (workflows / "callee.yml").write_text(CALLEE)
    caller_path = workflows / "caller.yml"
    caller_path.write_text(
        """on:
  workflow_dispatch:
    inputs:
      ttl: {type: number}
jobs:
  call:
    uses: ./.github/workflows/callee.yml
    with:
      name: fixed
      ttl: ${{ inputs.ttl }}
"""
    )

    # when
    exit_code = cli.main(["--format", "github", str(caller_path)])

    # then
    assert exit_code == 1
    assert capsys.readouterr().out == (
        f"::error file={caller_path},line=10,"
        "title=Input `ttl` (number) fails on workflow_dispatch::"
        "Job `call`: `inputs.ttl` is a string on workflow_dispatch (declared as number); "
        "wrap it in fromJSON()\n"
    )
