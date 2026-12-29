import json
import os
from collections.abc import Sequence
from datetime import date
from datetime import datetime
from pathlib import Path

import pytest
from click.testing import CliRunner
from click.testing import Result

from loadtestctl.cleanup.namespaces import CleanupResult
from loadtestctl.cleanup.namespaces import LoadTestNamespace
from loadtestctl.cleanup.namespaces import is_expired
from loadtestctl.cli import cli

# Records each call as its arguments joined by `|`, so a test sees how the arguments were split. `get` prints the
# namespace list, and a call whose arguments contain $FAKE_KUBECTL_FAIL exits with 1.
FAKE_KUBECTL = """#!/bin/sh
printf '%s|' "$@" >> "$FAKE_KUBECTL_LOG"
echo >> "$FAKE_KUBECTL_LOG"
case "$*" in
  *"${FAKE_KUBECTL_FAIL:-no failure configured}"*) echo "Error from server: $*" >&2; exit 1 ;;
esac
if [ "$1" = get ]; then cat "$FAKE_KUBECTL_NAMESPACES"; else echo "deleted $*"; fi
"""

KEYCLOAK_DELETE = "delete|keycloak,secret|--ignore-not-found|--namespace|keycloak-operator|--selector|{}"


class FakeKubectl:
    def __init__(self, directory: Path, monkeypatch: pytest.MonkeyPatch) -> None:
        self.log = directory / "calls"
        self.namespaces = directory / "namespaces.json"
        executable = directory / "kubectl"
        executable.write_text(FAKE_KUBECTL)
        executable.chmod(0o755)
        monkeypatch.setenv("PATH", f"{directory}{os.pathsep}{os.environ['PATH']}")
        monkeypatch.setenv("FAKE_KUBECTL_LOG", str(self.log))
        monkeypatch.setenv("FAKE_KUBECTL_NAMESPACES", str(self.namespaces))
        self.given_namespaces({})

    def given_namespaces(self, deadlines: dict[str, str]) -> None:
        items = [{"metadata": {"name": name, "labels": {"deadline-date": d}}} for name, d in deadlines.items()]
        self.namespaces.write_text(json.dumps({"apiVersion": "v1", "items": items}))

    def calls(self) -> list[str]:
        return [line.rstrip("|") for line in self.log.read_text().splitlines()] if self.log.exists() else []


