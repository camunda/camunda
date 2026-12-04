from pathlib import Path
from typing import Any

import pytest
from click.testing import CliRunner
from click.testing import Result

from loadtestctl.physical_tenants.profiles import ESTIMATED_GRPC_CAPACITY
from loadtestctl.physical_tenants.profiles import InputError
from loadtestctl.physical_tenants.profiles import Tenant
from loadtestctl.physical_tenants.profiles import capacity_of
from loadtestctl.physical_tenants.profiles import compute
from loadtestctl.physical_tenants.profiles import profiles
from loadtestctl.physical_tenants.profiles import render
from loadtestctl.physical_tenants.profiles import whole_rate
from loadtestctl.physical_tenants.profiles import workers

# Every input of the command, so a test never inherits the variables of the CI runner it runs on.
CI_ENVIRONMENT = (
    "TENANT_COUNT",
    "SATURATING_COUNT",
    "SATURATING_MULTIPLIER",
    "QUIET_MULTIPLIER",
    "WORKER_REPLICAS_PER_100_PI",
    "TENANT_WEIGHTS",
    "TENANT_OVERRIDES",
    "TOTAL_RATE",
    "STORAGE",
    "CAPACITY_RATE",
    "PREFER_REST",
    "GITHUB_OUTPUT",
    "GITHUB_STEP_SUMMARY",
)

# A noisy neighbour next to quiet tenants: 300 PI/s capacity, 3 tenants, pt1 saturating at 3x, the
# others quiet at 0.2x, and 4 worker replicas per 100 PI/s so the numbers are easy to follow.
NOISY_ARGS = (
    "--tenant-count",
    "3",
    "--saturating-tenant-count",
    "1",
    "--cluster-capacity-rate",
    "300",
    "--quiet-multiplier",
    "0.2",
    "--worker-replicas-per-100-pi",
    "4",
)

NOISY_RESULT = (
    "physical-tenant-count=2\n"
    "profiles=300:12 20:1\n"
    "default-tenant-flags=--set load-tester.starter.rate=20 --set load-tester.workers.worker.replicas=1\n"
)

NOISY_SUMMARY = """## Physical tenants load

Cluster capacity: 300 PI/s (given).

| Tenant | Role | Weight | Multiplier | Rate (PI/s) | Offered load (% of capacity) | Workers | Derivation |
| --- | --- | --- | --- | --- | --- | --- | --- |
| default | quiet | 1 | 0.20 | 20 | 7% | 1 | derived |
| pt1 | saturating | 1 | 3.00 | 300 | 100% | 12 | pinned |
| pt2 | quiet | 1 | 0.20 | 20 | 7% | 1 | derived |

Total offered load: **340 PI/s = 113% of the cluster capacity (300 PI/s)**.
Run type: **overload** (the tenants together offer at least the cluster capacity).
"""


@pytest.fixture(autouse=True)
def clean_ci_environment(monkeypatch: pytest.MonkeyPatch) -> None:
    for name in CI_ENVIRONMENT:
        monkeypatch.delenv(name, raising=False)


def invoke(*args: str) -> Result:
    return CliRunner().invoke(profiles, list(args))


def compute_default(**changes: Any) -> list[Tenant]:
    options: dict[str, Any] = {
        "tenant_count": 10,
        "saturating_count": 1,
        "capacity": 300.0,
        "saturating_multiplier": 3.0,
        "quiet_multiplier": 0.2,
        "weights": "",
        "overrides": "",
        "total_rate": 0.0,
    }
    options.update(changes)
    return compute(**options)


def by_name(**changes: Any) -> dict[str, Tenant]:
    return {tenant.name: tenant for tenant in compute_default(**changes)}


def test_saturating_tenant_offers_a_multiple_of_its_allowance() -> None:
    tenants = by_name()

    assert tenants["pt1"].rate == pytest.approx(300 / 11 * 3)
    assert tenants["pt1"].pinned


