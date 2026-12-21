from collections.abc import Sequence
from pathlib import Path
from unittest import mock

import pytest

from loadtestctl.cli import cli
from loadtestctl.scaffold.scaffold import ScaffoldRequest

CLI = "loadtestctl.scaffold.cli"


def run(argv: Sequence[str]) -> int:
    try:
        cli(args=["scaffold", *argv], prog_name="loadtestctl")
    except SystemExit as error:
        return int(error.code) if isinstance(error.code, int) else 1
    return 0


def scaffold_request(argv: Sequence[str], tmp_path: Path) -> ScaffoldRequest:
    with mock.patch(f"{CLI}.scaffold", return_value=tmp_path / "c8-demo") as scaffold:
        assert run(["--setup-dir", str(tmp_path), *argv]) == 0
    request: ScaffoldRequest = scaffold.call_args.args[0]
    return request


@pytest.fixture(autouse=True)
def fixed_author(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("GIT_AUTHOR", "golden-test")


def test_should_list_the_versions(capsys: pytest.CaptureFixture[str]) -> None:
    assert run(["--list-versions"]) == 0

    assert capsys.readouterr().out == "main stable-87 stable-88 stable-89 stable-810\n"


def test_should_use_the_defaults(tmp_path: Path) -> None:
    request = scaffold_request(["demo"], tmp_path)

    assert request.version.name == "main"
    assert request.namespace == "c8-demo"
    assert request.secondary_storage == "elasticsearch"
    assert request.ttl_days == 1
    assert request.enable_optimize is True
    assert request.use_pgbouncer is False
    assert request.availability_zone == "europe-west1-b"
    assert request.author == "golden-test"


def test_should_accept_options_after_the_arguments(tmp_path: Path) -> None:
    request = scaffold_request(["perf", "postgresql", "3", "FALSE", "--use-pgbouncer", "-t", "stable-89"], tmp_path)

    assert request.version.name == "stable-89"
    assert request.secondary_storage == "postgresql"
    assert request.ttl_days == 3
    assert request.enable_optimize is False
    assert request.use_pgbouncer is True


def test_should_override_the_derived_zone(tmp_path: Path) -> None:
    request = scaffold_request(["--availability-zone", "europe-west1-d", "demo"], tmp_path)

    assert request.availability_zone == "europe-west1-d"


def test_should_disable_optimize_without_secondary_storage(tmp_path: Path) -> None:
    request = scaffold_request(["demo", "none", "1", "true"], tmp_path)

    assert request.enable_optimize is False


@pytest.mark.parametrize(
    "argv",
    [
        [],
        ["demo", "opensearch", "-t", "stable-87"],
        ["demo", "elasticsearch", "1", "true", "--use-pgbouncer"],
        ["demo", "--availability-zone", "west"],
        ["demo", "-t", "stable-99"],
        ["demo", "elasticsearch", "one"],
        [""],
    ],
)
def test_should_reject_invalid_input(argv: list[str], tmp_path: Path) -> None:
    with mock.patch(f"{CLI}.scaffold") as scaffold:
        assert run(["--setup-dir", str(tmp_path), *argv]) != 0
    scaffold.assert_not_called()


def test_should_print_the_directory(tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    scaffold_request(["demo"], tmp_path)

    assert capsys.readouterr().out == f"directory={tmp_path / 'c8-demo'}\n"


def test_should_append_the_directory_to_the_result_file(tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    result_file = tmp_path / "result"
    result_file.write_text("before=1\n")

    scaffold_request(["demo", "--result-file", str(result_file)], tmp_path)

    assert result_file.read_text() == f"before=1\ndirectory={tmp_path / 'c8-demo'}\n"
    assert capsys.readouterr().out == ""


def test_should_warm_the_chart_cache_of_the_target_version(tmp_path: Path) -> None:
    with mock.patch(f"{CLI}.warm_chart_cache") as warm:
        assert run(["-t", "stable-88", "--warm-platform-chart-cache"]) == 0

    assert warm.call_args.args[0].name == "stable-88"


def test_should_use_the_defaults_for_empty_arguments(tmp_path: Path) -> None:
    request = scaffold_request(["demo", "", "", ""], tmp_path)

    assert request.secondary_storage == "elasticsearch"
    assert request.ttl_days == 1
    assert request.enable_optimize is True


def test_should_fail_cleanly_when_the_result_file_cannot_be_written(tmp_path: Path) -> None:
    with mock.patch(f"{CLI}.scaffold", return_value=tmp_path / "c8-demo"):
        assert run(["--setup-dir", str(tmp_path), "demo", "--result-file", str(tmp_path / "missing" / "result")]) == 1
