"""Unit tests for check_dispatch_call_types.py.

Run with:
    pytest .github/scripts/check-dispatch-call-types/test_check_dispatch_call_types.py
"""

import importlib.util
import os
import sys
from pathlib import Path

# Load the module by file path, so the tests do not depend on pytest's import mode.
_SCRIPT = os.path.join(os.path.dirname(__file__), "check_dispatch_call_types.py")
_spec = importlib.util.spec_from_file_location("check_dispatch_call_types", _SCRIPT)
cdct = importlib.util.module_from_spec(_spec)
sys.modules["check_dispatch_call_types"] = cdct
_spec.loader.exec_module(cdct)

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
    return [problem.message for problem in cdct.check_workflow(caller_path)]


def test_should_report_number_dispatch_input_passed_to_number_input(tmp_path):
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


def test_should_report_workflow_call_only_input_passed_to_boolean_input(tmp_path):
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


def test_should_report_choice_dispatch_input_passed_to_boolean_input(tmp_path):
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


def test_should_accept_boolean_dispatch_input_passed_to_boolean_input(tmp_path):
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


def test_should_accept_converted_values(tmp_path):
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


def test_should_accept_any_value_for_string_input(tmp_path):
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


def test_should_skip_workflow_without_dispatch_trigger(tmp_path):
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


def test_should_read_dispatch_trigger_from_list_form(tmp_path):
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


def test_should_resolve_remote_call_of_same_repository_from_checkout(tmp_path):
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
