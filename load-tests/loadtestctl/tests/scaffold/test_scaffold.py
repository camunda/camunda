import dataclasses
import datetime
import shutil
from collections.abc import Sequence
from pathlib import Path
from typing import Any

import pytest
import yaml

from loadtestctl.scaffold.scaffold import ScaffoldError
from loadtestctl.scaffold.scaffold import ScaffoldRequest
from loadtestctl.scaffold.scaffold import git_author
from loadtestctl.scaffold.scaffold import hashmod_zone
from loadtestctl.scaffold.scaffold import normalize_namespace
from loadtestctl.scaffold.scaffold import parse_bool
from loadtestctl.scaffold.scaffold import parse_ttl
from loadtestctl.scaffold.scaffold import render_load_test_setup_values
from loadtestctl.scaffold.scaffold import retry_with_backoff
from loadtestctl.scaffold.scaffold import run_command
from loadtestctl.scaffold.scaffold import sanitize_k8s_label
from loadtestctl.scaffold.scaffold import scaffold
from loadtestctl.scaffold.scaffold import warm_platform_chart_cache
from loadtestctl.scaffold.versions import get_version

from .helpers import RecordingRunner
from .helpers import make_setup_dir


def request(**overrides: Any) -> ScaffoldRequest:
    base = ScaffoldRequest(
        version=get_version("main"),
        namespace="c8-demo",
        secondary_storage="elasticsearch",
        ttl_days=1,
        enable_optimize=True,
        use_pgbouncer=False,
        availability_zone="europe-west1-b",
        author="golden-test",
        deadline_date=datetime.date(2026, 12, 22),
    )
    return dataclasses.replace(base, **overrides)


def values(**overrides: Any) -> Any:
    return yaml.safe_load(render_load_test_setup_values(request(**overrides)))


def test_should_add_the_c8_prefix_to_the_namespace() -> None:
    assert normalize_namespace("demo") == "c8-demo"
    assert normalize_namespace("c8-demo") == "c8-demo"


@pytest.mark.parametrize("raw", ["Demo", "demo-", "de_mo", "x" * 61])
def test_should_reject_a_namespace_that_is_not_a_kubernetes_label(raw: str) -> None:
    with pytest.raises(ScaffoldError):
        normalize_namespace(raw)


def test_should_parse_booleans_case_insensitively() -> None:
    assert parse_bool("TRUE") is True
    assert parse_bool("false") is False
    with pytest.raises(ScaffoldError):
        parse_bool("yes")


def test_should_accept_only_a_non_negative_integer_ttl() -> None:
    assert parse_ttl("0") == 0
    assert parse_ttl("3") == 3
    for raw in ["-1", "1.5", "one", ""]:
        with pytest.raises(ScaffoldError):
            parse_ttl(raw)


@pytest.mark.parametrize(
    ("namespace", "zone"),
    [
        # Computed with the former shell implementation: echo "$ns" | md5sum, modulo 3.
        ("c8-demo", "europe-west1-b"),
        ("c8-perf", "europe-west1-c"),
        ("c8-golden-main-elasticsearch", "europe-west1-d"),
    ],
)
def test_should_derive_the_same_zone_as_the_shell_script(namespace: str, zone: str) -> None:
    assert hashmod_zone(namespace) == zone


@pytest.mark.parametrize(
    ("raw", "label"),
    [("Jane Doe", "Jane-Doe"), ("  -x- ", "x"), ("äö", "unknown"), ("a" * 70, "a" * 63)],
)
def test_should_sanitize_the_author_into_a_label(raw: str, label: str) -> None:
    assert sanitize_k8s_label(raw) == label


