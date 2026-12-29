from collections.abc import Sequence
from pathlib import Path

import pytest

from loadtestctl.cli import cli
from loadtestctl.install.cli import DEFAULT_SETUP_DIR

# Records its working directory and its arguments, NUL separated, so the tests see the exact argv.
FAKE_MAKE = """#!/usr/bin/env bash
pwd > "$RECORD.cwd"
printf '%s\\0' "$@" > "$RECORD"
exit "${MAKE_EXIT_CODE:-0}"
"""

REQUIRED = [
    "--image-tag",
    "ck-abc",
    "--image-repository",
    "registry.camunda.cloud/team-zeebe",
    "--image-registry",
    "registry.camunda.cloud",
    "--camunda-repository",
    "team-zeebe/camunda",
    "--optimize-repository",
    "team-zeebe/optimize",
]


@pytest.fixture
def setup_dir(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Path:
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    make = bin_dir / "make"
    make.write_text(FAKE_MAKE)
    make.chmod(0o755)
    monkeypatch.setenv("PATH", f"{bin_dir}:{Path('/usr/bin')}:{Path('/bin')}")
    monkeypatch.setenv("RECORD", str(tmp_path / "make.rec"))
    setup = tmp_path / "setup"
    (setup / "c8-test").mkdir(parents=True)
    return setup


def run(argv: Sequence[str]) -> int:
    try:
        cli(args=["install", *argv], prog_name="loadtestctl")
    except SystemExit as error:
        return int(error.code) if isinstance(error.code, int) else 1
    return 0


def recorded(setup_dir: Path) -> tuple[str, list[str]]:
    record = setup_dir.parent / "make.rec"
    cwd = Path(f"{record}.cwd").read_text().strip()
    return cwd, record.read_text().split("\0")[:-1]


def test_should_list_install_subcommand_in_help(capsys: pytest.CaptureFixture[str]) -> None:
    with pytest.raises(SystemExit):
        cli(args=["--help"], prog_name="loadtestctl")

    assert "install" in capsys.readouterr().out


def test_should_default_to_the_setup_folder_of_the_repository() -> None:
    assert DEFAULT_SETUP_DIR == Path(__file__).resolve().parents[3] / "setup"
    assert (DEFAULT_SETUP_DIR / "common.mk").is_file()


def test_should_run_make_in_the_load_test_folder_with_each_value_as_one_argument(setup_dir: Path) -> None:
    exit_code = run(
        [
            "c8-test",
            "--setup-dir",
            str(setup_dir),
            *REQUIRED,
            "--enable-optimize",
            "true",
            "--chaos",
            "true",
            "--physical-tenant-count",
            "2",
            "--physical-tenant-profiles",
            "150:6 50:3",
            "--platform-helm-values",
            "--set a=1 --set b='x y'",
            "--dual-region",
        ]
    )

    assert exit_code == 0
    cwd, argv = recorded(setup_dir)
    assert cwd == str(setup_dir / "c8-test")
    assert argv == [
        "install",
        "scenario=",
        "chaos=true",
        "physical_tenant_count=2",
        "physical_tenant_profiles=150:6 50:3",
        (
            "additional_platform_configuration=--set orchestration.image.registry=registry.camunda.cloud "
            "--set orchestration.image.repository=team-zeebe/camunda --set orchestration.image.tag=ck-abc "
            "--set optimize.image.registry=registry.camunda.cloud --set optimize.image.repository=team-zeebe/optimize "
            "--set optimize.image.tag=ck-abc --set a=1 --set b='x y'"
        ),
        (
            "additional_load_test_configuration=--set global.image.tag=ck-abc "
            "--set global.image.repository=registry.camunda.cloud/team-zeebe "
            "--set global.image.pullSecrets[0].name=harbor-registry"
        ),
        "additional_load_test_setup_configuration=",
        "dual_region=true",
    ]


def test_should_read_options_from_the_environment(setup_dir: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("LOADTESTCTL_INSTALL_TARGET", "install-stable")
    monkeypatch.setenv("LOADTESTCTL_INSTALL_SCENARIO", "typical")

    assert run(["c8-test", "--setup-dir", str(setup_dir), *REQUIRED]) == 0

    _, argv = recorded(setup_dir)
    assert argv[:2] == ["install-stable", "scenario=typical"]


def test_should_exit_with_the_exit_code_of_make(setup_dir: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("MAKE_EXIT_CODE", "2")

    assert run(["c8-test", "--setup-dir", str(setup_dir), *REQUIRED]) == 2


def test_should_log_the_make_command_to_stderr(setup_dir: Path, capsys: pytest.CaptureFixture[str]) -> None:
    assert run(["c8-test", "--setup-dir", str(setup_dir), *REQUIRED, "--scenario", "a b"]) == 0

    captured = capsys.readouterr()
    assert captured.out == ""
    assert "make install 'scenario=a b'" in captured.err


def test_should_fail_for_a_missing_load_test_folder(setup_dir: Path, capsys: pytest.CaptureFixture[str]) -> None:
    assert run(["c8-missing", "--setup-dir", str(setup_dir), *REQUIRED]) == 1

    assert "c8-missing does not exist" in capsys.readouterr().err
    assert not (setup_dir.parent / "make.rec").exists()


def test_should_fail_without_make_on_the_path(
    setup_dir: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    monkeypatch.setenv("PATH", str(setup_dir))

    assert run(["c8-test", "--setup-dir", str(setup_dir), *REQUIRED]) == 1

    assert "Could not run make" in capsys.readouterr().err


@pytest.mark.parametrize(
    "argv",
    [
        ["c8-test"],
        ["../c8-test", *REQUIRED],
        ["c8-test", *REQUIRED, "--target", "uninstall"],
        ["c8-test", *REQUIRED, "--chaos", "maybe"],
        ["c8-test", *REQUIRED, "--physical-tenant-count", "-1"],
    ],
)
def test_should_reject_invalid_options(setup_dir: Path, argv: list[str]) -> None:
    assert run([*argv, "--setup-dir", str(setup_dir)]) == 2

    assert not (setup_dir.parent / "make.rec").exists()
