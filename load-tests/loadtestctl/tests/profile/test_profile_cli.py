import os
from collections.abc import Sequence
from pathlib import Path
from unittest import mock

import pytest
from click.testing import CliRunner
from click.testing import Result

from loadtestctl.cli import cli
from loadtestctl.profile import profiler
from loadtestctl.profile.profiler import ProfileError
from loadtestctl.profile.profiler import ProfileRequest

from .test_profiler import write_profiler_archive

# A stand-in for kubectl that behaves like a pod with the legacy data path, no profiler installed and one
# Java process. It logs every call, one argument per line and a separator line after each call.
FAKE_KUBECTL = """\
#!/usr/bin/env bash
{ printf '%s\\n' "$@"; echo '---'; } >> "$FAKE_KUBECTL_LOG"
if [ "$1" = "cp" ]; then
  case "$2" in
    *:*) echo "<html>$2</html>" > "$3" ;;
    *) cat "$2" >> "$FAKE_KUBECTL_LOG"; echo >> "$FAKE_KUBECTL_LOG"; echo '---' >> "$FAKE_KUBECTL_LOG" ;;
  esac
  exit 0
fi
shift 3
case "$1" in
  ls) echo "ls: $2: No such file or directory" >&2; exit 1 ;;
  test) exit 1 ;;
  ps) printf '    PID TTY      STAT   TIME COMMAND\\n      1 ?        Ssl  570:26 /usr/bin/java -Xmx1g\\n' ;;
  */asprof) echo "Profiling for $5 seconds"; echo "Done" ;;
esac
"""


