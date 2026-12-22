"""The layout of a stress test run in the results archive.

gs://<bucket>/<prefix>/<benchmark>/
  variants.json                     manifest of the variants, from the combined metrics artifact
  metrics-<key>.json                comparison metrics of one variant, from the same artifact
  report-<key>.json                 full `loadtestctl report` of one variant
  flamegraphs/<artifact>/<file>     one folder per flamegraph artifact
"""

import sys
from dataclasses import dataclass
from pathlib import Path

REPORT_ARTIFACT_PREFIX = "load-test-report-"
REPORT_FILE = "report.json"


class ArchiveError(Exception):
    """The results cannot be archived."""


@dataclass(frozen=True)
class Copy:
    source: Path
    destination: str
    """Object path relative to the run's folder in the archive."""


def log(message: str) -> None:
    print(message, file=sys.stderr, flush=True)


def target_uri(bucket: str, prefix: str, benchmark: str) -> str:
    if not benchmark or "/" in benchmark:
        raise ArchiveError(f"Benchmark name '{benchmark}' must be non-empty and contain no '/'")
    path = "/".join(part for part in (prefix.strip("/"), benchmark) if part)
    return f"gs://{bucket}/{path}/"


def plan_metrics(metrics_dir: Path) -> list[Copy]:
    if not metrics_dir.is_dir():
        raise ArchiveError(f"Metrics directory '{metrics_dir}' does not exist")
    files = [metrics_dir / "variants.json", *sorted(metrics_dir.glob("metrics-*.json"))]
    copies = [Copy(file, file.name) for file in files if file.is_file()]
    if not copies:
        raise ArchiveError(f"Metrics directory '{metrics_dir}' contains no variants.json or metrics-*.json")
    return copies


def plan_flamegraphs(flamegraphs_dir: Path | None) -> list[Copy]:
    if flamegraphs_dir is None:
        return []
    if not flamegraphs_dir.is_dir():
        log(f"No flamegraphs directory '{flamegraphs_dir}', archiving without flamegraphs")
        return []
    return [
        Copy(file, f"flamegraphs/{file.relative_to(flamegraphs_dir).as_posix()}")
        for file in sorted(flamegraphs_dir.rglob("*"))
        if file.is_file()
    ]


def plan_reports(reports_dir: Path | None, benchmark: str) -> list[Copy]:
    """Maps `load-test-report-c8-<benchmark>-<key>/report.json` to `report-<key>.json`.

    Each stress test variant runs in the namespace `c8-<benchmark>-<key>`, and the metrics workflow
    names its full report artifact after that namespace.
    """
    if reports_dir is None:
        return []
    if not reports_dir.is_dir():
        log(f"No reports directory '{reports_dir}', archiving without full reports")
        return []
    artifact_prefix = f"{REPORT_ARTIFACT_PREFIX}c8-{benchmark}-"
    copies = []
    for artifact in sorted(path for path in reports_dir.iterdir() if path.is_dir()):
        report = artifact / REPORT_FILE
        key = artifact.name.removeprefix(artifact_prefix)
        if key == artifact.name or not key:
            log(f"Skipping '{artifact}': not a report of a variant of {benchmark}")
        elif not report.is_file():
            log(f"Skipping '{artifact}': it contains no {REPORT_FILE}")
        else:
            copies.append(Copy(report, f"report-{key}.json"))
    return copies


def plan(benchmark: str, metrics_dir: Path, flamegraphs_dir: Path | None, reports_dir: Path | None) -> list[Copy]:
    return [
        *plan_metrics(metrics_dir),
        *plan_reports(reports_dir, benchmark),
        *plan_flamegraphs(flamegraphs_dir),
    ]
