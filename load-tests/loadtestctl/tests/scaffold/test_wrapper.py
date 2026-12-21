import shutil
import subprocess
from pathlib import Path

import pytest

# tests/scaffold/test_wrapper.py -> load-tests/setup/newLoadTest.sh
WRAPPER = Path(__file__).resolve().parents[3] / "setup" / "newLoadTest.sh"

pytestmark = pytest.mark.skipif(shutil.which("bash") is None, reason="needs bash")


@pytest.fixture
def layout(tmp_path: Path) -> Path:
    """The wrapper next to a stub loadtestctl that records its arguments and creates the folder."""
    setup = tmp_path / "load-tests" / "setup"
    setup.mkdir(parents=True)
    shutil.copy2(WRAPPER, setup / "newLoadTest.sh")
    stub = tmp_path / "load-tests" / "loadtestctl" / "loadtestctl"
    stub.parent.mkdir()
    stub.write_text(
        """#!/bin/bash
printf '%s\\n' "$@" > "$(dirname "$0")/args"
[[ "${STUB_FAIL:-}" == "true" ]] && exit 3
result=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --setup-dir) setup="$2"; shift 2 ;;
    --result-file) result="$2"; shift 2 ;;
    *) shift ;;
  esac
done
mkdir -p "$setup/c8-demo"
line="directory=$setup/c8-demo"
if [[ -n "$result" ]]; then echo "$line" >> "$result"; else echo "$line"; fi
"""
    )
    stub.chmod(0o755)
    return tmp_path


def bash(script: str, cwd: Path, **env: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["bash", "-c", script],
        cwd=cwd,
        capture_output=True,
        text=True,
        check=False,
        env={"PATH": "/usr/bin:/bin", **env},
    )


def recorded_args(layout: Path) -> list[str]:
    return (layout / "load-tests" / "loadtestctl" / "args").read_text().splitlines()


def test_should_pass_the_arguments_through_when_executed(layout: Path) -> None:
    result = bash(
        "./newLoadTest.sh -t stable-89 demo postgresql 3 true --use-pgbouncer", layout / "load-tests" / "setup"
    )

    assert result.returncode == 0
    setup = str((layout / "load-tests" / "setup").resolve())
    assert recorded_args(layout) == [
        "scaffold",
        "--setup-dir",
        setup,
        "-t",
        "stable-89",
        "demo",
        "postgresql",
        "3",
        "true",
        "--use-pgbouncer",
    ]


def test_should_return_the_failure_when_executed(layout: Path) -> None:
    result = bash("./newLoadTest.sh demo", layout / "load-tests" / "setup", STUB_FAIL="true")

    assert result.returncode == 3


def test_should_change_into_the_new_folder_when_sourced(layout: Path) -> None:
    result = bash(
        ". ./newLoadTest.sh demo && pwd && set | grep -c '^_new_load_test' || true", layout / "load-tests" / "setup"
    )

    lines = result.stdout.splitlines()
    assert lines[0] == str((layout / "load-tests" / "setup" / "c8-demo").resolve())
    assert lines[1] == "0"


def test_should_stay_and_return_the_failure_when_sourced(layout: Path) -> None:
    result = bash(
        '. ./newLoadTest.sh demo; echo "status=$?"; pwd',
        layout / "load-tests" / "setup",
        STUB_FAIL="true",
    )

    assert result.stdout.splitlines() == ["status=3", str((layout / "load-tests" / "setup").resolve())]


def test_should_resolve_loadtestctl_from_another_directory_when_sourced(layout: Path) -> None:
    result = bash(". load-tests/setup/newLoadTest.sh demo && pwd", layout)

    assert result.returncode == 0
    assert result.stdout.strip() == str((layout / "load-tests" / "setup" / "c8-demo").resolve())


def test_should_clean_up_when_sourced_with_errexit(layout: Path, tmp_path: Path) -> None:
    temp_dir = tmp_path / "temp"
    temp_dir.mkdir()

    result = bash(
        "set -e; trap 's=$?; { set | grep -c \"^_new_load_test\" || true; } > leftovers; exit $s' EXIT; . ./newLoadTest.sh demo",
        layout / "load-tests" / "setup",
        STUB_FAIL="true",
        TMPDIR=str(temp_dir),
    )

    assert result.returncode == 3
    assert (layout / "load-tests" / "setup" / "leftovers").read_text().strip() == "0"
    assert list(temp_dir.iterdir()) == []