@pytest.fixture(autouse=True)
def clean_script_environment(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("PROFILING_DURATION", raising=False)
    monkeypatch.delenv("OUTPUT_DIR", raising=False)


def invoke(argv: Sequence[str], env: dict[str, str] | None = None) -> Result:
    return CliRunner().invoke(cli, ["profile", *argv], env=env)


def profile_request(argv: Sequence[str], env: dict[str, str] | None = None) -> ProfileRequest:
    with mock.patch("loadtestctl.profile.cli.profile", return_value=Path("out/flamegraph-cpu.html")) as profile:
        result = invoke(argv, env)
    assert result.exit_code == 0, result.output
    request: ProfileRequest = profile.call_args.args[0]
    return request


def calls(log: Path) -> list[list[str]]:
    blocks = log.read_text().split("---\n")
    return [block.splitlines() for block in blocks if block]


def test_should_profile_a_pod_through_a_real_kubectl_process(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    # given
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    kubectl = bin_dir / "kubectl"
    kubectl.write_text(FAKE_KUBECTL)
    kubectl.chmod(0o755)
    archive = tmp_path / "async-profiler.tar.gz"
    write_profiler_archive(archive)
    monkeypatch.setattr(profiler, "ASYNC_PROFILER_URL", archive.as_uri())
    log = tmp_path / "kubectl.log"
    output_dir = tmp_path / "profiling"
    env = {"PATH": f"{bin_dir}{os.pathsep}{os.environ['PATH']}", "FAKE_KUBECTL_LOG": str(log)}

    # when
    result = invoke(
        [
            "camunda-1",
            "--event",
            "wall",
            "--prefix",
            "flamegraph-test-",
            "--output-dir",
            str(output_dir),
            "--duration",
            "5",
            "--profiler-options=--title 'My title'",
        ],
        env,
    )

    # then
    assert result.exit_code == 0, result.output
    report = output_dir / "flamegraph-test-wall.html"
    assert result.stdout == f"report={report}\n"
    assert report.read_text() == "<html>camunda-1:/usr/local/zeebe/data/flamegraph-test-wall.html</html>\n"
    assert "Profiling for 5 seconds" in result.stderr

    path = "/usr/local/zeebe/data"
    assert calls(log) == [
        ["exec", "camunda-1", "--", "ls", "-la", "/usr/local/camunda/data"],
        ["exec", "camunda-1", "--", "test", "-f", f"{path}/libasyncProfiler.so"],
        mock.ANY,
        ["bin/asprof"],
        mock.ANY,
        ["lib/libasyncProfiler.so"],
        ["exec", "camunda-1", "--", "chmod", "+x", f"{path}/asprof"],
        ["exec", "camunda-1", "--", "ps", "-ax"],
        [
            "exec",
            "camunda-1",
            "--",
            f"{path}/asprof",
            "-e",
            "wall",
            "-d",
            "5",
            "-f",
            f"{path}/flamegraph-test-wall.html",
            "--libpath",
            f"{path}/libasyncProfiler.so",
            "-t",
            "--title",
            "My title",
            "1",
        ],
        ["cp", f"camunda-1:{path}/flamegraph-test-wall.html", str(report)],
        [
            "exec",
            "camunda-1",
            "--",
            "rm",
            "-f",
            f"{path}/asprof",
            f"{path}/libasyncProfiler.so",
            f"{path}/flamegraph-test-wall.html",
        ],
    ]
    copy_asprof, copy_library = calls(log)[2], calls(log)[4]
    assert copy_asprof[0] == "cp" and copy_asprof[2] == f"camunda-1:{path}/asprof"
    assert copy_library[0] == "cp" and copy_library[2] == f"camunda-1:{path}/libasyncProfiler.so"


def test_should_list_profile_subcommand_in_help() -> None:
    assert "profile" in CliRunner().invoke(cli, ["--help"]).output


def test_should_use_the_default_options() -> None:
    request = profile_request(["camunda-0"])

    assert request == ProfileRequest(
        pod="camunda-0",
        event="cpu",
        duration=100,
        prefix="flamegraph-",
        output_dir=Path("profiling"),
        profiler_options=(),
    )


def test_should_read_the_options_of_the_old_script_from_the_environment() -> None:
    request = profile_request(["camunda-0"], {"PROFILING_DURATION": "200", "OUTPUT_DIR": "out/camunda-0"})

    assert request.duration == 200
    assert request.output_dir == Path("out/camunda-0")


def test_should_prefer_the_loadtestctl_environment_variables() -> None:
    env = {
        "PROFILING_DURATION": "200",
        "OUTPUT_DIR": "old",
        "LOADTESTCTL_PROFILE_DURATION": "30",
        "LOADTESTCTL_PROFILE_OUTPUT_DIR": "new",
        "LOADTESTCTL_PROFILE_EVENT": "alloc",
        "LOADTESTCTL_PROFILE_PREFIX": "p-",
        "LOADTESTCTL_PROFILE_PROFILER_OPTIONS": "-t",
    }

    request = profile_request(["camunda-0"], env)

    assert (request.duration, request.output_dir, request.event, request.prefix) == (30, Path("new"), "alloc", "p-")
    assert request.profiler_options == ("-t",)


def test_should_prefer_flags_over_the_environment() -> None:
    request = profile_request(["camunda-0", "-d", "10", "-o", "flag"], {"PROFILING_DURATION": "200", "OUTPUT_DIR": "e"})

    assert (request.duration, request.output_dir) == (10, Path("flag"))


def test_should_split_the_profiler_options_like_a_shell() -> None:
    request = profile_request(["camunda-0", "--profiler-options", "-t --title 'My title'"])

    assert request.profiler_options == ("-t", "--title", "My title")


def test_should_reject_unbalanced_quotes_in_the_profiler_options() -> None:
    result = invoke(["camunda-0", "--profiler-options", "--title 'My title"])

    assert result.exit_code == 2
    assert "Invalid value for '--profiler-options'" in result.output


def test_should_reject_an_unknown_event() -> None:
    assert invoke(["camunda-0", "--event", "lock"]).exit_code == 2


def test_should_require_a_pod() -> None:
    assert invoke([]).exit_code == 2


def test_should_exit_with_1_and_print_no_report_when_profiling_fails() -> None:
    with mock.patch("loadtestctl.profile.cli.profile", side_effect=ProfileError("boom")):
        result = invoke(["camunda-0"])

    assert result.exit_code == 1
    assert result.stdout == ""
    assert "Error: boom" in result.stderr