def test_quiet_tenants_run_at_a_fraction_of_their_allowance() -> None:
    tenants = by_name()

    # 300 / 11 tenants * 0.2
    assert tenants["pt5"].rate == pytest.approx(300 / 11 * 0.2)
    assert tenants["default"].rate == pytest.approx(tenants["pt5"].rate)


def test_weight_changes_the_allowance() -> None:
    tenants = by_name(tenant_count=1, saturating_count=0, weights="pt1=3")

    assert tenants["pt1"].allowance == pytest.approx(225)
    assert tenants["default"].allowance == pytest.approx(75)


def test_override_is_a_multiplier_of_the_allowance_and_pinned() -> None:
    tenants = by_name(saturating_count=0, overrides="pt3=4")

    assert tenants["pt3"].rate == pytest.approx(300 / 11 * 4)
    assert tenants["pt3"].pinned


def test_reference_run_has_no_saturating_tenant() -> None:
    assert all(tenant.role != "saturating" for tenant in by_name(saturating_count=0).values())


def test_total_rate_scales_only_unpinned_tenants() -> None:
    tenants = by_name(saturating_count=0, overrides="pt1=1", total_rate=100)

    assert sum(whole_rate(tenant.rate) for tenant in tenants.values()) == 100
    assert tenants["pt1"].rate == pytest.approx(300 / 11)
    assert not tenants["pt1"].scaled
    assert tenants["pt2"].scaled


def test_single_tenant_reference_takes_the_total_rate() -> None:
    tenants = by_name(tenant_count=0, saturating_count=0, total_rate=210)

    assert tenants["default"].rate == 210


def test_total_rate_keeps_the_saturating_tenant_and_scales_the_quiet_ones() -> None:
    tenants = by_name(total_rate=300)

    assert sum(whole_rate(tenant.rate) for tenant in tenants.values()) == 300
    assert tenants["pt1"].rate == pytest.approx(300 / 11 * 3)


def test_total_rate_is_not_inflated_by_rounding_each_tenant_up() -> None:
    tenants = by_name(saturating_count=0, total_rate=101)

    assert sum(whole_rate(tenant.rate) for tenant in tenants.values()) == 101
    assert sorted({whole_rate(tenant.rate) for tenant in tenants.values()}) == [9, 10]


def test_total_rate_that_gives_a_tenant_less_than_one_is_rejected() -> None:
    with pytest.raises(InputError, match="at least 1 PI/s each"):
        compute_default(saturating_count=0, total_rate=5)


def test_total_rate_must_be_whole() -> None:
    with pytest.raises(InputError, match="whole number"):
        compute_default(saturating_count=0, total_rate=100.5)


def test_total_rate_below_pinned_load_is_rejected() -> None:
    with pytest.raises(InputError, match="Raise total-rate or lower the pinned load"):
        compute_default(total_rate=50)


def test_unknown_tenant_in_overrides_is_rejected() -> None:
    with pytest.raises(InputError, match="unknown tenant"):
        compute_default(overrides="pt99=2")


def test_non_positive_or_bad_values_are_rejected() -> None:
    for bad in ("pt1=0", "pt1=-1", "pt1=abc", "pt1", "pt1=2,pt1=3"):
        with pytest.raises(InputError):
            compute_default(saturating_count=0, overrides=bad)


def test_more_saturating_tenants_than_tenants_is_rejected() -> None:
    with pytest.raises(InputError):
        compute_default(tenant_count=2, saturating_count=3)


def test_profiles_and_default_flags() -> None:
    tenants = compute_default(tenant_count=2)

    tenant_profiles, default_flags, overload, table = render(tenants, 300, 4)

    assert tenant_profiles == "300:12 20:1"
    assert default_flags == "--set load-tester.starter.rate=20 --set load-tester.workers.worker.replicas=1"
    assert overload
    assert "overload" in table


def test_run_within_capacity_is_not_flagged() -> None:
    tenants = compute_default(saturating_count=0)

    assert not render(tenants, 300, 4)[2]


