"""Unit tests for render-comparison.py.

Run with:
    pytest .github/scripts/test_render_comparison.py
"""

import importlib.util
import json
import os
import sys
from datetime import datetime, timedelta
from pathlib import Path

import pytest

# Load the hyphen-named module via importlib and register it so mock.patch works.
_SCRIPT = os.path.join(os.path.dirname(__file__), "render-comparison.py")
_spec = importlib.util.spec_from_file_location("render_comparison", _SCRIPT)
rc = importlib.util.module_from_spec(_spec)
sys.modules["render_comparison"] = rc
_spec.loader.exec_module(rc)


class TestDailyWindowStart:
    def test_normal_case_subtracts_duration(self):
        # given: anchor is the end of the 1800s window
        # when
        result = rc.daily_window_start("2026-07-01T03:30:00Z", 1800)
        # then: window start = anchor - 1800s
        assert result == "2026-07-01T03:00:00Z"

    def test_empty_string_returns_none(self):
        # given / when / then
        assert rc.daily_window_start("", 1800) is None

    def test_invalid_timestamp_returns_none(self):
        # given / when / then
        assert rc.daily_window_start("not-a-timestamp", 1800) is None

    def test_crosses_midnight_backwards(self):
        # given: anchor is 15 min past midnight; window extends into the previous day
        # when
        result = rc.daily_window_start("2026-07-01T00:15:00Z", 1800)
        # then
        assert result == "2026-06-30T23:45:00Z"

    def test_zero_duration_returns_same_time(self):
        # given / when
        result = rc.daily_window_start("2026-07-01T03:30:00Z", 0)
        # then
        assert result == "2026-07-01T03:30:00Z"

    def test_matches_full_pr_anchor_math(self):
        # given: soak.started_at = 02:45:00, with WARMUP=900s and WINDOW=1800s.
        #        resolve_daily.py sets anchor = soak_start + warmup + window = 03:30:00.
        soak_start = "2026-07-01T02:45:00Z"
        warmup_s = 900
        window_s = 1800
        start_dt = datetime.fromisoformat(soak_start.replace("Z", "+00:00"))
        anchor = (start_dt + timedelta(seconds=warmup_s + window_s)).strftime("%Y-%m-%dT%H:%M:%SZ")
        # when: recover the window start from the anchor
        window_start = rc.daily_window_start(anchor, window_s)
        # then: window_start = soak_start + warmup (the first steady-state second)
        expected = (start_dt + timedelta(seconds=warmup_s)).strftime("%Y-%m-%dT%H:%M:%SZ")
        assert window_start == expected


class TestOptimalMetrics:
    _OPTIMAL = os.path.join(
        os.path.dirname(__file__), "..", "..", "load-tests", "docs", "scripts", "optimal.json"
    )

    def _load(self):
        with open(self._OPTIMAL, encoding="utf-8") as f:
            return json.load(f)

    def test_storage_without_override_uses_the_base_values(self):
        # given
        optimal = self._load()
        # when
        metrics = rc.optimal_metrics(optimal, "elasticsearch")
        # then
        assert metrics == optimal["metrics"]

    def test_no_secondary_storage_expects_the_higher_rate(self):
        # when
        metrics = rc.optimal_metrics(self._load(), "none")
        # then: 700 PI/s over the 1800 s window, as the stress scenario starts without storage
        assert metrics["completed-pi-rate-per-second"]["expected"] == 700
        assert metrics["process-instances-completed"]["expected"] == 1_260_000
        assert metrics["data-availability"]["expected"] is None

    def test_override_keeps_the_base_tolerance(self):
        # when
        metrics = rc.optimal_metrics(self._load(), "none")
        # then
        assert metrics["throughput-per-second"]["tolerance-percent"] == 5