def test_should_prefer_the_git_author_environment_variable(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("GIT_AUTHOR", "someone")

    assert git_author() == "someone"


def test_should_render_the_common_values() -> None:
    rendered = values()

    assert rendered["name"] == "c8-demo"
    assert rendered["author"] == "golden-test"
    assert rendered["deadlineDate"] == "2026-12-22"
    assert rendered["topologyZone"] == "europe-west1-b"
    assert rendered["global"]["commonLabels"] == {"camunda.io/created-by": "golden-test"}
    assert rendered["global"]["nodeSelector"] == {"topology.kubernetes.io/zone": "europe-west1-b"}


def test_should_enable_elasticsearch_and_its_exporter_for_elasticsearch() -> None:
    rendered = values(version=get_version("stable-89"))

    assert rendered["elasticsearch"] == {"enabled": True, "version": "8.18.0"}
    assert rendered["opensearch"]["enabled"] is False
    assert rendered["metricsExporter"]["database"]["url"] == "http://elasticsearch-es-http:9200"
    assert rendered["prometheus-elasticsearch-exporter"]["enabled"] is True
    assert rendered["prometheus-elasticsearch-exporter"]["es"]["uri"] == "http://elasticsearch-es-http:9200"


def test_should_scrape_opensearch_for_opensearch() -> None:
    rendered = values(secondary_storage="opensearch")

    assert rendered["elasticsearch"]["enabled"] is False
    assert rendered["opensearch"]["enabled"] is True
    assert rendered["prometheus-elasticsearch-exporter"]["es"]["uri"] == "http://opensearch:9200"


def test_should_run_optimize_on_elasticsearch_for_rdbms_storage() -> None:
    rendered = values(secondary_storage="postgresql")

    assert rendered["elasticsearch"]["enabled"] is True
    assert rendered["postgresql"] == {"enabled": True}


def test_should_disable_elasticsearch_for_rdbms_without_optimize() -> None:
    rendered = values(secondary_storage="mysql", enable_optimize=False)

    assert rendered["elasticsearch"]["enabled"] is False
    assert "metricsExporter" not in rendered
    assert rendered["prometheus-elasticsearch-exporter"] == {"enabled": False}
    assert rendered["postgresql"] == {"enabled": False}


def test_should_enable_the_pooler_with_pgbouncer() -> None:
    rendered = values(secondary_storage="postgresql", use_pgbouncer=True)

    assert rendered["postgresql"] == {"enabled": True, "pooler": {"enabled": True}}


def test_should_configure_the_87_client() -> None:
    rendered = values(version=get_version("stable-87"))

    assert rendered["global"]["performReadBenchmarks"] is False
    assert rendered["camundaManagementUrl"] == "http://zeebe-gateway:9600"
    assert rendered["loadTest"]["client"]["oidc"]["clientId"] == "zeebe"
    assert rendered["elasticsearch"]["version"] == "8.17.4"


def test_should_retry_until_the_command_succeeds(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("RETRY_BASE_DELAY_SECONDS", "2")
    statuses = iter([1, 1, 0])
    calls: list[Sequence[str]] = []
    cleanups: list[int] = []
    sleeps: list[float] = []

    def run(command: Sequence[str]) -> int:
        calls.append(command)
        return next(statuses)

    retry_with_backoff(["helm", "repo", "update"], run, lambda: cleanups.append(1), sleeps.append)

    assert len(calls) == 3
    assert len(cleanups) == 2
    assert sleeps == [2, 4]


def test_should_give_up_after_the_maximum_attempts(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("RETRY_MAX_ATTEMPTS", "2")
    calls: list[Sequence[str]] = []

    def run(command: Sequence[str]) -> int:
        calls.append(command)
        return 3

    with pytest.raises(ScaffoldError, match="after 2 attempt"):
        retry_with_backoff(["helm", "repo", "update"], run, sleep=lambda _: None)
    assert len(calls) == 2


def test_should_scaffold_the_elasticsearch_files(tmp_path: Path) -> None:
    setup_dir = make_setup_dir(tmp_path)
    runner = RecordingRunner()

    target = scaffold(request(), setup_dir, runner)

    assert target == setup_dir / "c8-demo"
    assert sorted(path.name for path in target.iterdir() if path.is_file()) == [
        "Makefile",
        "camunda-platform-override-values.yaml",
        "camunda-platform-values-defaults.yaml",
        "camunda-platform-values-dual-region.yaml",
        "camunda-platform-values-elasticsearch.yaml",
        "camunda-platform-values-optimize-elasticsearch.yaml",
        "camunda-platform-values-optimize.yaml",
        "load-test-setup-values.yaml",
        "load-tester-values-defaults.yaml",
        "load-tester-values-realistic-benchmark.yaml",
        "values-stable.yaml",
    ]
    assert (target / "charts" / "load-test-setup" / "Chart.yaml").is_file()


def test_should_bake_the_placeholders(tmp_path: Path) -> None:
    setup_dir = make_setup_dir(tmp_path)

    target = scaffold(request(enable_optimize=False), setup_dir, RecordingRunner())

    assert (target / "Makefile").read_text() == "namespace ?= c8-demo\nstorage ?= elasticsearch\noptimize ?= false\n"
    assert (target / "camunda-platform-values-defaults.yaml").read_text() == (
        "zone: europe-west1-b\nauthor: golden-test\nnamespace: c8-demo\n"
    )


def test_should_scaffold_postgresql_with_the_pooler(tmp_path: Path) -> None:
    setup_dir = make_setup_dir(tmp_path)

    target = scaffold(request(secondary_storage="postgresql", use_pgbouncer=True), setup_dir, RecordingRunner())

    assert (target / "camunda-platform-values-rdbms.yaml").is_file()
    assert (target / "databases" / "postgresql.yaml").is_file()
    assert "postgresql-pooler:5432/camunda?prepareThreshold=0" in (
        (target / "camunda-platform-values-postgresql.yaml").read_text()
    )


def test_should_skip_optimize_opensearch_values_when_the_version_has_none(tmp_path: Path) -> None:
    setup_dir = make_setup_dir(tmp_path)

    target = scaffold(request(secondary_storage="opensearch"), setup_dir, RecordingRunner())

    assert (target / "camunda-platform-values-optimize.yaml").is_file()
    assert not (target / "camunda-platform-values-optimize-elasticsearch.yaml").exists()


def test_should_pull_the_charts_without_a_cache(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("LOAD_TEST_CHART_CACHE_DIR", raising=False)
    monkeypatch.delenv("LOAD_TEST_SKIP_REPO_UPDATE", raising=False)
    setup_dir = make_setup_dir(tmp_path)
    runner = RecordingRunner()

    scaffold(request(secondary_storage="opensearch"), setup_dir, runner)

    commands = [" ".join(command[:3]) for command in runner.commands]
    assert commands == [
        "helm repo add",
        "helm repo add",
        "helm repo update",
        "helm pull camunda/camunda-platform",
        "helm dependency update",
    ]
    assert "15.4.7" in runner.commands[3]


def test_should_reuse_the_chart_cache(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    cache = tmp_path / "cache"
    (cache / "15.4.7" / "camunda-platform").mkdir(parents=True)
    (cache / "15.4.7" / "camunda-platform" / "Chart.yaml").write_text("name: camunda-platform\n")
    (cache / "load-test-setup-deps" / "dep").mkdir(parents=True)
    monkeypatch.setenv("LOAD_TEST_CHART_CACHE_DIR", str(cache))
    monkeypatch.setenv("LOAD_TEST_SKIP_REPO_UPDATE", "true")
    setup_dir = make_setup_dir(tmp_path)
    runner = RecordingRunner()

    target = scaffold(request(), setup_dir, runner)

    assert runner.commands == []
    assert (target / "charts" / "camunda-platform" / "Chart.yaml").is_file()
    assert (target / "charts" / "load-test-setup" / "charts" / "dep").is_dir()


def test_should_warm_the_chart_cache_once(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("LOAD_TEST_CHART_CACHE_DIR", str(tmp_path))
    runner = RecordingRunner()

    warm_platform_chart_cache(get_version("stable-89"), runner)
    (tmp_path / "14.12.7" / "camunda-platform").mkdir(parents=True)
    warm_platform_chart_cache(get_version("stable-89"), runner)

    assert len(runner.commands) == 1
    assert runner.commands[0][-1] == "14.12.7"


def test_should_require_a_cache_dir_to_warm(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("LOAD_TEST_CHART_CACHE_DIR", raising=False)

    with pytest.raises(ScaffoldError, match="LOAD_TEST_CHART_CACHE_DIR"):
        warm_platform_chart_cache(get_version("main"), RecordingRunner())


def test_should_reject_a_ttl_beyond_the_calendar() -> None:
    with pytest.raises(ScaffoldError, match="maximum"):
        parse_ttl("99999999")


@pytest.mark.parametrize(
    ("name", "value"),
    [
        ("RETRY_MAX_ATTEMPTS", "0"),
        ("RETRY_MAX_ATTEMPTS", "x"),
        ("RETRY_BASE_DELAY_SECONDS", "-1"),
        ("RETRY_MAX_ATTEMPTS", "nan"),
        ("RETRY_MAX_ATTEMPTS", "inf"),
        ("RETRY_BASE_DELAY_SECONDS", "nan"),
        ("RETRY_MAX_ATTEMPTS", "1.5"),
    ],
)
def test_should_reject_an_invalid_retry_setting(name: str, value: str, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv(name, value)
    runner = RecordingRunner()

    with pytest.raises(ScaffoldError, match=name):
        retry_with_backoff(["helm", "repo", "update"], runner)
    assert runner.commands == []


def test_should_report_a_missing_executable(tmp_path: Path) -> None:
    with pytest.raises(ScaffoldError, match="Could not run"):
        run_command([str(tmp_path / "no-such-helm"), "version"])


def test_should_report_a_missing_setup_file(tmp_path: Path) -> None:
    setup_dir = make_setup_dir(tmp_path)
    (setup_dir / "main" / "values" / "values-stable.yaml").unlink()

    with pytest.raises(ScaffoldError, match="values-stable.yaml"):
        scaffold(request(), setup_dir, RecordingRunner())


def test_should_report_a_missing_charts_folder(tmp_path: Path) -> None:
    setup_dir = make_setup_dir(tmp_path)
    shutil.rmtree(setup_dir / "charts")

    with pytest.raises(ScaffoldError, match="charts"):
        scaffold(request(), setup_dir, RecordingRunner())