def test_workers_scale_linearly_with_the_rate_and_round_up() -> None:
    assert workers(900, 4) == 36
    assert workers(901, 4) == 37


def test_default_ratio_gives_three_workers_for_the_saturating_tenant() -> None:
    assert workers(720, 0.4) == 3
    assert workers(800, 0.4) == 4


def test_every_tenant_has_at_least_one_worker() -> None:
    assert workers(1, 4) == 1


def test_grpc_uses_the_estimate() -> None:
    assert capacity_of("elasticsearch", "", rest=False) == ESTIMATED_GRPC_CAPACITY["elasticsearch"]


def test_rest_has_less_capacity_than_grpc() -> None:
    grpc = capacity_of("elasticsearch", "", rest=False)

    assert capacity_of("elasticsearch", "", rest=True) == pytest.approx(grpc * 0.65)


def test_a_given_capacity_wins_for_both_apis() -> None:
    assert capacity_of("postgresql", "120", rest=True) == 120
    assert capacity_of("elasticsearch", "120", rest=False) == 120


def test_postgresql_over_rest_uses_the_elasticsearch_estimate() -> None:
    assert capacity_of("postgresql", "", rest=True) == capacity_of("elasticsearch", "", rest=True)


def test_postgresql_over_grpc_uses_the_elasticsearch_estimate() -> None:
    assert capacity_of("postgresql", "", rest=False) == capacity_of("elasticsearch", "", rest=False)


def test_storage_without_an_estimate_needs_a_given_capacity() -> None:
    with pytest.raises(InputError, match="required for secondary storage 'mysql'"):
        capacity_of("mysql", "")


def test_should_document_the_workflow_inputs_and_outputs_in_the_help() -> None:
    result = invoke("--help")

    assert result.exit_code == 0
    for option in (
        "--tenant-count",
        "--saturating-tenant-count",
        "--saturating-multiplier",
        "--quiet-multiplier",
        "--worker-replicas-per-100-pi",
        "--tenant-weights",
        "--tenant-overrides",
        "--total-rate",
        "--secondary-storage-type",
        "--cluster-capacity-rate",
        "--prefer-rest",
        "--result-file",
        "--summary-file",
    ):
        assert option in result.stdout


def test_should_print_the_step_outputs_and_summary_to_stdout_without_files() -> None:
    result = invoke(*NOISY_ARGS)

    assert result.exit_code == 0
    assert result.stdout == NOISY_RESULT + NOISY_SUMMARY


def test_should_append_the_step_outputs_to_the_result_file(tmp_path: Path) -> None:
    result_file = tmp_path / "output"
    result_file.write_text("existing=1\n")

    result = invoke(*NOISY_ARGS, "--result-file", str(result_file))

    assert result.exit_code == 0
    assert result_file.read_text() == f"existing=1\n{NOISY_RESULT}"


def test_should_append_the_summary_to_the_summary_file(tmp_path: Path) -> None:
    summary_file = tmp_path / "summary"

    result = invoke(*NOISY_ARGS, "--summary-file", str(summary_file))

    assert result.exit_code == 0
    assert summary_file.read_text() == NOISY_SUMMARY
    assert result.stdout == NOISY_RESULT