class TestRateOverrides:
    _QUERY = {"name": "completed-pi-rate-per-second", "description": "Completed", "higher_is_better": True}

    def _optimal(self):
        return TestOptimalMetrics()._load()

    def test_storage_at_the_base_rate_has_no_rate_overrides(self):
        # when / then
        assert rc.rate_overrides(self._optimal(), "elasticsearch") == set()

    def test_storage_at_another_rate_overrides_the_rate_metrics_only(self):
        # when / then: 550 PI/s with MySQL has no daily run of its own
        assert rc.rate_overrides(self._optimal(), "mysql") == {
            "process-instances-started",
            "process-instances-completed",
            "throughput-per-second",
            "completed-pi-rate-per-second",
            "starter-rate-per-second",
        }

    @pytest.mark.parametrize("storage, protocol", [
        ("none", "rest"), ("none", "grpc"), ("opensearch", "rest"), ("postgresql", "rest"),
    ])
    def test_setup_with_its_own_daily_run_excludes_no_rate(self, storage, protocol):
        # when / then: the daily variant of the setup runs at the same rate
        assert rc.rate_overrides(self._optimal(), storage, protocol) == set()

    @pytest.mark.parametrize("storage", ["opensearch", "postgresql"])
    def test_grpc_run_without_a_daily_variant_still_compares_the_rate_with_optimal(self, storage):
        # when / then: optimal.json sets the rate of these storages once for both protocols, so the
        # rate row is not compared with the Elasticsearch gRPC daily
        assert "throughput-per-second" in rc.rate_overrides(self._optimal(), storage, "grpc")

    def test_setups_with_a_daily_variant_come_from_the_resolver(self):
        # given: resolve_daily.py defines the daily variants, the renderer must not copy them
        # when / then
        assert rc.SETUPS_WITH_OWN_DAILY is rc._resolver.SETUPS_WITH_OWN_DAILY
        assert rc.SETUPS_WITH_OWN_DAILY == {
            ("none", "grpc"),
            ("none", "rest"),
            ("opensearch", "rest"),
            ("postgresql", "rest"),
        }

    def test_rate_row_compares_with_optimal_and_not_with_the_daily_run(self):
        # given: a healthy 550 PI/s run against a daily run at 650 PI/s
        optimal = self._optimal()
        ctx = {
            "results": {"completed-pi-rate-per-second": 550.0},
            "daily_results": {"completed-pi-rate-per-second": 650.0},
            "optimal_metrics": rc.optimal_metrics(optimal, "mysql"),
            "rate_overrides": rc.rate_overrides(optimal, "mysql"),
        }
        # when
        row = rc.render_row(self._QUERY, ctx)
        # then: no delta against the daily run, and no regression flag
        assert "-15" not in row
        assert "⚠️" not in row
        assert row.rstrip().endswith("✅ |")

    def test_rate_row_still_flags_a_run_below_the_storage_rate(self):
        # given
        optimal = self._optimal()
        ctx = {
            "results": {"completed-pi-rate-per-second": 450.0},
            "daily_results": {"completed-pi-rate-per-second": 650.0},
            "optimal_metrics": rc.optimal_metrics(optimal, "mysql"),
            "rate_overrides": rc.rate_overrides(optimal, "mysql"),
        }
        # when / then
        assert "⚠️" in rc.render_row(self._QUERY, ctx)


class TestReadResults:
    def test_reads_metrics_from_file(self, tmp_path):
        # given
        f = tmp_path / "results.json"
        f.write_text(json.dumps({"a": 1.5}))
        # when / then
        assert rc.read_results(str(f), "Current") == {"a": 1.5}

    def test_missing_file_yields_empty_results(self, tmp_path):
        # given / when / then
        assert rc.read_results(str(tmp_path / "absent.json"), "Daily") == {}

    def test_unset_path_yields_empty_results(self):
        # given / when / then
        assert rc.read_results(None, "Daily") == {}

    def test_load_inputs_reads_both_result_files(self, tmp_path, monkeypatch):
        # given
        pr = tmp_path / "pr.json"
        pr.write_text(json.dumps({"a": 1}))
        queries = tmp_path / "queries.json"
        queries.write_text(json.dumps({"queries": []}))
        optimal = tmp_path / "optimal.json"
        optimal.write_text(json.dumps({}))
        monkeypatch.setenv("QUERIES_JSON_PATH", str(queries))
        monkeypatch.setenv("OPTIMAL_JSON_PATH", str(optimal))
        monkeypatch.setenv("PR_RESULTS_FILE", str(pr))
        monkeypatch.setenv("DAILY_RESULTS_FILE", str(tmp_path / "absent.json"))
        # when
        inputs = rc.load_inputs()
        # then: present file is parsed, absent file degrades to empty
        assert inputs["results"] == {"a": 1}
        assert inputs["daily_results"] == {}



class TestDailyVariantNote:
    """The PR comment names the daily variant it compares with, and says when it is not the
    storage's own."""

    def _body(self, storage, protocol):
        return rc.render_body({
            "namespace": "c8-pr", "daily_namespace": "c8-medic-daily-x", "daily_at": "",
            "duration_seconds": 1800, "storage_type": storage, "protocol": protocol,
            "queries": [], "optimal_metrics": {}, "rate_overrides": set(),
            "results": {}, "daily_results": {},
        })

    @pytest.mark.parametrize("storage,protocol,variant", [
        ("elasticsearch", "rest", "Elasticsearch-REST"),
        ("none", "grpc", "None-gRPC"),
        ("opensearch", "rest", "OpenSearch-REST"),
        ("postgresql", "rest", "PostgreSQL-REST"),
    ])
    def test_a_setup_with_its_own_daily_names_it_without_a_warning(self, storage, protocol, variant):
        body = self._body(storage, protocol)
        assert f"Daily variant: {variant}" in body
        assert "no daily of its own" not in body

    @pytest.mark.parametrize("storage,protocol,variant", [
        ("mysql", "rest", "Elasticsearch-REST"),
        ("oracle", "grpc", "Elasticsearch-gRPC"),
        ("opensearch", "grpc", "Elasticsearch-gRPC"),
    ])
    def test_a_setup_without_its_own_daily_says_it_compares_with_elasticsearch(
            self, storage, protocol, variant):
        body = self._body(storage, protocol)
        assert f"Daily variant: {variant} (no daily of its own for {storage})" in body
