import pytest

from loadtestctl.cli import cli


def test_should_accept_help_and_exit_with_zero() -> None:
    with pytest.raises(SystemExit) as exec_info:
        cli(args=["--help"], prog_name="loadtestctl")

    assert exec_info.value.code == 0


def test_should_require_a_subcommand() -> None:
    with pytest.raises(SystemExit) as exec_info:
        cli(args=[], prog_name="loadtestctl")

    assert exec_info.value.code == 2


@pytest.mark.parametrize(
    ("command", "description"),
    [
        ("report", "Build a wide load-test report"),
        ("prometheus", "Forward a local port"),
        ("physical-tenants", "Prepare and report on physical tenant load tests"),
    ],
)
def test_should_list_subcommands_in_help(capsys: pytest.CaptureFixture[str], command: str, description: str) -> None:
    with pytest.raises(SystemExit):
        cli(args=["--help"], prog_name="loadtestctl")

    assert f"{command} {description}" in " ".join(capsys.readouterr().out.split())


def test_should_list_physical_tenant_subcommands_in_help(capsys: pytest.CaptureFixture[str]) -> None:
    with pytest.raises(SystemExit):
        cli(args=["physical-tenants", "--help"], prog_name="loadtestctl")

    commands = {words[0] for line in capsys.readouterr().out.splitlines() if (words := line.split())}
    assert {"profiles", "report"} <= commands
