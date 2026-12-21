from pathlib import Path
from typing import Any

import pytest

from loadtestctl.post_results.cli import DEFAULT_DISPLAY_FILE
from loadtestctl.post_results.slack import MAX_SECTION_CHARS
from loadtestctl.post_results.slack import DisplayDocument
from loadtestctl.post_results.slack import DisplayEntry
from loadtestctl.post_results.slack import PostResultsError
from loadtestctl.post_results.slack import Run
from loadtestctl.post_results.slack import benchmark_date
from loadtestctl.post_results.slack import build_payload
from loadtestctl.post_results.slack import flamegraph_sections
from loadtestctl.post_results.slack import format_value
from loadtestctl.post_results.slack import parse_variants


def entry(**fields: Any) -> DisplayEntry:
    return DisplayEntry.model_validate({"name": "m", "description": "M", "higher_is_better": True, **fields})


def run(**overrides: Any) -> Run:
    fields: dict[str, Any] = {
        "benchmark": "medic-daily-2026-12-21-abc1234-test",
        "repo": "camunda/camunda",
        "run_id": "42",
        "warmup_seconds": 900,
        "window_seconds": 1800,
        "title": "Daily Load Test Results",
        "flamegraph_links": "",
    }
    return Run(**(fields | overrides))


VARIANTS_JSON = """[
  {"key": "grpc", "label": "gRPC", "namespace": "ns-grpc", "soakEndEpoch": "1800000000",
   "results": {"process-instances-started": 1234567.4, "throughput-per-second": 150.04}},
  {"key": "rest", "label": "REST", "namespace": "ns-rest", "soakEndEpoch": 1800000999,
   "results": {"process-instances-started": null}}
]"""


@pytest.mark.parametrize(
    ("value", "fields", "expected"),
    [
        (None, {}, "n/a"),
        ("not a number", {}, "n/a"),
        ({"a": 1}, {}, "n/a"),
        (float("nan"), {"format": "integer"}, "n/a"),
        (1234567.6, {"format": "integer"}, "1,234,568"),
        ("12.345", {"format": "percent"}, "12.35%"),
        (12.345, {"format": "percent", "decimals": 1, "unit": "pct"}, "12.3pct"),
        (0.12345, {"format": "float", "decimals": 3, "unit": "s"}, "0.123 s"),
        (1.5, {}, "1.50"),
    ],
)
def test_should_format_values_like_the_display_metadata_says(value: Any, fields: dict[str, Any], expected: str) -> None:
    assert format_value(value, entry(**fields)) == expected


@pytest.mark.parametrize(
    ("benchmark", "expected"),
    [
        ("medic-daily-2026-12-21-abc1234-test", "2026-12-21"),
        ("medic-daily-2026-12-21", "2026-12-21"),
        ("short-name", "short-name"),
    ],
)
def test_should_extract_the_date_from_the_benchmark_name(benchmark: str, expected: str) -> None:
    assert benchmark_date(benchmark) == expected


def test_should_treat_a_blank_manifest_as_no_variants() -> None:
    assert parse_variants("  \n") == []
    assert parse_variants("[]") == []


def test_should_reject_a_manifest_without_required_fields() -> None:
    with pytest.raises(PostResultsError, match="Variants manifest is invalid"):
        parse_variants('[{"label": "gRPC"}]')


def test_should_reject_a_manifest_that_is_not_json() -> None:
    with pytest.raises(PostResultsError, match="Variants manifest is invalid"):
        parse_variants("{not json")


