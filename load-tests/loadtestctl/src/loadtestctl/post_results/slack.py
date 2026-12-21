"""Build the Slack results table of a set of load test variants and post it to an incoming webhook."""

import json
import math
import urllib.error
import urllib.request
from dataclasses import dataclass
from pathlib import Path
from typing import Any
from typing import Literal

import yaml
from pydantic import BaseModel
from pydantic import ConfigDict
from pydantic import Field
from pydantic import TypeAdapter
from pydantic import ValidationError

GRAFANA_DASHBOARD_URL = "https://dashboard.benchmark.camunda.cloud/d/zeebe-dashboard/zeebe"
# Slack rejects a section whose text exceeds 3000 characters.
MAX_SECTION_CHARS = 2800
EM_DASH = "\u2014"


class PostResultsError(Exception):
    pass


class DisplayEntry(BaseModel):
    model_config = ConfigDict(extra="forbid")

    name: str = Field(min_length=1)
    description: str = Field(min_length=1)
    higher_is_better: bool
    format: Literal["integer", "float", "percent"] = "float"
    decimals: int = Field(default=2, ge=0)
    unit: str | None = None


class DisplayDocument(BaseModel):
    model_config = ConfigDict(extra="forbid")

    queries: list[DisplayEntry] = Field(min_length=1)

    @classmethod
    def from_file(cls, display_file: Path) -> "DisplayDocument":
        try:
            parsed = yaml.safe_load(display_file.read_text(encoding="utf-8"))
        except (OSError, UnicodeError) as error:
            raise PostResultsError(f"Could not read display file '{display_file}': {error}") from error
        except yaml.YAMLError as error:
            raise PostResultsError(f"Display file '{display_file}' contains invalid YAML: {error}") from error
        try:
            return cls.model_validate(parsed)
        except ValidationError as error:
            raise PostResultsError(f"Display file '{display_file}' is invalid: {error}") from error


class Variant(BaseModel):
    """One entry of the variants manifest that the aggregate-metrics job of load-test-publish-results.yml writes."""

    model_config = ConfigDict(extra="ignore", populate_by_name=True)

    label: str = Field(min_length=1)
    namespace: str
    soak_end_epoch: int = Field(alias="soakEndEpoch")
    results: dict[str, Any]


VARIANTS_ADAPTER = TypeAdapter(list[Variant])


def parse_variants(raw: str) -> list[Variant]:
    """Parse the variants manifest; blank input means no variants."""
    try:
        return VARIANTS_ADAPTER.validate_json(raw.strip() or "[]")
    except ValidationError as error:
        raise PostResultsError(f"Variants manifest is invalid: {error}") from error


@dataclass(frozen=True)
class Run:
    benchmark: str
    repo: str
    run_id: str
    warmup_seconds: int
    window_seconds: int
    title: str
    flamegraph_links: str


def format_value(value: Any, entry: DisplayEntry) -> str:
    """Format one cell. Never returns an empty string, as Slack rejects empty table cells."""
    if value is None:
        return "n/a"
    try:
        number = float(value)
    except (TypeError, ValueError):
        return "n/a"
    if not math.isfinite(number):
        return "n/a"
    unit = entry.unit or ""
    if entry.format == "integer":
        return f"{round(number):,}"
    if entry.format == "percent":
        return f"{number:.{entry.decimals}f}{unit or '%'}"
    return f"{number:.{entry.decimals}f}{(' ' + unit) if unit else ''}"


def benchmark_date(benchmark: str) -> str:
    """Extract YYYY-MM-DD from medic-daily-YYYY-MM-DD-<sha>-test, or return the name unchanged."""
    parts = benchmark.split("-")
    return "-".join(parts[2:5]) if len(parts) >= 5 else benchmark


def raw_text(text: str) -> dict[str, str]:
    return {"type": "raw_text", "text": text}


def mrkdwn_section(text: str) -> dict[str, Any]:
    return {"type": "section", "text": {"type": "mrkdwn", "text": text}}


def table_block(variants: list[Variant], display: DisplayDocument) -> dict[str, Any]:
    """A native Slack table block, one column per variant, one row per display entry."""
    rows = [[raw_text("Metric"), *(raw_text(variant.label) for variant in variants)]]
    rows += [
        [raw_text(entry.description), *(raw_text(format_value(v.results.get(entry.name), entry)) for v in variants)]
        for entry in display.queries
    ]
    return {
        "type": "table",
        "column_settings": [{"is_wrapped": True}] + [{"align": "right"}] * len(variants),
        "rows": rows,
    }


def flamegraph_sections(flamegraph_links: str) -> list[dict[str, Any]]:
    """Split the links into sections below Slack's text limit, one link per line."""
    if not flamegraph_links:
        return []
    chunks: list[str] = []
    current = ":fire: *Flamegraphs:*"
    for link in flamegraph_links.splitlines():
        if len(current) + 1 + len(link) > MAX_SECTION_CHARS:
            chunks.append(current)
            current = link
        else:
            current += "\n" + link
    chunks.append(current)
    return [mrkdwn_section(chunk) for chunk in chunks]


def build_payload(run: Run, variants: list[Variant], display: DisplayDocument) -> dict[str, Any]:
    if not variants:
        raise PostResultsError("cannot build a results table without variants")

    # All Grafana links share one time range, anchored to the soak end of the first (primary) variant.
    soak_end = variants[0].soak_end_epoch
    from_ms = (soak_end - run.warmup_seconds - run.window_seconds) * 1000
    to_ms = soak_end * 1000
    run_url = f"https://github.com/{run.repo}/actions/runs/{run.run_id}"
    dashboard_links = " \u00b7 ".join(
        f"<{GRAFANA_DASHBOARD_URL}?var-namespace={v.namespace}&from={from_ms}&to={to_ms}|Grafana {v.label}>"
        for v in variants
    )

    header = (
        f":bar_chart: *{run.title} {EM_DASH} {benchmark_date(run.benchmark)}*\n"
        f"Metrics: {run.window_seconds // 60} min after {run.warmup_seconds // 60} min warmup"
        f" \u00b7 <{run_url}|Workflow run>"
    )
    blocks = [
        mrkdwn_section(header),
        mrkdwn_section(dashboard_links),
        table_block(variants, display),
        *flamegraph_sections(run.flamegraph_links.strip()),
    ]
    return {"blocks": blocks}


def post(webhook_url: str, payload: dict[str, Any], timeout_seconds: float = 30) -> int:
    """Post the payload to a Slack incoming webhook and return the HTTP status."""
    request = urllib.request.Request(
        webhook_url,
        data=json.dumps(payload).encode(),
        headers={"Content-Type": "application/json"},
    )
    try:
        with urllib.request.urlopen(request, timeout=timeout_seconds) as response:
            status: int = response.status
            return status
    except urllib.error.HTTPError as error:
        body = error.read().decode(errors="replace")
        raise PostResultsError(f"Slack HTTP error: {error.code} {body}") from error
    except (TimeoutError, urllib.error.URLError) as error:
        raise PostResultsError(f"Slack connection error: {error}") from error
