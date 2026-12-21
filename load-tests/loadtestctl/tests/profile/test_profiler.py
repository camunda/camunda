import io
import subprocess
import tarfile
from collections.abc import Sequence
from pathlib import Path

import pytest

from loadtestctl.profile import profiler
from loadtestctl.profile.profiler import ASYNC_PROFILER_DIR
from loadtestctl.profile.profiler import ProfileError
from loadtestctl.profile.profiler import ProfileRequest
from loadtestctl.profile.profiler import find_java_pid
from loadtestctl.profile.profiler import profile

PS_OUTPUT = """\
    PID TTY      STAT   TIME COMMAND
      1 ?        Ssl  570:26 /usr/lib/jvm/default-jvm/bin/java -XX:+ExitOnOutOfMemoryError
   5905 pts/0    Rs+    0:00 ps -ax
"""


def completed(stdout: str = "", returncode: int = 0, stderr: str = "") -> subprocess.CompletedProcess[str]:
    return subprocess.CompletedProcess(args=[], returncode=returncode, stdout=stdout, stderr=stderr)


def write_profiler_archive(target: Path) -> None:
    with tarfile.open(target, "w:gz") as tar:
        for name in ("bin/asprof", "lib/libasyncProfiler.so"):
            data = name.encode()
            info = tarfile.TarInfo(f"{ASYNC_PROFILER_DIR}/{name}")
            info.size = len(data)
            tar.addfile(info, io.BytesIO(data))


class FakeKubectl:
    """Answers kubectl calls by the command run in the pod (or `cp`) and records every call."""

    def __init__(self, **overrides: subprocess.CompletedProcess[str]) -> None:
        self.calls: list[list[str]] = []
        self.responses = {"ps": completed(PS_OUTPUT), **overrides}

    def __call__(self, args: Sequence[str]) -> subprocess.CompletedProcess[str]:
        self.calls.append(list(args))
        if args[0] == "cp":
            return self.responses.get("cp", completed())
        command = args[args.index("--") + 1]
        key = "asprof" if command.endswith("/asprof") else command
        return self.responses.get(key, completed())

    def calls_to(self, command: str) -> list[list[str]]:
        return [call for call in self.calls if command in call]


def downloads(urls: list[str]) -> profiler.Downloader:
    def download(url: str, target: Path) -> None:
        urls.append(url)
        write_profiler_archive(target)

    return download


def request(tmp_path: Path, event: str = "cpu", options: tuple[str, ...] = ()) -> ProfileRequest:
    return ProfileRequest(
        pod="camunda-0",
        event=event,
        duration=100,
        prefix="flamegraph-",
        output_dir=tmp_path / "out",
        profiler_options=options,
    )


def asprof_call(kubectl: FakeKubectl) -> list[str]:
    (call,) = [call for call in kubectl.calls if any(arg.endswith("/asprof") for arg in call) and "-e" in call]
    return call


def test_should_profile_the_java_process_and_copy_the_report_out(tmp_path: Path) -> None:
    # given
    kubectl = FakeKubectl()
    urls: list[str] = []

    # when
    report = profile(request(tmp_path), kubectl, downloads(urls))

    # then
    assert report == tmp_path / "out" / "flamegraph-cpu.html"
    assert (tmp_path / "out").is_dir()
    assert asprof_call(kubectl) == [
        "exec",
        "camunda-0",
        "--",
        "/usr/local/camunda/data/asprof",
        "-e",
        "cpu",
        "-d",
        "100",
        "-f",
        "/usr/local/camunda/data/flamegraph-cpu.html",
        "--libpath",
        "/usr/local/camunda/data/libasyncProfiler.so",
        "1",
    ]
    assert ["cp", "camunda-0:/usr/local/camunda/data/flamegraph-cpu.html", str(report)] in kubectl.calls


def test_should_fall_back_to_the_zeebe_data_path(tmp_path: Path) -> None:
    # given
    kubectl = FakeKubectl(ls=completed(returncode=2), test=completed(returncode=1))

    # when
    profile(request(tmp_path), kubectl, downloads([]))

    # then
    assert asprof_call(kubectl)[3] == "/usr/local/zeebe/data/asprof"
    assert ["exec", "camunda-0", "--", "chmod", "+x", "/usr/local/zeebe/data/asprof"] in kubectl.calls


def test_should_download_and_copy_the_profiler_when_missing_on_the_pod(tmp_path: Path) -> None:
    # given
    kubectl = FakeKubectl(test=completed(returncode=1))
    urls: list[str] = []

    # when
    profile(request(tmp_path), kubectl, downloads(urls))

    # then
    assert urls == [profiler.ASYNC_PROFILER_URL]
    copies = [call[2] for call in kubectl.calls if call[0] == "cp" and call[2].startswith("camunda-0:")]
    assert copies == [
        "camunda-0:/usr/local/camunda/data/asprof",
        "camunda-0:/usr/local/camunda/data/libasyncProfiler.so",
    ]