def test_should_build_one_column_per_variant_and_one_row_per_display_entry() -> None:
    # given
    variants = parse_variants(VARIANTS_JSON)
    display = DisplayDocument.from_file(DEFAULT_DISPLAY_FILE)

    # when
    payload = build_payload(run(), variants, display)

    # then
    header, dashboards, table = payload["blocks"]
    assert header["text"]["text"] == (
        ":bar_chart: *Daily Load Test Results \u2014 2026-12-21*\n"
        "Metrics: 30 min after 15 min warmup \u00b7 <https://github.com/camunda/camunda/actions/runs/42|Workflow run>"
    )
    from_ms = (1800000000 - 900 - 1800) * 1000
    to_ms = 1800000000 * 1000
    assert dashboards["text"]["text"] == (
        f"<https://dashboard.benchmark.camunda.cloud/d/zeebe-dashboard/zeebe?var-namespace=ns-grpc&from={from_ms}"
        f"&to={to_ms}|Grafana gRPC> \u00b7 "
        f"<https://dashboard.benchmark.camunda.cloud/d/zeebe-dashboard/zeebe?var-namespace=ns-rest&from={from_ms}"
        f"&to={to_ms}|Grafana REST>"
    )
    assert table["type"] == "table"
    assert table["column_settings"] == [{"is_wrapped": True}, {"align": "right"}, {"align": "right"}]
    rows = [[cell["text"] for cell in row] for row in table["rows"]]
    assert rows[0] == ["Metric", "gRPC", "REST"]
    assert len(rows) == 1 + len(display.queries)
    assert rows[1] == ["Process instances submitted by the starter", "1,234,567", "n/a"]
    assert rows[3] == ["Client Process Instance Started Rate (avg)", "150.0 PI/s", "n/a"]
    assert all(cell for row in rows for cell in row)


def test_should_append_flamegraph_links_after_the_table() -> None:
    # given
    links = "\u2022 <https://x/1|flamegraph-a>\n\u2022 <https://x/2|flamegraph-b>"

    # when
    payload = build_payload(
        run(flamegraph_links=f"  {links}\n"),
        parse_variants(VARIANTS_JSON),
        DisplayDocument.from_file(DEFAULT_DISPLAY_FILE),
    )

    # then
    assert payload["blocks"][2]["type"] == "table"
    assert payload["blocks"][3]["text"]["text"] == f":fire: *Flamegraphs:*\n{links}"


def test_should_split_flamegraph_links_below_the_slack_section_limit() -> None:
    # given
    link = "\u2022 <https://github.com/camunda/camunda/actions/runs/1/artifacts/1|" + "f" * 90 + ">"
    links = "\n".join([link] * 100)

    # when
    sections = flamegraph_sections(links)

    # then
    texts = [section["text"]["text"] for section in sections]
    assert len(texts) > 1
    assert all(len(text) <= MAX_SECTION_CHARS for text in texts)
    assert texts[0].startswith(":fire: *Flamegraphs:*\n")
    assert sum(text.count(link) for text in texts) == 100


def test_should_omit_flamegraphs_without_links() -> None:
    assert flamegraph_sections("") == []


def test_should_refuse_to_build_a_table_without_variants() -> None:
    with pytest.raises(PostResultsError):
        build_payload(run(), [], DisplayDocument.from_file(DEFAULT_DISPLAY_FILE))


def test_should_report_an_invalid_display_file(tmp_path: Path) -> None:
    # given
    display_file = tmp_path / "display.yaml"
    display_file.write_text(
        "queries:\n  - name: m\n    description: M\n    higher_is_better: true\n    format: bogus\n"
    )

    # when / then
    with pytest.raises(PostResultsError, match="is invalid"):
        DisplayDocument.from_file(display_file)


def test_should_report_display_file_with_invalid_yaml(tmp_path: Path) -> None:
    # given
    display_file = tmp_path / "display.yaml"
    display_file.write_text("queries: [")

    # when / then
    with pytest.raises(PostResultsError, match="invalid YAML"):
        DisplayDocument.from_file(display_file)


def test_should_report_unreadable_display_file(tmp_path: Path) -> None:
    with pytest.raises(PostResultsError, match="Could not read"):
        DisplayDocument.from_file(tmp_path / "missing.yaml")