@pytest.fixture
def kubectl(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> FakeKubectl:
    directory = tmp_path / "bin"
    directory.mkdir()
    return FakeKubectl(directory, monkeypatch)


def run(argv: Sequence[str]) -> Result:
    return CliRunner().invoke(cli, ["cleanup", *argv])


@pytest.mark.parametrize(
    ("deadline", "expired"),
    [("2026-12-20", True), ("2026-12-21", True), ("2026-12-22", False), ("2027-01-01", False)],
)
def test_should_expire_a_deadline_on_or_before_the_date(deadline: str, expired: bool) -> None:
    assert is_expired(LoadTestNamespace("c8-test", deadline), date(2026, 12, 21)) is expired


@pytest.mark.parametrize("deadline", ["", "never", "2026-1-5", "2026-13-01", "20261201", "2026-W51-1"])
def test_should_never_expire_a_deadline_that_is_not_a_date(deadline: str) -> None:
    assert is_expired(LoadTestNamespace("c8-test", deadline), date(2026, 12, 21)) is False


def test_should_separate_namespaces_with_a_literal_backslash_n_for_the_slack_payload() -> None:
    result = CleanupResult(
        total=3,
        deleted=[LoadTestNamespace("c8-a", "2026-12-01"), LoadTestNamespace("c8-b", "2026-12-02")],
        retained=1,
    )

    assert result.output() == (
        "NAMESPACES<<EOF\n"
        " * c8-a (deadline: 2026-12-01)\\n * c8-b (deadline: 2026-12-02)\\n\n"
        "EOF\n"
        "STATS<<EOF\n"
        "*Total namespaces:* 3  |  *Deleted:* 2  |  *Retained:* 1\n"
        "EOF\n"
    )


def test_should_write_empty_namespaces_when_nothing_expired() -> None:
    assert CleanupResult().output() == (
        "NAMESPACES<<EOF\n\nEOF\nSTATS<<EOF\n*Total namespaces:* 0  |  *Deleted:* 0  |  *Retained:* 0\nEOF\n"
    )


def test_should_list_cleanup_subcommand_in_help() -> None:
    assert "cleanup" in CliRunner().invoke(cli, ["--help"]).output


def test_should_only_list_namespaces_in_a_dry_run(kubectl: FakeKubectl) -> None:
    # given
    kubectl.given_namespaces({"c8-old": "2026-12-01", "c8-new": "2099-01-01"})

    # when
    result = run(["--date", "2026-12-21"])

    # then
    assert result.exit_code == 0, result.stderr
    assert kubectl.calls() == ["get|namespace|-l|deadline-date|-o|json"]
    assert "[DRY-RUN] Would delete namespace: c8-old (deadline: 2026-12-01)" in result.stderr
    assert "*Total namespaces:* 2  |  *Deleted:* 1  |  *Retained:* 1" in result.stdout
    assert " * c8-old (deadline: 2026-12-01)\\n" in result.stdout


def test_should_delete_expired_namespaces_and_their_keycloak_resources(kubectl: FakeKubectl) -> None:
    # given
    kubectl.given_namespaces({"c8-a": "2026-12-20", "c8-keep": "2026-12-22", "c8-b": "2026-12-21"})

    # when
    result = run(["--execute", "--date", "2026-12-21"])

    # then
    assert result.exit_code == 0, result.stderr
    assert kubectl.calls()[1:] == [
        "delete|namespace|c8-a|--wait=false",
        KEYCLOAK_DELETE.format("camunda.io/load-test-namespace=c8-a"),
        "delete|namespace|c8-b|--wait=false",
        KEYCLOAK_DELETE.format("camunda.io/load-test-namespace=c8-b"),
    ]
    assert "Running in DRY-RUN mode" not in result.stderr


def test_should_append_the_outputs_to_the_result_file(kubectl: FakeKubectl, tmp_path: Path) -> None:
    # given
    kubectl.given_namespaces({"c8-a": "2026-12-20"})
    result_file = tmp_path / "output"
    result_file.write_text("existing=1\n")

    # when
    result = run(["--execute", "--date", "2026-12-21", "--result-file", str(result_file)])

    # then
    assert result.exit_code == 0, result.stderr
    assert result.stdout == ""
    assert result_file.read_text() == (
        "existing=1\n"
        "NAMESPACES<<EOF\n * c8-a (deadline: 2026-12-20)\\n\nEOF\n"
        "STATS<<EOF\n*Total namespaces:* 1  |  *Deleted:* 1  |  *Retained:* 0\nEOF\n"
    )


def test_should_read_the_options_from_the_environment(
    kubectl: FakeKubectl, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    # given
    kubectl.given_namespaces({"c8-a": "2026-12-20"})
    monkeypatch.setenv("LOADTESTCTL_CLEANUP_DATE", "2026-12-19")
    monkeypatch.setenv("LOADTESTCTL_CLEANUP_RESULT_FILE", str(tmp_path / "output"))

    # when
    result = run([])

    # then
    assert result.exit_code == 0, result.stderr
    assert "Date used for deletion: 2026-12-19" in result.stderr
    assert "*Deleted:* 0  |  *Retained:* 1" in (tmp_path / "output").read_text()


def test_should_use_today_when_the_date_variable_is_empty(
    kubectl: FakeKubectl, monkeypatch: pytest.MonkeyPatch
) -> None:
    # given: a scheduled run passes the empty workflow input
    monkeypatch.setenv("LOADTESTCTL_CLEANUP_DATE", "")

    # when
    result = run([])

    # then
    assert result.exit_code == 0, result.stderr
    assert f"Date used for deletion: {datetime.now().astimezone().date().isoformat()}" in result.stderr


def test_should_reject_a_date_that_is_not_yyyy_mm_dd(kubectl: FakeKubectl) -> None:
    result = run(["--date", "tomorrow"])

    assert result.exit_code == 2
    assert kubectl.calls() == []


def test_should_fail_without_output_when_the_namespaces_cannot_be_listed(
    kubectl: FakeKubectl, monkeypatch: pytest.MonkeyPatch
) -> None:
    # given
    monkeypatch.setenv("FAKE_KUBECTL_FAIL", "get")

    # when
    result = run(["--execute"])

    # then
    assert result.exit_code == 1
    assert "Could not list the namespaces: Error from server: get" in result.stderr
    assert result.stdout == ""


def test_should_delete_the_other_namespaces_and_fail_when_one_deletion_fails(
    kubectl: FakeKubectl, monkeypatch: pytest.MonkeyPatch
) -> None:
    # given
    kubectl.given_namespaces({"c8-a": "2026-12-20", "c8-b": "2026-12-20"})
    monkeypatch.setenv("FAKE_KUBECTL_FAIL", "namespace c8-a")

    # when
    result = run(["--execute", "--date", "2026-12-21"])

    # then
    assert result.exit_code == 1
    assert "delete|namespace|c8-b|--wait=false" in kubectl.calls()
    assert KEYCLOAK_DELETE.format("camunda.io/load-test-namespace=c8-a") in kubectl.calls()
    assert "Could not delete all resources of: c8-a" in result.stderr


def test_should_fail_when_the_result_file_cannot_be_written(kubectl: FakeKubectl, tmp_path: Path) -> None:
    # given
    kubectl.given_namespaces({"c8-a": "2026-12-20"})

    # when
    result = run(["--execute", "--date", "2026-12-21", "--result-file", str(tmp_path / "missing" / "output")])

    # then
    assert result.exit_code == 1
    assert "NAMESPACES<<EOF" in result.stdout
    assert "Could not write result file" in result.stderr


def test_should_not_execute_from_the_environment(kubectl: FakeKubectl, monkeypatch: pytest.MonkeyPatch) -> None:
    # given
    kubectl.given_namespaces({"c8-a": "2026-12-20"})
    monkeypatch.setenv("LOADTESTCTL_CLEANUP_EXECUTE", "1")

    # when
    result = run(["--date", "2026-12-21"])

    # then
    assert result.exit_code == 0, result.stderr
    assert not any(call.startswith("delete") for call in kubectl.calls())


def test_should_reject_a_date_that_is_not_zero_padded(kubectl: FakeKubectl) -> None:
    result = run(["--date", "2026-1-5"])

    assert result.exit_code == 2
    assert kubectl.calls() == []
