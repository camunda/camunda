import os
import stat
from collections.abc import Sequence
from pathlib import Path

import pytest

from loadtestctl.cli import cli

BENCHMARK = "medic-daily-2026-05-08-abc1234-test"
TARGET = f"gs://camunda-benchmark-load-test-results-prod/automated/daily/stress/{BENCHMARK}/"

# Records its arguments and, like `gcloud storage cp -r <sources...> <target>`, copies every source
# into a local folder standing in for the target, so the test sees the uploaded tree.
FAKE_GCLOUD = """#!/usr/bin/env bash
set -euo pipefail
printf '%s\\n' "$@" > "$FAKE_GCLOUD_ARGS"
[[ "$1 $2 $3" == "storage cp -r" ]] || exit 64
shift 3
sources=("${@:1:$#-1}")
mkdir -p "$FAKE_GCLOUD_BUCKET"
cp -r "${sources[@]}" "$FAKE_GCLOUD_BUCKET"
exit "${FAKE_GCLOUD_EXIT:-0}"
"""


def run(argv: Sequence[str]) -> int:
    try:
        cli(args=["archive", *argv], prog_name="loadtestctl")
    except SystemExit as error:
        return int(error.code) if isinstance(error.code, int) else 1
    return 0


def write(path: Path, content: str = "{}") -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content)
    return path


@pytest.fixture
def results(tmp_path: Path) -> Path:
    """The artifacts of a daily run as load-test-publish-results.yml downloads them."""
    write(tmp_path / "data" / "variants.json", '[{"key": "grpc"}]')
    write(tmp_path / "data" / "metrics-grpc.json", '{"throughput": 1}')
    write(tmp_path / "data" / "metrics-rest.json", '{"throughput": 2}')
    write(tmp_path / "reports" / f"load-test-report-c8-{BENCHMARK}-grpc" / "report.json", '{"report": "grpc"}')
    write(tmp_path / "reports" / f"load-test-report-c8-{BENCHMARK}-none-rest" / "report.json", '{"report": "nr"}')
    write(tmp_path / "flamegraphs" / "flamegraph-a-camunda-0" / "flamegraph-cpu.html", "<html/>")
    return tmp_path


def args(results: Path, *extra: str) -> list[str]:
    return [
        BENCHMARK,
        "--prefix",
        "automated/daily/stress",
        "--metrics-dir",
        str(results / "data"),
        "--reports-dir",
        str(results / "reports"),
        "--flamegraphs-dir",
        str(results / "flamegraphs"),
        *extra,
    ]


