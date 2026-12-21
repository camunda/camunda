import shutil
import subprocess
import tempfile
from pathlib import Path

import click

from loadtestctl.options import option

from .layout import ArchiveError
from .layout import Copy
from .layout import log
from .layout import plan
from .layout import target_uri

DEFAULT_BUCKET = "camunda-benchmark-load-test-results-prod"

ARCHIVE_HELP = (
    "Upload the results of a stress test run to the long-term GCS archive: the variants manifest, the "
    "comparison metrics and the full report of each variant, and the flamegraphs."
)

ARCHIVE_EPILOG = """\b
Layout:
  gs://<bucket>/<prefix>/<benchmark>/variants.json
  gs://<bucket>/<prefix>/<benchmark>/metrics-<key>.json
  gs://<bucket>/<prefix>/<benchmark>/report-<key>.json
  gs://<bucket>/<prefix>/<benchmark>/flamegraphs/<artifact>/<file>

\b
Inputs are the downloaded workflow artifacts:
  --metrics-dir      the combined metrics artifact (variants.json, metrics-<key>.json)
  --reports-dir      one folder per load-test-report-c8-<benchmark>-<key> artifact
  --flamegraphs-dir  one folder per flamegraph-* artifact
A missing reports or flamegraphs directory is skipped.

\b
Output:
  Each planned copy is printed to stdout as `<local file> -> <gs:// object>`. Progress is logged to
  stderr. The upload runs `gcloud storage cp`, which must be authenticated with write access to the
  bucket. Exit code 0 on success, 1 on failure.

\b
Examples:
  loadtestctl archive medic-daily-2026-05-08-abc1234-test --prefix automated/daily/stress \\
    --metrics-dir data --reports-dir reports --flamegraphs-dir flamegraphs --dry-run
"""


def stage(copies: list[Copy], staging_dir: Path) -> list[Path]:
    """Copies the files into the archive layout and returns the top-level entries to upload."""
    for copy in copies:
        destination = staging_dir / copy.destination
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(copy.source, destination)
    return sorted(staging_dir.iterdir())


def upload(copies: list[Copy], target: str) -> None:
    with tempfile.TemporaryDirectory(prefix="loadtestctl-archive-") as staging:
        sources = stage(copies, Path(staging))
        command = ["gcloud", "storage", "cp", "-r", *map(str, sources), target]
        log(f"Uploading {len(copies)} files to {target}")
        try:
            completed = subprocess.run(command, check=False)
        except FileNotFoundError as error:
            raise ArchiveError("gcloud was not found on the PATH") from error
        if completed.returncode != 0:
            raise ArchiveError(f"gcloud storage cp failed with exit code {completed.returncode}")


@click.command("archive", help=ARCHIVE_HELP, epilog=ARCHIVE_EPILOG)
@click.argument("benchmark")
@option(
    "--prefix",
    required=True,
    help="Path in the bucket the run's folder is created under, e.g. automated/daily/stress.",
)
@option(
    "--metrics-dir",
    required=True,
    type=click.Path(file_okay=False, path_type=Path),
    help="Directory with variants.json and metrics-<key>.json.",
)
@option(
    "--reports-dir",
    type=click.Path(file_okay=False, path_type=Path),
    help="Directory with one load-test-report-c8-<benchmark>-<key>/report.json per variant.",
)
@option(
    "--flamegraphs-dir",
    type=click.Path(file_okay=False, path_type=Path),
    help="Directory with one folder per flamegraph artifact.",
)
@option("--bucket", default=DEFAULT_BUCKET, show_default=True, help="GCS bucket of the archive.")
@option("--dry-run", is_flag=True, help="Print the planned copies without uploading.")
def archive(
    benchmark: str,
    prefix: str,
    metrics_dir: Path,
    reports_dir: Path | None,
    flamegraphs_dir: Path | None,
    bucket: str,
    dry_run: bool,
) -> None:
    try:
        target = target_uri(bucket, prefix, benchmark)
        copies = plan(benchmark, metrics_dir, flamegraphs_dir, reports_dir)
        for copy in copies:
            click.echo(f"{copy.source} -> {target}{copy.destination}")
        if dry_run:
            log(f"Dry run: {len(copies)} files not uploaded")
            return
        upload(copies, target)
    except ArchiveError as error:
        log(f"Error: {error}")
        raise click.exceptions.Exit(1) from error