def test_should_reuse_the_profiler_already_on_the_pod(tmp_path: Path) -> None:
    # given
    kubectl = FakeKubectl(test=completed(returncode=0))
    urls: list[str] = []

    # when
    profile(request(tmp_path), kubectl, downloads(urls))

    # then
    assert urls == []
    assert kubectl.calls_to("chmod") == []


@pytest.mark.parametrize(
    ("event", "options", "expected"),
    [
        ("cpu", ("--minwidth", "0.5"), ["--minwidth", "0.5"]),
        ("alloc", (), []),
        ("wall", (), ["-t"]),
        ("wall", ("--title", "My title"), ["-t", "--title", "My title"]),
    ],
)
def test_should_pass_the_event_and_profiler_options(
    tmp_path: Path, event: str, options: tuple[str, ...], expected: list[str]
) -> None:
    # given
    kubectl = FakeKubectl()

    # when
    report = profile(request(tmp_path, event, options), kubectl, downloads([]))

    # then
    call = asprof_call(kubectl)
    assert call[call.index("-e") + 1] == event
    assert call[call.index("--libpath") + 2 : -1] == expected
    assert report.name == f"flamegraph-{event}.html"


def test_should_clean_up_the_pod_after_a_successful_run(tmp_path: Path) -> None:
    # given
    kubectl = FakeKubectl()

    # when
    profile(request(tmp_path), kubectl, downloads([]))

    # then
    assert kubectl.calls[-1] == [
        "exec",
        "camunda-0",
        "--",
        "rm",
        "-f",
        "/usr/local/camunda/data/asprof",
        "/usr/local/camunda/data/libasyncProfiler.so",
        "/usr/local/camunda/data/flamegraph-cpu.html",
    ]


def test_should_clean_up_the_pod_when_profiling_fails(tmp_path: Path) -> None:
    # given
    kubectl = FakeKubectl(asprof=completed(returncode=1, stderr="Target JVM failed to load"))

    # when
    with pytest.raises(ProfileError, match="Target JVM failed to load"):
        profile(request(tmp_path), kubectl, downloads([]))

    # then
    assert kubectl.calls[-1][3:5] == ["rm", "-f"]


def test_should_not_fail_when_the_clean_up_fails(tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    # given
    kubectl = FakeKubectl(rm=completed(returncode=1, stderr="permission denied"))

    # when
    report = profile(request(tmp_path), kubectl, downloads([]))

    # then
    assert report.name == "flamegraph-cpu.html"
    assert "Warning: could not clean up camunda-0" in capsys.readouterr().err


def test_should_fail_when_the_report_cannot_be_copied(tmp_path: Path) -> None:
    kubectl = FakeKubectl(cp=completed(returncode=1, stderr="no such file"))

    with pytest.raises(ProfileError, match="Copying the report from the pod failed"):
        profile(request(tmp_path), kubectl, downloads([]))


def test_should_fail_when_the_archive_misses_the_profiler(tmp_path: Path) -> None:
    # given
    kubectl = FakeKubectl(test=completed(returncode=1))

    def download_empty_archive(url: str, target: Path) -> None:
        with tarfile.open(target, "w:gz"):
            pass

    # when / then
    with pytest.raises(ProfileError, match="has no"):
        profile(request(tmp_path), kubectl, download_empty_archive)


def test_should_fail_when_the_download_fails(tmp_path: Path) -> None:
    with pytest.raises(ProfileError, match="Could not download async-profiler"):
        profiler.download((tmp_path / "missing.tar.gz").as_uri(), tmp_path / "target.tar.gz")


def test_should_download_the_archive(tmp_path: Path) -> None:
    # given
    source = tmp_path / "source.tar.gz"
    write_profiler_archive(source)

    # when
    profiler.download(source.as_uri(), tmp_path / "target.tar.gz")

    # then
    assert (tmp_path / "target.tar.gz").read_bytes() == source.read_bytes()


def test_should_find_the_java_pid() -> None:
    assert find_java_pid(PS_OUTPUT) == "1"


def test_should_find_a_java_process_that_is_not_pid_1() -> None:
    ps_output = """\
    PID TTY      STAT   TIME COMMAND
      1 ?        Ss     0:00 /sbin/tini -- /usr/local/camunda/bin/camunda
      7 ?        Sl    12:00 /opt/java/openjdk/bin/java -Xmx1g
"""
    assert find_java_pid(ps_output) == "7"


def test_should_fail_without_a_java_process() -> None:
    with pytest.raises(ProfileError, match="No Java process found"):
        find_java_pid("    PID TTY      STAT   TIME COMMAND\n   5905 pts/0    Rs+    0:00 ps -ax\n")


def test_should_fail_with_more_than_one_java_process() -> None:
    ps_output = PS_OUTPUT + "     42 ?        Sl     0:01 /usr/bin/java -jar other.jar\n"

    with pytest.raises(ProfileError, match=r"more than one Java process \(1, 42\)"):
        find_java_pid(ps_output)


def test_should_fail_when_kubectl_is_missing(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("PATH", str(tmp_path))

    with pytest.raises(ProfileError, match="kubectl was not found"):
        profile(request(tmp_path), downloader=downloads([]))