def test_should_read_the_files_from_the_environment(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("GITHUB_OUTPUT", str(tmp_path / "output"))
    monkeypatch.setenv("GITHUB_STEP_SUMMARY", str(tmp_path / "summary"))

    result = invoke(*NOISY_ARGS)

    assert result.exit_code == 0
    assert (tmp_path / "output").read_text() == NOISY_RESULT
    assert (tmp_path / "summary").read_text() == NOISY_SUMMARY
    assert result.stdout == ""


def test_should_read_the_workflow_inputs_from_the_environment(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    environment = {
        "TENANT_COUNT": "3",
        "SATURATING_COUNT": "1",
        "SATURATING_MULTIPLIER": "3",
        "QUIET_MULTIPLIER": "0.2",
        "WORKER_REPLICAS_PER_100_PI": "4",
        "STORAGE": "elasticsearch",
        "CAPACITY_RATE": "300",
        "PREFER_REST": "true",
        "TOTAL_RATE": "0",
        "TENANT_WEIGHTS": "",
        "TENANT_OVERRIDES": "",
        "GITHUB_OUTPUT": str(tmp_path / "output"),
        "GITHUB_STEP_SUMMARY": str(tmp_path / "summary"),
    }
    for name, value in environment.items():
        monkeypatch.setenv(name, value)

    result = invoke()

    assert result.exit_code == 0
    assert (tmp_path / "output").read_text() == NOISY_RESULT
    assert (tmp_path / "summary").read_text() == NOISY_SUMMARY


def test_should_write_a_quiet_only_run(tmp_path: Path) -> None:
    result_file = tmp_path / "output"

    result = invoke(
        "--tenant-count",
        "3",
        "--saturating-tenant-count",
        "0",
        "--cluster-capacity-rate",
        "300",
        "--quiet-multiplier",
        "0.85",
        "--worker-replicas-per-100-pi",
        "4",
        "--result-file",
        str(result_file),
    )

    assert result.exit_code == 0
    assert result_file.read_text() == (
        "physical-tenant-count=2\n"
        "profiles=85:4 85:4\n"
        "default-tenant-flags=--set load-tester.starter.rate=85 --set load-tester.workers.worker.replicas=4\n"
    )
    assert "within capacity" in result.stdout


def test_should_write_a_single_tenant_run_at_the_total_rate(tmp_path: Path) -> None:
    result_file = tmp_path / "output"

    result = invoke(
        "--tenant-count",
        "1",
        "--saturating-tenant-count",
        "0",
        "--cluster-capacity-rate",
        "300",
        "--total-rate",
        "210",
        "--worker-replicas-per-100-pi",
        "4",
        "--result-file",
        str(result_file),
    )

    assert result.exit_code == 0
    assert result_file.read_text() == (
        "physical-tenant-count=0\n"
        "profiles=\n"
        "default-tenant-flags=--set load-tester.starter.rate=210 --set load-tester.workers.worker.replicas=9\n"
    )


def test_should_use_the_rest_estimate_by_default(tmp_path: Path) -> None:
    summary_file = tmp_path / "summary"

    result = invoke("--tenant-count", "1", "--saturating-tenant-count", "0", "--summary-file", str(summary_file))

    assert result.exit_code == 0
    assert "Cluster capacity: 390 PI/s (REST estimate, not yet calibrated)." in summary_file.read_text()


def test_should_use_the_grpc_estimate_when_prefer_rest_is_false(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setenv("PREFER_REST", "false")
    summary_file = tmp_path / "summary"

    result = invoke("--tenant-count", "1", "--saturating-tenant-count", "0", "--summary-file", str(summary_file))

    assert result.exit_code == 0
    assert "Cluster capacity: 600 PI/s (gRPC estimate, not yet calibrated)." in summary_file.read_text()


def test_should_fail_without_outputs_on_invalid_input(tmp_path: Path) -> None:
    result_file = tmp_path / "output"
    summary_file = tmp_path / "summary"

    result = invoke(
        "--tenant-count",
        "1",
        "--saturating-tenant-count",
        "1",
        "--result-file",
        str(result_file),
        "--summary-file",
        str(summary_file),
    )

    assert result.exit_code != 0
    assert not result_file.exists()
    assert not summary_file.exists()
    assert "saturating-tenant-count (1) exceeds" in result.stderr


def test_should_fail_without_outputs_when_the_storage_has_no_capacity_estimate(tmp_path: Path) -> None:
    result_file = tmp_path / "output"

    result = invoke("--secondary-storage-type", "mysql", "--result-file", str(result_file))

    assert result.exit_code != 0
    assert not result_file.exists()
    assert "required for secondary storage 'mysql'" in result.stderr


def test_should_reject_a_tenant_count_below_one() -> None:
    assert invoke("--tenant-count", "0").exit_code != 0