@pytest.fixture
def fake_gcloud(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Path:
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    gcloud = bin_dir / "gcloud"
    gcloud.write_text(FAKE_GCLOUD)
    gcloud.chmod(gcloud.stat().st_mode | stat.S_IXUSR)
    monkeypatch.setenv("PATH", f"{bin_dir}{os.pathsep}{os.environ['PATH']}")
    monkeypatch.setenv("FAKE_GCLOUD_ARGS", str(tmp_path / "gcloud-args"))
    monkeypatch.setenv("FAKE_GCLOUD_BUCKET", str(tmp_path / "bucket"))
    return tmp_path / "bucket"


def uploaded_files(bucket: Path) -> dict[str, str]:
    return {file.relative_to(bucket).as_posix(): file.read_text() for file in bucket.rglob("*") if file.is_file()}


def test_should_list_archive_subcommand_in_help(capsys: pytest.CaptureFixture[str]) -> None:
    with pytest.raises(SystemExit):
        cli(args=["--help"], prog_name="loadtestctl")

    assert "archive" in capsys.readouterr().out


def test_should_upload_the_results_in_the_archive_layout(
    results: Path, fake_gcloud: Path, tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    # when
    exit_code = run(args(results))

    # then
    assert exit_code == 0
    assert uploaded_files(fake_gcloud) == {
        "variants.json": '[{"key": "grpc"}]',
        "metrics-grpc.json": '{"throughput": 1}',
        "metrics-rest.json": '{"throughput": 2}',
        "report-grpc.json": '{"report": "grpc"}',
        "report-none-rest.json": '{"report": "nr"}',
        "flamegraphs/flamegraph-a-camunda-0/flamegraph-cpu.html": "<html/>",
    }
    gcloud_args = (tmp_path / "gcloud-args").read_text().splitlines()
    assert gcloud_args[:3] == ["storage", "cp", "-r"]
    assert gcloud_args[-1] == TARGET
    assert f"{results / 'data' / 'variants.json'} -> {TARGET}variants.json" in capsys.readouterr().out


def test_should_only_print_the_plan_on_dry_run(
    results: Path, fake_gcloud: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    # when
    exit_code = run(args(results, "--dry-run"))

    # then
    assert exit_code == 0
    assert not fake_gcloud.exists()
    planned = [
        ("data/variants.json", "variants.json"),
        ("data/metrics-grpc.json", "metrics-grpc.json"),
        ("data/metrics-rest.json", "metrics-rest.json"),
        (f"reports/load-test-report-c8-{BENCHMARK}-grpc/report.json", "report-grpc.json"),
        (f"reports/load-test-report-c8-{BENCHMARK}-none-rest/report.json", "report-none-rest.json"),
        (
            "flamegraphs/flamegraph-a-camunda-0/flamegraph-cpu.html",
            "flamegraphs/flamegraph-a-camunda-0/flamegraph-cpu.html",
        ),
    ]
    assert capsys.readouterr().out.splitlines() == [f"{results / source} -> {TARGET}{dest}" for source, dest in planned]


def test_should_fail_when_gcloud_fails(
    results: Path, fake_gcloud: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    # given
    monkeypatch.setenv("FAKE_GCLOUD_EXIT", "3")

    # when
    exit_code = run(args(results))

    # then
    assert exit_code == 1
    assert "gcloud storage cp failed with exit code 3" in capsys.readouterr().err


def test_should_fail_when_gcloud_is_missing(
    results: Path, monkeypatch: pytest.MonkeyPatch, tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    # given
    monkeypatch.setenv("PATH", str(tmp_path / "empty"))

    # when
    exit_code = run(args(results))

    # then
    assert exit_code == 1
    assert "gcloud was not found on the PATH" in capsys.readouterr().err


def test_should_archive_without_missing_reports_and_flamegraphs(
    results: Path, fake_gcloud: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    # when
    exit_code = run(
        [
            BENCHMARK,
            "--prefix",
            "automated/daily/stress",
            "--metrics-dir",
            str(results / "data"),
            "--reports-dir",
            str(results / "missing-reports"),
            "--flamegraphs-dir",
            str(results / "missing-flamegraphs"),
        ]
    )

    # then
    assert exit_code == 0
    assert sorted(uploaded_files(fake_gcloud)) == ["metrics-grpc.json", "metrics-rest.json", "variants.json"]
    err = capsys.readouterr().err
    assert "archiving without full reports" in err
    assert "archiving without flamegraphs" in err


def test_should_skip_reports_of_other_runs(results: Path, capsys: pytest.CaptureFixture[str]) -> None:
    # given
    write(results / "reports" / "load-test-report-c8-other-run-grpc" / "report.json")
    (results / "reports" / f"load-test-report-c8-{BENCHMARK}-rest").mkdir()

    # when
    exit_code = run(args(results, "--dry-run"))

    # then
    captured = capsys.readouterr()
    assert exit_code == 0
    assert "other-run" not in captured.out
    assert "report-rest.json" not in captured.out
    assert f"not a report of a variant of {BENCHMARK}" in captured.err
    assert "contains no report.json" in captured.err


def test_should_fail_without_metrics(tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    # given
    (tmp_path / "data").mkdir()

    # when
    exit_code = run([BENCHMARK, "--prefix", "p", "--metrics-dir", str(tmp_path / "data"), "--dry-run"])

    # then
    assert exit_code == 1
    assert "contains no variants.json or metrics-*.json" in capsys.readouterr().err


def test_should_fail_when_the_metrics_directory_is_missing(tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    exit_code = run([BENCHMARK, "--prefix", "p", "--metrics-dir", str(tmp_path / "missing"), "--dry-run"])

    assert exit_code == 1
    assert "does not exist" in capsys.readouterr().err


@pytest.mark.parametrize("benchmark", ["", "a/b"])
def test_should_reject_an_invalid_benchmark_name(
    benchmark: str, results: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    exit_code = run([benchmark, "--prefix", "p", "--metrics-dir", str(results / "data"), "--dry-run"])

    assert exit_code == 1
    assert "must be non-empty and contain no '/'" in capsys.readouterr().err


def test_should_read_options_from_the_environment(
    results: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    # given
    monkeypatch.setenv("LOADTESTCTL_ARCHIVE_PREFIX", "/automated/weekly/stress-stable/")
    monkeypatch.setenv("LOADTESTCTL_ARCHIVE_BUCKET", "other-bucket")
    monkeypatch.setenv("LOADTESTCTL_ARCHIVE_METRICS_DIR", str(results / "data"))
    monkeypatch.setenv("LOADTESTCTL_ARCHIVE_DRY_RUN", "true")

    # when
    exit_code = run([BENCHMARK])

    # then
    assert exit_code == 0
    assert f"-> gs://other-bucket/automated/weekly/stress-stable/{BENCHMARK}/variants.json" in capsys.readouterr().out
